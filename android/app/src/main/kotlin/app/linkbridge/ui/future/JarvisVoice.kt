package app.linkbridge.ui.future

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.linkbridge.core.JarvisCmd
import app.linkbridge.core.JarvisCommand
import app.linkbridge.core.JarvisFlow
import app.linkbridge.core.WinBox

/**
 * 자비스식 음성 명령 화면부(마이크 → 인식된 말 표시 → 명령 해석은 lbcore [JarvisCommand] → 실행은 [Host]).
 * - 마이크는 [start] 로 듣는 동안만 켠다. 끝·오류·화면 이탈·[cancel] 에서 인식기를 놓는다. 말소리와 인식된 글은 저장하지도 보내지도 않는다
 *   (폰의 음성 인식 서비스가 인터넷을 쓸 수 있는지는 그 서비스 소관이라 화면에 안내한다.).
 * - 인식기는 말할 때마다 새로 만든다. 서비스 오류면 새 인식기로 1번 더 해 보고, 그래도 안 되면 시스템 음성 입력 창으로 바꾼다
 *   (삼성 등에서 앱 안 인식기가 '코드 5'로 실패하던 것). 창이 떠 있는 동안 화면이 pause 돼도 가리킨 창·확인 대기는 남는다.
 * - 대상은 마이크를 누른 **그 순간** 가리키던 창으로 고정한다(말하는 사이 포인터가 움직여도 바뀌지 않는다).
 * - 닫기 같은 위험 명령은 항상 [실행]/[취소] 확인을 한 번 더 받는다(말로 "응/아니"도 되고 버튼도 된다).
 */
class JarvisVoice(private val act: Activity, private val host: Host) {
    interface Host {
        /** 지금 가리키는 창(없으면 null). */
        fun target(): WinBox?
        /** 명령을 실행하고 화면에 보일 한 줄 결과를 돌려준다. */
        fun execute(cmd: JarvisCmd, box: WinBox, note: String?): String
        /** 인식 중에는 센서·잠금 판단을 부르는 쪽이 한다: 지금 써도 되는가. */
        fun allowed(): Boolean
        /** 권한창을 띄우기 직전. */
        fun beforePermission() {}
    }

    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.resources.displayMetrics).toInt()

    /** 화면 쪽: 음성 입력 창이 닫혔다. */
    var onDialogClosed: () -> Unit = {}

    val supported: Boolean get() = SpeechRecognizer.isRecognitionAvailable(act)
    /** 쓸 수 없는 이유(쓸 수 있으면 null). */
    fun reason(): String? = if (!supported) "이 폰에는 음성 인식 서비스가 없어요. (설정 > 앱 > 기본 앱 > 음성 입력에서 구글 음성 인식 등을 켜 주세요)" else null

    private var rec: SpeechRecognizer? = null
    private var listening = false
    /** 지난 인식기의 늦은 콜백을 버리기 위한 번호. */
    private var gen = 0
    private var retried = false
    private var gotReady = false
    /** 앱 안 인식기가 두 번 다 실패하면 이 화면에서는 바로 시스템 창을 쓴다. */
    private var useDialog = false
    /** 시스템 음성 입력 창이 떠 있다(화면이 가려져도 세션·대기를 지우지 않는다). */
    var dialogOpen = false; private set
    private var dialogHeard: String? = null
    private var deliverTries = 0
    private var snap: WinBox? = null
    /** 듣기→해석→확인→실행 흐름(순수 상태 기계, lbcore). 이 클래스는 화면·마이크만 맡는다. */
    private val flow = JarvisFlow()
    private var pendingBox: WinBox? = null
    private val pending get() = flow.pending
    private val giveUp = Runnable {
        if (!gotReady) { failed(); return@Runnable } // 서비스가 아무 답도 없다
        finishListening()
        val ask = pending != null
        show(if (ask) "말소리가 들리지 않았어요. 마이크를 다시 눌러 주세요(또는 아래 버튼)." else "말소리가 들리지 않았어요. 마이크를 다시 눌러 주세요.", heard = null, confirm = ask)
    }
    private val retry = Runnable { if (listening) startRecognizer() }
    private val deliver = Runnable { deliverDialog() }

    private lateinit var card: LinearLayout
    private lateinit var title: TextView
    private lateinit var heardTv: TextView
    private lateinit var resultTv: TextView
    private lateinit var yes: Button
    private lateinit var no: Button
    private val hide = Runnable { if (::card.isInitialized && pending == null && !listening) card.visibility = View.GONE }

    val isListening: Boolean get() = listening
    val isConfirming: Boolean get() = pending != null

    fun attach(root: FrameLayout) {
        title = TextView(act).apply { setTextColor(0xFF80DEEA.toInt()); textSize = 13f }
        heardTv = TextView(act).apply { setTextColor(Color.WHITE); textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        resultTv = TextView(act).apply { setTextColor(0xFFFFE082.toInt()); textSize = 14f }
        yes = Button(act).apply { text = "실행"; isAllCaps = false; setOnClickListener { answer(true) } }
        no = Button(act).apply { text = "취소"; isAllCaps = false; setOnClickListener { answer(false) } }
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; addView(yes); addView(no) }
        card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setPadding(dp(16f), dp(12f), dp(16f), dp(8f))
            background = GradientDrawable().apply { setColor(0xEE06121F.toInt()); cornerRadius = dp(14f).toFloat(); setStroke(dp(1.5f), 0xFF00E5FF.toInt()) }
            addView(title); addView(heardTv); addView(resultTv); addView(row)
            row.visibility = View.GONE; tag = row
        }
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(14f), 0, dp(14f), dp(76f)) })
    }

    private fun rowView() = card.tag as LinearLayout

    private fun show(result: String, heard: String?, titleText: String? = null, confirm: Boolean = false) {
        card.visibility = View.VISIBLE
        title.text = titleText ?: (snap?.let { "가리킨 창: " + it.name.take(30) } ?: "")
        heardTv.text = heard?.let { "“$it”" } ?: ""
        heardTv.visibility = if (heard.isNullOrEmpty()) View.GONE else View.VISIBLE
        resultTv.text = result
        rowView().visibility = if (confirm) View.VISIBLE else View.GONE
        main.removeCallbacks(hide)
        if (!confirm && !listening) main.postDelayed(hide, 6000)
    }

    /** 마이크 버튼. 듣는 중이면 멈춘다. 확인 질문 중이면 "응/아니" 대답을 듣는다. */
    fun start() {
        if (dialogOpen || dialogHeard != null) return
        if (listening) { cancel(); return }
        if (!host.allowed()) { show("지금은 못 들어요: 가리키기가 잠겨 있거나 기준 맞추는 중(3초)이에요. 잠시 뒤 다시 눌러 주세요.", null, "잠깐만요"); return }
        if (pending == null) {
            val t = host.target()
            if (t == null) { show("먼저 폰으로 노트북 창을 가리킨 다음 🎤를 눌러 주세요(창 정보는 Windows 노트북만).", null, "가리킨 창이 없어요"); return }
            snap = t // 누른 시점의 창으로 확정
        }
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wantAfterPermission = true
            host.beforePermission()
            act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        listen()
    }

    private var wantAfterPermission = false

    /** 말로 조작을 켜는 순간 마이크 권한을 미리 받는다(가리키는 도중에 권한창이 끼어들지 않게). */
    fun prepare() {
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        host.beforePermission()
        act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    fun onPermissionResult(code: Int, granted: Boolean) {
        if (code != REQ_MIC) return
        val want = wantAfterPermission; wantAfterPermission = false
        if (!want) return
        // 권한창이 떠 있던 사이 가리키기가 잠깐 멈췄다 다시 맞추므로 바로 듣지 않는다(예전에는 늘 '잠겨 있다'로 끝났다).
        if (granted) show("마이크를 허용했어요. 🎤를 한 번 더 눌러 말해 주세요.", null, "준비됐어요")
        else show("마이크 권한이 없어 말로 조작할 수 없어요. 폰 설정 > 앱 > LinkBridge > 권한에서 마이크를 허용해 주세요.", null, "마이크 권한 필요")
    }

    private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

    private fun listen() {
        if (useDialog || !supported) { openDialog(); return }
        retried = false
        listening = true
        show(if (pending != null) "‘실행’ 또는 ‘취소’라고 말해 주세요" else "듣는 중… 예: " + JarvisCommand.EXAMPLES.take(3).joinToString(" / "), null, null, confirm = pending != null)
        startRecognizer()
    }

    private fun startRecognizer() {
        destroyRecognizer()
        val g = gen
        gotReady = false
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(act) }.getOrNull() ?: run { failed(); return }
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { if (g == gen) gotReady = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                if (g != gen || !listening) return
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (t.isNotEmpty()) show("듣는 중…", t, confirm = pending != null)
            }
            override fun onError(error: Int) {
                if (g != gen) return
                if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) { failed(); return }
                finishListening()
                // 확인 대기 중이었다면 대기를 지우고(안전하게 취소) 확인 버튼도 함께 감춘다
                val st = flow.error("말소리를 못 알아들었어요. 마이크를 다시 눌러 주세요.") as JarvisFlow.Step.Say
                pendingBox = null
                show(st.text, null)
            }
            override fun onResults(results: Bundle?) {
                if (g != gen) return
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                finishListening()
                handle(heard)
            }
        })
        main.removeCallbacks(giveUp); main.postDelayed(giveUp, 9000)
        FxRuntime.holdMic(this, true) // 박수 듣기가 마이크를 잡고 있으면 음성 인식이 실패한다
        // 박수 듣기가 마이크를 놓을 틈을 준다.
        main.postDelayed({ if (g == gen && listening) runCatching { r.startListening(intent()) }.onFailure { failed() } }, 150)
    }

    /** 서비스 쪽 실패: 새 인식기로 한 번 더, 그래도 안 되면 시스템 음성 입력 창. */
    private fun failed() {
        main.removeCallbacks(giveUp); destroyRecognizer()
        if (!retried) { retried = true; main.removeCallbacks(retry); main.postDelayed(retry, 350); return }
        listening = false; useDialog = true
        openDialog()
    }

    private fun openDialog() {
        finishListening()
        main.removeCallbacks(hide)
        show(if (pending != null) "음성 입력 창에 ‘실행’ 또는 ‘취소’라고 말해 주세요" else "음성 입력 창에 말해 주세요", null, confirm = pending != null)
        main.removeCallbacks(hide)
        dialogOpen = true
        FxRuntime.holdMic(this, true)
        host.beforePermission() // 창이 뜬 동안 잠그지 않는다
        val i = intent().putExtra(RecognizerIntent.EXTRA_PROMPT, if (pending != null) "‘실행’ 또는 ‘취소’" else "예: " + JarvisCommand.EXAMPLES.take(3).joinToString(" / "))
        runCatching { @Suppress("DEPRECATION") act.startActivityForResult(i, REQ_SPEECH) }.onFailure {
            dialogOpen = false; onDialogClosed()
            FxRuntime.holdMic(this, false)
            val st = flow.error("이 폰에서 음성 입력을 열 수 없어요. Play 스토어에서 ‘Google’ 앱을 켜고 업데이트한 뒤, 설정 > 앱 > 기본 앱 > 음성 입력을 확인해 주세요.") as JarvisFlow.Step.Say
            pendingBox = null
            show(st.text, null)
        }
    }

    /** 화면(Activity)의 onActivityResult 에서 부른다. 가리키기가 다시 시작해 기준을 맞춘 뒤에 처리한다. */
    fun onActivityResult(code: Int, resultCode: Int, data: Intent?) {
        if (code != REQ_SPEECH || !dialogOpen) return
        dialogOpen = false; onDialogClosed()
        FxRuntime.holdMic(this, false)
        dialogHeard = if (resultCode == Activity.RESULT_OK) data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty() else ""
        deliverTries = 0
        main.removeCallbacks(deliver); main.postDelayed(deliver, 100)
    }

    private fun deliverDialog() {
        val heard = dialogHeard ?: return
        if (heard.isBlank()) {
            dialogHeard = null
            val ask = pending != null
            show("말소리를 못 받았어요. 마이크를 다시 눌러 말해 주세요." + if (ask) " (아래 버튼도 돼요)" else "", null, confirm = ask)
            return
        }
        if (!host.allowed() && deliverTries++ < 40) {
            show("기준을 다시 맞추는 중이에요. 폰을 노트북 쪽으로 겨눈 채 잠시만요…", heard, confirm = false)
            main.removeCallbacks(hide); main.postDelayed(deliver, 300)
            return
        }
        dialogHeard = null
        handle(heard)
    }

    private fun destroyRecognizer() {
        gen++
        runCatching { rec?.destroy() }; rec = null
    }

    private fun finishListening() {
        listening = false
        FxRuntime.holdMic(this, false)
        main.removeCallbacks(giveUp); main.removeCallbacks(retry)
        destroyRecognizer()
    }

    private fun handle(heard: String) {
        val box = snap
        when (val st = flow.heard(heard, host.allowed())) { // 확인 불필요 명령도 실행 직전에 allowed() 를 다시 본다
            is JarvisFlow.Step.Execute -> { if (box == null) show("가리킨 창이 없어요.", heard) else show(host.execute(st.cmd, box, st.note), heard) }
            is JarvisFlow.Step.Ask -> {
                if (box == null) { flow.cancel(); show("가리킨 창이 없어요.", heard); return }
                pendingBox = box
                show("정말 ‘${box.name.take(24)}’ 창을 ${st.cmd.label}할까요?\n(저장 안 한 변경이 있으면 그 프로그램이 직접 물어요)", heard, confirm = true)
            }
            is JarvisFlow.Step.Say -> { pendingBox = null; show(st.text, heard) }
            is JarvisFlow.Step.Reask -> show("‘실행’ 또는 ‘취소’로 대답해 주세요(또는 버튼).", heard, confirm = true)
        }
    }

    private fun answer(yesAnswer: Boolean) {
        if (flow.pending == null) return
        val box = pendingBox
        pendingBox = null
        finishListening()
        when (val st = flow.answer(yesAnswer, host.allowed())) {
            is JarvisFlow.Step.Execute -> if (box != null) show(host.execute(st.cmd, box, st.note), null) else show("취소했어요.", null)
            is JarvisFlow.Step.Say -> show(st.text, null)
            else -> {}
        }
    }

    /** 듣기·확인 대기를 모두 멈춘다(화면 이탈·잠금). */
    fun cancel() {
        dialogOpen = false; dialogHeard = null; main.removeCallbacks(deliver)
        finishListening(); flow.cancel(); pendingBox = null
        if (::card.isInitialized) { card.visibility = View.GONE; main.removeCallbacks(hide) }
    }

    /** 가리키기가 잠깐 멈췄다: 음성 입력 창 때문이면 가리킨 창·확인 대기를 남긴다. */
    fun pause() {
        if (dialogOpen || dialogHeard != null) finishListening() else cancel()
        if (dialogOpen) FxRuntime.holdMic(this, true) // 음성 입력 창이 떠 있는 동안에는 박수 듣기가 마이크를 잡지 않는다
    }

    fun release() {
        cancel(); wantAfterPermission = false
    }

    companion object { const val REQ_MIC = 4108; const val REQ_SPEECH = 4109 }
}
