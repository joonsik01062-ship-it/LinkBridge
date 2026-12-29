package app.linkbridge.ui.voice

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.linkbridge.core.AegisReply
import app.linkbridge.core.RuleAnswer
import app.linkbridge.core.RuleTalk
import app.linkbridge.core.TalkBrain
import app.linkbridge.core.TalkReply
import app.linkbridge.core.TalkState
import app.linkbridge.core.VoiceReply
import org.json.JSONObject

/**
 * 이지스의 대답: 안 보이는 웹 화면에 대답 만드는 글 파일 하나(aegis-brain.js)만 올려 놓고 묻는다.
 * 인터넷·파일·앱 기능에는 닿지 못하고, 글을 주고받기만 한다. [open]한 동안만 있고 [close]하면 나눈 말까지 사라진다.
 * 모두 화면 스레드에서 부른다. 들은 말과 대답은 기록하지 않는다.
 */
class AegisTalk(private val ctx: Context, private val main: Handler) : TalkBrain, RuleTalk {
    private var web: WebView? = null
    private var ready = false
    private var opened = false
    /** 켤 때마다 바뀌는 번호: 앞서 연 것의 늦은 답을 버린다. */
    private var gen = 0
    private var crashes = 0
    /** 대답이 다음 대답을 위해 돌려준 것(메모리에만). */
    private var state = "{}"
    /** 준비되면 할 것. */
    private var wait: (() -> Unit)? = null

    /** 지금 대답할 수 있는가(시험용). */
    val isReady get() = ready

    fun open() {
        if (opened) return
        opened = true; crashes = 0
        load(START_MS)
    }

    fun close() { opened = false; wait = null; drop() }

    private fun drop() {
        gen++; ready = false; state = "{}"
        val w = web ?: return
        web = null
        runCatching { w.stopLoading(); w.destroy() }
    }

    private fun load(delayMs: Long) {
        val g = ++gen
        Thread({
            val js = runCatching { ctx.assets.open(FILE).use { it.readBytes().decodeToString() } }.getOrNull()
            // 켜는 순간의 화면 움직임이 끊기지 않게 조금 뒤에 만든다.
            if (js != null) main.postDelayed({ if (g == gen && opened) make(g, js) }, delayMs)
        }, "aegis-load").start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun make(g: Int, js: String) {
        // 폰의 웹 화면 부품이 꺼져 있거나 업데이트 중이면 만들 수 없다: 대화만 못 하고 나머지는 그대로 된다.
        val w = runCatching { WebView(ctx) }.getOrNull() ?: return
        web = w
        w.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_CACHE_ONLY
        }
        w.webViewClient = object : WebViewClient() {
            private var begun = false
            override fun onPageFinished(v: WebView, url: String?) {
                if (begun || g != gen) return
                begun = true
                v.evaluateJavascript("$js\n;1") {
                    // 첫 대답은 느리므로 미리 한 번 시켜 둔다.
                    if (g == gen) v.evaluateJavascript(call("안녕", "{}", false)) { r -> if (g == gen && r != null && r != "null") { ready = true; wait?.also { f -> wait = null; f() } } }
                }
            }
            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (v !== web) { runCatching { v.destroy() }; return true }
                drop()
                if (opened && ++crashes <= MAX_CRASH) load(0)
                return true // 우리 앱은 꺼지지 않는다
            }
        }
        w.loadUrl("about:blank")
    }

    override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) = ask(text, now, state) { done(it.reply) }

    /** 대답과 함께, 얼마나 분명한 답인지도 준다. */
    override fun ask(text: String, now: Long, state: TalkState, done: (RuleAnswer) -> Unit) {
        if (!opened) { done(RuleAnswer(TalkReply(VoiceReply.TALK_OFF, known = false))); return }
        var over = false
        fun end(r: RuleAnswer) { if (!over) { over = true; done(r) } }
        val g = gen
        val ask = {
            val at = gen
            web?.evaluateJavascript(call(text, this.state, state.asking)) { raw ->
                val said = if (at != gen) null else runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
                val r = said?.let(AegisReply::read)
                // 늦게 와서 못 들려준 대답은 나눈 말로 치지 않는다.
                if (!over && r != null) this.state = r.state
                end(if (r == null) SLOW else RuleAnswer.of(said, r.reply))
            } ?: end(SLOW)
        }
        main.postDelayed({
            if (over) return@postDelayed
            wait = null
            // 다 준비됐는데도 답이 없으면 멎은 것이다: 버리고 새로 올린다.
            if (ready && g == gen) { web?.webViewRenderProcess?.terminate() }
            end(SLOW)
        }, LIMIT_MS)
        if (ready) ask() else wait = { if (!over) ask() }
    }

    companion object {
        const val FILE = "aegis-brain.js"
        /** 이 안에 답이 없으면 못 한다고 말한다. */
        const val LIMIT_MS = 1_500L
        private const val START_MS = 400L
        private const val MAX_CRASH = 2
        private val SLOW = RuleAnswer(TalkReply(VoiceReply.SLOW, known = false))

        /** 물어 둔 알람이 끝났으면([asking]=false) 기억에서 지우고 묻는다. 말은 글자 그대로만 들어간다. */
        private fun call(text: String, state: String, asking: Boolean) =
            "(function(t,s,a){try{if(!a){var o=JSON.parse(s);delete o.pend;s=JSON.stringify(o)}return AegisBrain.reply(t,Date.now(),s)}catch(e){return null}})(${JSONObject.quote(text)},${JSONObject.quote(state)},$asking)"
    }
}
