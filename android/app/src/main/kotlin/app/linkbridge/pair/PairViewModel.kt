package app.linkbridge.pair

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import app.linkbridge.R
import app.linkbridge.core.ErrorCode
import app.linkbridge.core.HostPort
import app.linkbridge.core.Pairing
import app.linkbridge.core.PairAddress
import app.linkbridge.core.PairClient
import app.linkbridge.core.PairFailKind
import app.linkbridge.core.PairFailure
import app.linkbridge.core.PeerName
import app.linkbridge.core.StoreUnavailableException
import app.linkbridge.core.PrivateAddr
import app.linkbridge.core.PairListener
import app.linkbridge.core.PairOutcome
import app.linkbridge.core.PairQr
import app.linkbridge.core.PairStage
import app.linkbridge.core.PairTarget
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.QrParseException
import app.linkbridge.exp.NsdExperiment
import app.linkbridge.core.link.PendingView
import app.linkbridge.core.link.UnpairOutcome
import app.linkbridge.exp.PeerRow
import app.linkbridge.link.LinkRuntime
import kotlin.concurrent.thread

/** 기기 등록 화면의 상태와 동작(화면 회전·액티비티 재생성에도 유지된다). 화면을 떠나면 [leave]로 정리한다. */
class PairViewModel(private val app: Application) : AndroidViewModel(app) {
    enum class Screen { HOME, MANUAL, RUNNING, SAS, RESULT }

    class SasInfo(val digits: String, val peerName: String, val peerFpPrefix: String, val deadlineMs: Long)
    class ResultInfo(val ok: Boolean, val title: String, val message: String, val deviceName: String? = null)
    class NearbyRow(val name: String, val host: String, val port: Int, val platform: String, val key: String)

    var screen by mutableStateOf(Screen.HOME)
        private set
    var stage by mutableStateOf(PairStage.CONNECTING)
        private set
    var sas by mutableStateOf<SasInfo?>(null)
        private set

    /** "같아요/달라요"를 이미 눌렀다(중복 클릭 방지, 상대를 기다리는 중). */
    var decided by mutableStateOf(false)
        private set
    var result by mutableStateOf<ResultInfo?>(null)
        private set
    var devices by mutableStateOf<List<PairedDevice>>(emptyList())
        private set
    /** 지웠지만 상대에게 아직 못 알린 기기(저장소 기준). 엔진이 돌고 있으면 화면은 엔진의 값을 쓴다. */
    var pending by mutableStateOf<List<PendingView>>(emptyList())
        private set

    /** 지우는 중인 기기(상대에게 알리는 동안 몇 초 걸린다). */
    var removing by mutableStateOf<Set<String>>(emptySet())
        private set

    /** 지운 뒤 결과 안내(전달됨/보류됨). */
    var removeNotice by mutableStateOf<String?>(null)

    var storeWasReset by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)

    /** 저장소를 일시적으로 읽지 못했다(데이터는 그대로). 화면이 '다시 시도'를 보인다. */
    var storeUnavailable by mutableStateOf(false)
        private set

    // 코드로 등록 입력칸
    var addrInput by mutableStateOf("")
    var codeInput by mutableStateOf("")
    var formError by mutableStateOf<String?>(null)
        private set

    // 주변 기기 찾기
    var nearby by mutableStateOf<List<NearbyRow>>(emptyList())
        private set
    var discovering by mutableStateOf(false)
        private set

    @Volatile private var client: PairClient? = null

    /** 클라이언트를 만들기 전(키 준비 중)에 취소가 눌린 경우. */
    @Volatile private var cancelRequested = false
    private var nsd: NsdExperiment? = null
    private var wifiUsers = 0
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    val busy: Boolean get() = screen == Screen.RUNNING || screen == Screen.SAS

    init {
        refreshDevices()
    }

    fun refreshDevices() {
        thread(isDaemon = true) {
            try {
                val s = AppServices.store(app)
                s.check()
                devices = s.list()
                pending = s.pendingUnpairs().map { PendingView(it.deviceId, it.name, it.createdMs) }
                // 아직 못 전한 해제(보류)가 있는 동안에도 서비스를 유지해 이쪽에서 직접 전달을 시도한다(규격 4.7-10).
                LinkRuntime.onPeersChanged(app, devices.size + pending.size)
                storeWasReset = s.wasReset
                storeUnavailable = false
            } catch (e: Exception) {
                // 일시 오류: 목록은 그대로 두고(초기화하지 않음) 다시 시도하게 한다.
                storeUnavailable = true
            }
        }
    }

    fun dismissReset() { storeWasReset = false }

    // ───────────── 시작 ─────────────

    /** QR 스캐너가 돌려준 문자열로 시작한다. 읽기 실패는 화면에 이유를 보인다. */
    fun startFromQr(text: String?) {
        if (busy) return
        val payload = try {
            PairQr.parse(text ?: "", System.currentTimeMillis() / 1000)
        } catch (e: QrParseException) {
            notice = e.reason.message
            return
        }
        notice = null
        launch(PairTarget(payload.host, payload.port, payload.code, payload.fpHex))
    }

    fun openManual(prefill: HostPort? = null) {
        if (busy) return
        prefill?.let { addrInput = if (it.host.contains(':')) "[${it.host}]:${it.port}" else "${it.host}:${it.port}" }
        formError = null
        screen = Screen.MANUAL
    }

    /** 코드 직접 입력(수동 경로): 지문 고정 없이 연결하고 SAS로 확인한다. */
    fun startManual() {
        if (busy) return
        val hp = PairAddress.parse(addrInput)
        if (hp == null) {
            formError = app.getString(R.string.pair_err_addr)
            return
        }
        val code = Pairing.normalizeCode(codeInput)
        if (code == null) {
            // 입력한 기기 안에서 끝나며 네트워크로 나가지 않는다(4.3)
            formError = app.getString(R.string.pair_err_code)
            return
        }
        formError = null
        launch(PairTarget(hp.host, hp.port, code, null))
    }

    private fun launch(target: PairTarget) {
        if (busy) return
        stopDiscovery()
        result = null
        sas = null
        decided = false
        stage = PairStage.CONNECTING
        screen = Screen.RUNNING
        cancelRequested = false
        bindWifi()
        thread(name = "lb-pair", isDaemon = true) {
            val outcome: PairOutcome = try {
                val id = DeviceIdentityKey.identity()
                val store = AppServices.store(app)
                val c = PairClient(
                    id, store.deviceId(), AppServices.deviceName(app), store, store.requestIdCounter(),
                )
                client = c
                if (cancelRequested) c.cancel()
                c.run(target, object : PairListener {
                    override fun onStage(stage: PairStage) { this@PairViewModel.stage = stage }
                    override fun onSas(sas: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) {
                        this@PairViewModel.sas = SasInfo(sas, peerName, peerFingerprintPrefix, System.currentTimeMillis() + secondsLeft * 1000L)
                        this@PairViewModel.screen = Screen.SAS
                    }
                })
            } catch (e: StoreUnavailableException) {
                PairOutcome.Failure(PairFailure(null, PairFailKind.STORE_UNAVAILABLE, stage, e.javaClass.simpleName))
            } catch (e: Exception) {
                // 종류만 남긴다(메시지에 비밀이 섞일 수 있다)
                PairOutcome.Failure(PairFailure(ErrorCode.ERR_INTERNAL, null, stage, e.javaClass.simpleName))
            } finally {
                client = null
                unbindWifi()
            }
            finish(outcome, target)
        }
    }

    private fun finish(o: PairOutcome, target: PairTarget) {
        sas = null
        when (o) {
            is PairOutcome.Success -> {
                // 방금 접속한 host:port를 연결 후보로 넘긴다(mDNS를 기다리지 않고 바로 걸어 본다).
                LinkRuntime.hintAddress(o.peer.deviceId, target.host, target.port)
                result = ResultInfo(
                    true, app.getString(R.string.pair_ok_title),
                    app.getString(if (o.ackSent) R.string.pair_ok_msg else R.string.pair_ok_msg_noack), o.peer.name,
                )
                screen = Screen.RESULT
            }
            is PairOutcome.Failure -> {
                result = ResultInfo(false, app.getString(R.string.pair_fail_title), o.failure.message)
                screen = Screen.RESULT
            }
            PairOutcome.Cancelled -> screen = Screen.HOME
        }
        refreshDevices()
    }

    // ───────────── SAS 결정·취소 ─────────────

    fun decide(same: Boolean) {
        if (screen != Screen.SAS || decided) return
        decided = true
        client?.decide(same)
    }

    /** 취소 버튼: 진행 중이면 상대에게 BYE를 보내고 정리한 뒤 처음 화면으로. */
    fun cancel() {
        cancelRequested = true
        client?.cancel()
        if (!busy) goHome()
    }

    fun goHome() {
        if (busy) { cancelRequested = true; client?.cancel(); return } // 끝나면 finish()가 HOME으로 보낸다
        formError = null
        result = null
        screen = Screen.HOME
    }

    /** 화면이 사라질 때(탭 이동 등): 진행 중인 등록과 검색을 모두 정리한다. */
    fun leave() {
        if (busy) cancelRequested = true
        client?.cancel()
        stopDiscovery()
        if (!busy) { result = null; screen = Screen.HOME; formError = null }
    }

    override fun onCleared() {
        client?.cancel()
        stopDiscovery()
        super.onCleared()
    }

    // ───────────── 주변 기기 찾기(mDNS m=pairing) ─────────────

    fun startDiscovery() {
        if (discovering || busy) return
        val n = NsdExperiment(app, { }, { rows -> nearby = rows.mapNotNull { toNearby(it) } })
        nsd = n
        bindWifi()
        discovering = true
        try {
            n.start(null, "", 0, advertise = false)
        } catch (e: Exception) {
            stopDiscovery()
            notice = app.getString(R.string.pair_nearby_fail)
        }
    }

    fun stopDiscovery() {
        nsd?.stop(); nsd = null
        if (discovering) unbindWifi()
        discovering = false
        nearby = emptyList()
    }

    private fun toNearby(r: PeerRow): NearbyRow? {
        if (r.self || r.txt["m"] != "pairing") return null // 페어링 대기 중인 기기만
        val host = r.host ?: return null
        if (!PrivateAddr.isPrivateLiteral(host)) return null
        if (r.port !in 1..65535) return null
        val name = PeerName.display(r.txt["n"]?.takeIf { it.isNotBlank() } ?: r.name)
        return NearbyRow(name, host, r.port, r.txt["p"] ?: "", r.name)
    }

    // ───────────── 등록 기기 ─────────────

    /**
     * 이 폰에서 지우고 상대에게 등록 해제(UNPAIR)를 보낸다. 상대가 연결돼 있으면 확인까지 받고, 아니면 '보류됨'으로 남겨
     * 상대가 다시 연결될 때 전달한다(최대 30일). 결과는 [removeNotice]에 정직하게 적는다.
     */
    fun removeDevice(id: String) {
        val name = devices.firstOrNull { it.deviceId == id }?.name ?: ""
        removing = removing + id
        thread(isDaemon = true) {
            try {
                val outcome = LinkRuntime.unpair(app, id)
                removeNotice = when (outcome) {
                    UnpairOutcome.DELIVERED -> app.getString(R.string.link_unpair_delivered, name)
                    UnpairOutcome.PENDING -> app.getString(R.string.link_unpair_pending, name) +
                        if (LinkRuntime.running) "" else " " + app.getString(R.string.link_pending_engine_off)
                    UnpairOutcome.STORE_FAILED -> app.getString(R.string.link_unpair_failed)
                    UnpairOutcome.NOT_REGISTERED -> null
                }
            } catch (e: Exception) {
                storeUnavailable = true
            } finally {
                removing = removing - id
            }
            refreshDevices()
        }
    }

    // ───────────── Wi-Fi 고정 ─────────────

    /**
     * 같은 Wi-Fi의 노트북으로 가는 통신이 모바일 데이터로 새지 않도록 등록·검색 동안만 Wi-Fi에 묶는다(실험 화면과 같은 방식).
     * 필요했는지는 실기기에서 미확정이다.
     */
    @Synchronized
    private fun bindWifi() {
        if (wifiUsers++ > 0) return
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        if (wifi != null) cm.bindProcessToNetwork(wifi)
    }

    @Synchronized
    private fun unbindWifi() {
        if (wifiUsers > 0 && --wifiUsers == 0) cm.bindProcessToNetwork(null)
    }
}
