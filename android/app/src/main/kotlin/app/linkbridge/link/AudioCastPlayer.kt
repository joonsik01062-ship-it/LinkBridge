package app.linkbridge.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.R
import app.linkbridge.core.AudioCastMessages
import app.linkbridge.core.Declicker
import app.linkbridge.core.MsgType
import app.linkbridge.core.NightLimit
import app.linkbridge.core.PauseGate
import app.linkbridge.core.PcmQueue
import app.linkbridge.core.SeqTracker
import app.linkbridge.core.TrackSizing
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 소리 넘겨받기(노트북 소리 -> 폰)의 폰 쪽 본체. 같은 Wi-Fi로 직접 연결된 노트북에게만 요청하고(인터넷 중계 없음),
 * 받은 PCM 조각(48kHz·16비트·스테레오, 20ms)을 [PcmQueue](적응형 지터 버퍼)에 쌓아 `AudioTrack`으로 재생한다.
 *
 * - 끊김·지직 방지: 처음과 끊긴 뒤에는 목표(기본 120ms, 흔들리면 자동으로 늘고 안정되면 줄어 100~)만큼 모은 뒤에 틀고,
 *   AudioTrack 안쪽 버퍼도 최소 크기의 2배 이상으로 잡는다(예전엔 40ms라 Wi-Fi가 조금만 흔들려도 비었다).
 *   조각이 빠졌거나 끊겼다 이어지는 이음매는 약 2ms 동안 부드럽게 잇고([Declicker]), 소리가 끊기면 꼬리를 0까지 내린다.
 * - 지연 정책: 재생 대기 소리가 한도(기본 250ms, 슬라이더)를 넘으면 목표 수준까지 오래된 조각을 버리고, 목표보다 많이 쌓인 채면 0.25초에 한 조각씩 따라잡는다(지연이 일정하게).
 * - 멈춤: 이어폰이 빠지면(ACTION_AUDIO_BECOMING_NOISY), 전화 등으로 오디오 포커스를 잃으면 재생을 멈추고 노트북에 알린다
 *   (노트북은 그동안 소리를 보내지 않는다). 포커스를 되찾으면 자동 재개하지만, 이어폰이 빠진 경우·포커스를 아예 뺏긴 경우는 사용자가 눌러야 한다.
 * - 밤 음량 제한: 켜 두면 미디어 음량이 상한을 넘지 않게 0.3초마다 눌러 준다.
 * - 연결이 끊기면(0.3초 점검) 멈춘다. 모든 상태 변경은 메인 스레드에서 한다(소리 조각 받기만 연결 읽기 스레드).
 * 실기기(Android·Wi-Fi·이어폰·전화)에서는 확인하지 못했다.
 */
object AudioCastPlayer {
    enum class Phase { IDLE, STARTING, ACTIVE, PAUSED }

    /** 화면이 읽는 상태(스냅샷이라 복사해서 쓴다). */
    data class Ui(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val bufferedMs: Int = 0,
        val droppedChunks: Long = 0,
        val missingChunks: Long = 0,
        val pauseReason: String? = null,
    )

    var ui by mutableStateOf(Ui())
        private set

    private const val START_TIMEOUT_MS = 8_000L
    private const val TICK_MS = 300L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-audio-io").apply { isDaemon = true } }

    private lateinit var ctx: Context

    // 세션 상태(메인 스레드가 바꾸고, 데이터 수신 스레드는 @Volatile 필드만 읽는다)
    @Volatile private var phase = Phase.IDLE
    @Volatile private var deviceId: String = ""
    @Volatile private var session: Long = -1
    private var pendingReq: String? = null
    private var queue = PcmQueue(PcmQueue.DEFAULT_LIMIT_MS)
    private val gate = PauseGate()
    private val seq = SeqTracker()
    private val received = AtomicLong(0)

    private var track: AudioTrack? = null
    /** 세션마다 새로 만드는 "재생 중" 표시. 이전 세션의 재생 스레드가 새 세션 값을 읽지 않도록 스레드에 직접 넘긴다. */
    @Volatile private var runFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private var writer: Thread? = null
    private var am: AudioManager? = null
    private var focus: AudioFocusRequest? = null
    private var noisy: BroadcastReceiver? = null
    private var wifiLock: WifiManager.WifiLock? = null

    fun isRunning(): Boolean = phase != Phase.IDLE

    private fun publish(message: String? = null) {
        val cur = ui
        ui = Ui(
            phase = phase,
            message = message ?: cur.message,
            bufferedMs = queue.bufferedMs,
            droppedChunks = queue.droppedChunks,
            missingChunks = seq.missing,
            pauseReason = gate.top(),
        )
    }

    // ───────────── 시작 ─────────────

    /** 직접 연결된 노트북이 소리 보내기를 지원하는가. */
    fun supported(deviceId: String): Boolean = LinkRuntime.peerFeatures(deviceId)?.contains(AudioCastMessages.FEATURE) == true

    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** 켜기. 메인 스레드에서 부른다. 결과는 [ui]로 보인다. */
    fun start(context: Context, device: String) {
        ctx = context.applicationContext
        if (phase != Phase.IDLE) return
        if (!direct(device)) { publish(AudioCastMessages.statusText("no_link", null)); return }
        if (!supported(device)) { publish(AudioCastMessages.statusText("unsupported", null)); return }
        deviceId = device
        queue = PcmQueue(AudioCastPrefs.limitMs(ctx))
        gate.clear(); seq.reset(); received.set(0); session = -1
        phase = Phase.STARTING
        val req = AudioCastMessages.newReq()
        pendingReq = req
        publish(ctx.getString(R.string.audio_starting))
        main.postDelayed({ if (phase == Phase.STARTING && pendingReq == req) failStart("no_answer", null) }, START_TIMEOUT_MS)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(device, MsgType.AUDIO_START_REQUEST, AudioCastMessages.startRequest(req)) }.getOrDefault(false)
            if (!ok) main.post { if (phase == Phase.STARTING && pendingReq == req) failStart("send_failed", null) }
        }
    }

    private fun failStart(status: String, message: String?) {
        pendingReq = null
        phase = Phase.IDLE
        publish(AudioCastMessages.statusText(status, message))
    }

    // ───────────── 받기 ─────────────

    /** LinkRuntime의 프레임 처리기에서 불린다(연결 읽기 스레드: 오래 막지 말 것). */
    fun onFrame(id: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.AUDIO_DATA -> {
                if (phase != Phase.ACTIVE || !id.equals(deviceId, ignoreCase = true)) return
                val d = AudioCastMessages.unpackData(body) ?: return
                if (d.session != session) return
                if (seq.isOld(d.seq)) return // 중복·되돌아온 조각을 틀면 소리가 되감긴다
                val gap = seq.onSeq(d.seq)
                if (!gate.playing) return // 멈춘 동안 온 조각(멈춤을 알리기 전에 보낸 것)은 버린다
                queue.offer(d.pcm, d.offset, seam = gap > 0) // 번호가 건너뛰었으면 이음매 표시
                received.incrementAndGet()
            }
            MsgType.AUDIO_START_ACCEPT -> {
                val a = AudioCastMessages.parseAccept(body)
                main.post {
                    // 수락이 오기 전에 껐거나 시간이 지났으면 노트북은 모르고 계속 보낸다: 그 세션을 바로 끄라고 알린다.
                    if (a != null && a.ok && (phase != Phase.STARTING || a.req != pendingReq)) {
                        if (a.session != session) io.execute { runCatching { LinkRuntime.sendScreenFrame(id, MsgType.AUDIO_STOP, AudioCastMessages.stop(a.session, "user")) } }
                        return@post
                    }
                    if (phase != Phase.STARTING || !id.equals(deviceId, ignoreCase = true)) return@post
                    if (a == null) { failStart("error", "노트북이 보낸 소리 형식을 이해하지 못했어요."); return@post }
                    if (a.req != pendingReq) return@post
                    pendingReq = null
                    if (!a.ok) failStart(a.status, a.message) else begin(a)
                }
            }
            MsgType.AUDIO_STOP -> {
                val s = AudioCastMessages.parseStop(body) ?: return
                main.post {
                    if (phase == Phase.IDLE || !id.equals(deviceId, ignoreCase = true)) return@post
                    if (s.session == session) end(AudioCastMessages.stopText(s.reason), notifyLaptop = false)
                }
            }
            else -> {}
        }
    }

    private fun begin(a: AudioCastMessages.Accept) {
        val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am = manager
        session = a.session
        // 밤 음량 제한은 소리가 나기 전에 먼저 적용한다.
        enforceNightCap()
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val fr = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener({ change -> onFocus(change) }, main)
            .build()
        if (manager.requestAudioFocus(fr) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            sendStopToLaptop("focus_denied")
            am = null; session = -1; phase = Phase.IDLE
            publish("다른 앱(전화 등)이 소리를 쓰는 중이라 시작하지 못했어요.")
            return
        }
        focus = fr
        val t = runCatching {
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(AudioCastMessages.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            val min = AudioTrack.getMinBufferSize(AudioCastMessages.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val size = TrackSizing.bufferBytes(min)
            // 지터 버퍼가 따로 있으므로 초저지연 경로(LOW_LATENCY)는 쓰지 않는다: 그 경로는 버퍼가 작아 조금만 늦어도 끊긴다.
            AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt).setBufferSizeInBytes(size)
                .setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE).build()
        }.getOrNull()
        if (t == null || t.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { t?.release() }
            runCatching { manager.abandonAudioFocusRequest(fr) }
            focus = null; am = null
            sendStopToLaptop("player_error")
            session = -1; phase = Phase.IDLE
            publish("폰에서 소리를 틀 준비를 하지 못했어요.")
            return
        }
        track = t
        val nr = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause(PauseGate.NOISY) }
        }
        noisy = nr
        runCatching { ctx.registerReceiver(nr, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
        wifiLock = runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "linkbridge:audio").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        AudioCastService.start(ctx)
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        runFlag = alive
        val q = queue
        phase = Phase.ACTIVE
        writer = Thread({ writeLoop(t, alive, q) }, "lb-audio-play").also { it.priority = Thread.MAX_PRIORITY; it.start() }
        publish(ctx.getString(R.string.audio_playing))
        main.postDelayed(tick, TICK_MS)
    }

    // ───────────── 재생 ─────────────

    private fun writeLoop(t: AudioTrack, alive: java.util.concurrent.atomic.AtomicBoolean, queue: PcmQueue) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val soft = Declicker()
        var wasPlaying = true
        runCatching { t.play() }
        while (alive.get()) {
            val p = gate.playing
            if (p != wasPlaying) {
                runCatching { if (p) { if (alive.get()) queue.clear(); soft.reset(); t.play() } else { t.pause(); t.flush(); if (alive.get()) queue.clear() } }
                wasPlaying = p
            }
            if (!p) { try { Thread.sleep(50) } catch (_: InterruptedException) {}; continue }
            val chunk = queue.pollChunk(40)
            if (chunk == null) {
                // 소리가 끊겼다(채우는 중·소리 없음): 마지막 값을 0까지 내려 "딱" 소리를 막는다. 그 뒤는 AudioTrack이 무음으로 채운다.
                soft.fadeOut()?.let { tail -> writeAll(t, tail, alive) }
                continue
            }
            soft.process(chunk.pcm, chunk.seam)
            if (!writeAll(t, chunk.pcm, alive)) return
        }
    }

    /** 끝까지 쓴다. 장치 오류면 소리를 끝내고 false. */
    private fun writeAll(t: AudioTrack, c: ByteArray, alive: java.util.concurrent.atomic.AtomicBoolean): Boolean {
        var off = 0
        while (off < c.size && alive.get() && gate.playing) {
            val n = runCatching { t.write(c, off, c.size - off, AudioTrack.WRITE_BLOCKING) }.getOrDefault(-1)
            if (n < 0) { if (!alive.get()) return false; main.post { if (alive.get() && phase != Phase.IDLE) end("소리를 틀다가 문제가 생겨 멈췄어요.", notifyLaptop = true) }; return false }
            off += n
        }
        return true
    }

    // ───────────── 멈춤·재개 ─────────────

    private fun onFocus(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause(PauseGate.FOCUS)
            AudioManager.AUDIOFOCUS_LOSS -> pause(PauseGate.FOCUS_LOST)
            AudioManager.AUDIOFOCUS_GAIN -> resume(PauseGate.FOCUS)
            else -> {} // LOSS_TRANSIENT_CAN_DUCK: 시스템이 알아서 줄인다
        }
    }

    private fun pause(reason: String) {
        if (phase != Phase.ACTIVE && phase != Phase.PAUSED) return
        val was = gate.playing
        gate.pause(reason)
        if (was) {
            phase = Phase.PAUSED
            sendState(false, reason)
        }
        publish(PauseGate.text(gate.top()))
    }

    private fun resume(reason: String) {
        if (phase != Phase.PAUSED) return
        // 포커스를 되찾았어도 이어폰이 빠진 상태 등 다른 이유가 남아 있으면 계속 멈춰 있는다.
        if (gate.resume(reason)) { phase = Phase.ACTIVE; sendState(true, null); publish(ctx.getString(R.string.audio_playing)) }
        else publish(PauseGate.text(gate.top()))
    }

    /** [다시 재생] 버튼: 이어폰 빠짐·포커스 상실 등으로 멈춘 것을 사용자가 풀어 준다. */
    fun userResume() {
        if (phase != Phase.PAUSED) return
        val m = am ?: return
        // 포커스를 다시 요청한다(못 얻으면 계속 멈춤).
        val fr = focus
        if (fr != null && m.requestAudioFocus(fr) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            publish("아직 다른 앱이 소리를 쓰고 있어요. 잠시 뒤에 다시 눌러 주세요.")
            return
        }
        gate.userResume()
        phase = Phase.ACTIVE
        sendState(true, null)
        publish(ctx.getString(R.string.audio_playing))
    }

    private fun sendState(playing: Boolean, reason: String?) {
        val d = deviceId; val s = session
        io.execute { runCatching { LinkRuntime.sendScreenFrame(d, MsgType.AUDIO_STATE, AudioCastMessages.state(s, playing, reason)) } }
    }

    private fun sendStopToLaptop(reason: String) {
        val d = deviceId; val s = session
        if (s < 0) return
        io.execute { runCatching { LinkRuntime.sendScreenFrame(d, MsgType.AUDIO_STOP, AudioCastMessages.stop(s, reason)) } }
    }

    // ───────────── 끝내기 ─────────────

    /** 끄기(사용자·알림의 [끝내기]). 메인 스레드가 아니어도 된다. */
    fun stop() {
        // 메인 스레드에서는 **바로** 끝낸다: 뒤로 미루면 링이 옛 상태('소리 끄기')를 다시 그려 안 눌린 것처럼 보이고, 한 번 더 누르면 다시 켜졌다.
        if (Looper.myLooper() == Looper.getMainLooper()) stopNow() else main.post { stopNow() }
    }

    private fun stopNow() { if (phase != Phase.IDLE) end("소리를 껐어요.", notifyLaptop = true) }

    private fun end(message: String, notifyLaptop: Boolean) {
        if (phase == Phase.IDLE) return
        val wasStarting = phase == Phase.STARTING
        if (notifyLaptop && !wasStarting) sendStopToLaptop("user")
        phase = Phase.IDLE
        pendingReq = null
        runFlag.set(false)
        queue.wake()
        main.removeCallbacks(tick)
        val t = track; val w = writer
        track = null; writer = null
        runCatching { t?.pause(); t?.flush() }
        runCatching { w?.join(300) }
        runCatching { t?.release() }
        noisy?.let { runCatching { ctx.unregisterReceiver(it) } }; noisy = null
        focus?.let { f -> runCatching { am?.abandonAudioFocusRequest(f) } }; focus = null
        am = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }; wifiLock = null
        AudioCastService.stop(ctx)
        session = -1
        gate.clear()
        queue.clear()
        publish(message)
    }

    // ───────────── 0.3초 점검: 연결·밤 음량·화면 갱신 ─────────────

    private val tick = object : Runnable {
        override fun run() {
            if (phase == Phase.IDLE) return
            if (!direct(deviceId)) { end("노트북과 연결이 끊겨 소리를 멈췄어요.", notifyLaptop = false); return }
            enforceNightCap()
            publish()
            main.postDelayed(this, TICK_MS)
        }
    }

    // ───────────── 음량 ─────────────

    private fun audio(c: Context) = c.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun maxVolume(c: Context): Int = audio(c).getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    fun volume(c: Context): Int = audio(c).getStreamVolume(AudioManager.STREAM_MUSIC)

    /** 폰 미디어 음량을 바꾼다. 밤 제한이 켜져 있으면 상한까지만. 실제로 적용된 값을 돌려준다. */
    fun setVolume(c: Context, v: Int): Int {
        val a = audio(c)
        val max = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val eff = NightLimit.effective(v, max, AudioCastPrefs.nightOn(c), AudioCastPrefs.nightPercent(c))
        runCatching { a.setStreamVolume(AudioManager.STREAM_MUSIC, eff, 0) }
        return eff
    }

    /** 밤 제한이 켜져 있고 지금 음량이 상한보다 크면 상한으로 내린다. */
    fun enforceNightCap(c: Context = ctx) {
        if (!AudioCastPrefs.nightOn(c)) return
        val a = audio(c)
        val max = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = a.getStreamVolume(AudioManager.STREAM_MUSIC)
        val eff = NightLimit.effective(cur, max, true, AudioCastPrefs.nightPercent(c))
        if (eff < cur) runCatching { a.setStreamVolume(AudioManager.STREAM_MUSIC, eff, 0) }
    }

    /** 지연 한도(ms)를 바꾼다. 소리를 듣는 중이면 바로 적용된다. */
    fun setLimit(c: Context, ms: Int) {
        AudioCastPrefs.setLimitMs(c, ms)
        if (phase != Phase.IDLE) queue.setLimit(ms)
    }

    /** 이어폰·블루투스 출력이 연결돼 있는가(안내용). */
    fun headsetConnected(c: Context): Boolean = audio(c).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        when (it.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            -> true
            else -> false
        }
    }
}
