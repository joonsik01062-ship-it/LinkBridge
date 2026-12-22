package app.linkbridge.ui.future

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import app.linkbridge.core.AirCalib
import app.linkbridge.core.AirMode

/** 허공 포인터 설정값(SharedPreferences). 기본값은 '여유 있는 쪽': 감도 3, 집게 3(살짝 닿아도), 영역 3(가장자리까지), 끌기 고정·2초 정지 자동 일시정지 켬. */
object AirPrefs {
    fun pinch(p: SharedPreferences) = p.getInt("air_pinch", 3)
    fun area(p: SharedPreferences) = p.getInt("air_area", 3)
    fun latch(p: SharedPreferences) = p.getBoolean("air_latch", true)
    fun rest(p: SharedPreferences) = p.getBoolean("air_rest", true)
    /** 손이 3초 안 보이면 미래 터치를 잠근다(손이 한 번 보인 뒤부터). 기본 꺼짐. */
    fun autoLock(p: SharedPreferences) = p.getBoolean("air_autolock", false)
    fun calibrated(p: SharedPreferences) = p.getBoolean("air_calib_done", false)
    fun apply(p: SharedPreferences, cam: HandAirCamera, sens: Int) { cam.engine.configure(sens, pinch(p), area(p), latch(p), rest(p)); cam.autoLockOnIdle = autoLock(p) }
}

/**
 * 허공 포인터 설정창과 첫 사용 3단계 보정(편한 위치 → 집게 세기 → 감도). 보정에는 켜진 카메라의 엔진 값을 읽는다(영상 저장 없음).
 * 대화창이 뜨는 동안 [setOwnDialog] 로 화면 포커스 상실이 '화면을 떠남'으로 처리되지 않게 한다.
 */
class HandAirSetup(
    private val act: Activity,
    private val prefs: SharedPreferences,
    private val cam: () -> HandAirCamera?,
    private val sens: () -> Int,
    private val setSens: (Int) -> Unit,
    private val setOwnDialog: (Boolean) -> Unit,
    private val reapply: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private fun slider(box: LinearLayout, title: String, max: Int, cur: Int, hint: (Int) -> String, onSet: (Int) -> Unit) {
        val t = TextView(act).apply { text = title + " · " + hint(cur); setPadding(0, dp(12), 0, dp(2)) }
        val sb = SeekBar(act).apply {
            this.max = max - 1; progress = cur - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { t.text = title + " · " + hint(p + 1); if (u) onSet(p + 1) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        box.addView(t); box.addView(sb)
    }

    fun showSettings() {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        slider(box, "감도(손 움직임 → 커서 속도)", 5, sens(), { if (it <= 2) "$it · 느리고 정밀" else if (it == 3) "$it · 보통(기본)" else "$it · 빠름" }) { setSens(it); reapply() }
        slider(box, "집게 넉넉함(살짝 닿아도 집기로 봄)", 5, AirPrefs.pinch(prefs), { if (it <= 2) "$it · 꼭 집어야 함" else if (it == 3) "$it · 넉넉(기본)" else "$it · 아주 넉넉(오작동 늘 수 있음)" }) { prefs.edit().putInt("air_pinch", it).apply(); reapply() }
        slider(box, "인식 영역(화면 가장자리·아래쪽 손)", 3, AirPrefs.area(prefs), { when (it) { 1 -> "$it · 좁게(가운데만)"; 2 -> "$it · 보통"; else -> "$it · 넓게(기본, 팔을 안 들어도 됨)" } }) { prefs.edit().putInt("air_area", it).apply(); reapply() }
        box.addView(CheckBox(act).apply { text = "가만히 집으면 끌기 고정(다시 집으면 놓기)"; isChecked = AirPrefs.latch(prefs); setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("air_latch", c).apply(); reapply() } })
        box.addView(CheckBox(act).apply { text = "손이 2초 가만히 있으면 자동 일시정지(움직이면 재개)"; isChecked = AirPrefs.rest(prefs); setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("air_rest", c).apply(); reapply() } })
        box.addView(CheckBox(act).apply { text = "손이 3초 동안 안 보이면 자동 잠금(손이 한 번 보인 뒤부터, 풀려면 위쪽 빨간 줄)"; isChecked = AirPrefs.autoLock(prefs); setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("air_autolock", c).apply(); reapply() } })
        setOwnDialog(true)
        AlertDialog.Builder(act).setTitle("허공 포인터 설정").setView(box).setPositiveButton("닫기", null).setNeutralButton("다시 보정") { _, _ -> showCalibration() }
            .setOnDismissListener { setOwnDialog(false) }.show()
    }

    /** 3단계 보정. 카메라가 켜져 있어야 의미가 있다(꺼져 있으면 값만 안내). */
    fun showCalibration() {
        setOwnDialog(true)
        step1()
    }

    private fun step1() {
        val msg = TextView(act).apply { setPadding(dp(20), dp(12), dp(20), dp(8)); text = "1/3 편한 위치\\n책상에 팔꿈치를 대고, 팔을 들지 않아도 되는 편한 높이에 손을 두세요. 폰 앞 카메라에 손이 보이면 [다음]이 켜져요.".replace("\\n", "\n") }
        val dlg = AlertDialog.Builder(act).setTitle("허공 포인터 보정").setView(msg).setPositiveButton("다음") { _, _ -> step2() }
            .setNegativeButton("나중에") { _, _ -> setOwnDialog(false) }.setOnCancelListener { setOwnDialog(false) }.show()
        val next = dlg.getButton(AlertDialog.BUTTON_POSITIVE).also { it.isEnabled = false }
        val poll = object : Runnable { override fun run() {
            if (!dlg.isShowing) return
            val seen = (cam()?.engine?.mode ?: AirMode.IDLE) != AirMode.IDLE
            next.isEnabled = seen
            msg.text = "1/3 편한 위치\n책상에 팔꿈치를 대고, 팔을 들지 않아도 되는 편한 높이에 손을 두세요.\n" + (if (seen) "✓ 손이 보여요. 이 높이가 편하면 [다음]" else "손이 아직 안 보여요(카메라를 향해 손을 펴 보세요)")
            main.postDelayed(this, 200)
        } }
        main.post(poll)
    }

    private fun step2() {
        val msg = TextView(act).apply { setPadding(dp(20), dp(12), dp(20), dp(8)) }
        val dlg = AlertDialog.Builder(act).setTitle("허공 포인터 보정").setView(msg).setCancelable(false).setNegativeButton("건너뛰기") { _, _ -> step3() }.show()
        val samples = ArrayList<Float>()
        val start = android.os.SystemClock.uptimeMillis()
        val poll = object : Runnable { override fun run() {
            if (!dlg.isShowing) return
            val left = 6000 - (android.os.SystemClock.uptimeMillis() - start)
            val r = cam()?.engine?.lastPinchRatio ?: -1f
            if (r >= 0f) samples += r
            if (left <= 0) {
                val lv = AirCalib.pinchLevelFor(samples)
                prefs.edit().putInt("air_pinch", lv).apply(); reapply(); dlg.dismiss(); step3(); return
            }
            msg.text = "2/3 집게 세기\n엄지와 검지를 '편하게' 맞댔다 떼는 동작을 천천히 몇 번 하세요. 힘줄 필요 없어요. (${(left / 1000) + 1}초)"
            main.postDelayed(this, 100)
        } }
        main.post(poll)
    }

    private fun step3() {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        box.addView(TextView(act).apply { text = "3/3 감도\n커서가 너무 느리면 오른쪽, 너무 빠르면 왼쪽으로. 나중에 설정에서 언제든 바꿀 수 있어요." })
        slider(box, "감도", 5, sens(), { "$it" }) { setSens(it); reapply() }
        AlertDialog.Builder(act).setTitle("허공 포인터 보정").setView(box).setCancelable(false)
            .setPositiveButton("완료") { _, _ -> prefs.edit().putBoolean("air_calib_done", true).apply() }
            .setOnDismissListener { setOwnDialog(false) }.show()
    }
}
