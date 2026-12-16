package app.linkbridge.ui

import android.content.Context
import app.linkbridge.core.FeatureAvailability
import app.linkbridge.link.AudioCastPlayer
import app.linkbridge.link.LinkRuntime

/**
 * 링(도넛 다이얼)의 항목 중 핸드폰 마우스·화면 보기 두 화면이 함께 쓰는 것과, 못 쓸 때의 이유 판정.
 * 링 구조(1단계 → 2단계)는 각 화면이 이 부품으로 짠다. 입력(마우스·키) 동작 자체는 건드리지 않는다.
 */
object RingCatalog {
    /** 이동 항목 클래스 → 노트북이 알려야 하는 기능 이름. 목록에 없는 화면은 기능 조건이 없다. */
    private fun featureOf(className: String): String? = when {
        className.endsWith("LayoutActivity") -> "layout"
        className.endsWith("WebControlActivity") -> "web"
        className.endsWith("CmdActivity") -> "cmd"
        className.endsWith("TouchpadActivity") -> "remote_control"
        className.endsWith("ScreenViewerActivity") -> "screen_view"
        else -> null
    }

    /** 이동 항목을 못 쓰면 한 단어 이유, 쓸 수 있으면 null. */
    fun openReason(ctx: Context, device: String?, className: String): String? {
        if (!DialMenuView.canOpen(ctx, className)) return DialModel.WHY_UNSUPPORTED
        val need = featureOf(className) ?: return null
        val d = device ?: return DialModel.WHY_NO_LINK
        val f = LinkRuntime.peerFeatures(d) ?: return DialModel.WHY_NO_LINK
        return if (need in f) null else DialModel.WHY_NOT_ALLOWED
    }

    fun env(ctx: Context, device: String?, hasGyro: Boolean) = DialModel.Env({ openReason(ctx, device, it) }, hasGyro)

    /** 편집 단축키(허용되는 조합만; 막힌 조합은 [DialModel.resolve] 가 다시 거른다). */
    fun editKeys(): List<DialAction> {
        fun keys(id: String, label: String, desc: String, k: KeySpec) = DialAction.Keys(id, label, desc, listOf(k))
        return listOf(
            keys("copy", "복사", "복사 (Ctrl+C)", KeySpec("c", listOf("ctrl"))),
            keys("paste", "붙여\n넣기", "붙여넣기 (Ctrl+V)", KeySpec("v", listOf("ctrl"))),
            keys("cut", "잘라\n내기", "잘라내기 (Ctrl+X)", KeySpec("x", listOf("ctrl"))),
            keys("undo", "실행\n취소", "실행 취소 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "Esc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
        )
    }

    /** 소리 넘겨받기 켜고 끄기. 노트북이 `audio_cast` 를 알리지 않으면(허용 꺼짐·같은 Wi-Fi 아님) 회색 항목이 된다. */
    fun audio(ctx: Context, device: String?): DialAction {
        val ok = device != null && AudioCastPlayer.supported(device) && AudioCastPlayer.direct(device)
        val label = { if (AudioCastPlayer.isRunning()) "소리\n끄기" else "소리\n받기" }
        if (!ok) return DialAction.Disabled("audio", "소리\n받기", "노트북 소리를 폰으로 받기", if (device != null && LinkRuntime.peerFeatures(device) != null) DialModel.WHY_NOT_ALLOWED else DialModel.WHY_NO_LINK)
        return DialAction.Toggle("audio", label, "노트북 소리를 폰 이어폰·스피커로 받기(다시 누르면 끔)", { AudioCastPlayer.isRunning() }, {
            if (AudioCastPlayer.isRunning()) AudioCastPlayer.stop() else AudioCastPlayer.start(ctx.applicationContext, device!!)
        }, keepOpen = false)
    }

    /** 허용 꺼짐 안내 문장(조종 탭에서 쓴다). */
    fun screenOffSentence(): String = FeatureAvailability.offText("폰이 화면 보기·조작 허용", "조종 허용")
}
