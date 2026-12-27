package app.linkbridge.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 모든 화면에서 같은 모양의 나가기 단추. 자리는 왼쪽 위다(화면 보기는 노트북 화면을 가리지 않게 다이얼 안에 둔다).
 * 화면을 떠나면 [EXIT], 한 단계 뒤로면 [BACK], 겹쳐 뜬 패널·창이면 [CLOSE]. Compose 화면은 [ExitButton], View 화면은 [ExitViews.button].
 */
object ExitLabels {
    const val EXIT = "← 나가기"
    const val BACK = "← 뒤로"
    const val CLOSE = "✕ 닫기"
    const val FILL = 0xF2263238.toInt()
    const val STROKE = 0xFFFFFFFF.toInt()
    const val HEIGHT_DP = 48
    const val MIN_WIDTH_DP = 96
}

@Composable
fun ExitButton(onClick: () -> Unit, modifier: Modifier = Modifier, label: String = ExitLabels.EXIT) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = ExitLabels.HEIGHT_DP.dp).widthIn(min = ExitLabels.MIN_WIDTH_DP.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(ExitLabels.FILL), contentColor = Color.White),
        border = BorderStroke(1.5.dp, Color.White),
    ) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
}

object ExitViews {
    fun button(ctx: Context, label: String = ExitLabels.EXIT, onClick: () -> Unit): TextView = TextView(ctx).apply {
        val d = resources.displayMetrics.density
        text = label; textSize = 16f; setTextColor(android.graphics.Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER; maxLines = 1
        minHeight = (ExitLabels.HEIGHT_DP * d).toInt(); minimumHeight = minHeight
        minWidth = (ExitLabels.MIN_WIDTH_DP * d).toInt(); minimumWidth = minWidth
        setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
        background = GradientDrawable().apply { cornerRadius = 24 * d; setColor(ExitLabels.FILL); setStroke((1.5f * d).toInt(), ExitLabels.STROKE) }
        isClickable = true; isFocusable = true
        elevation = 3 * d
        setOnClickListener { onClick() }
    }
}
