package app.linkbridge.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Light = lightColorScheme(primary = Color(0xFF2F5BEA), secondary = Color(0xFF4B5C92))
private val Dark = darkColorScheme(primary = Color(0xFFB4C5FF), secondary = Color(0xFFB4C5FF))

/**
 * 안내·오류·설명 글자가 12sp 이하로 작아지지 않게 올린다(14sp 이상). 앱 전체의 bodySmall(설명 문구)·labelSmall·labelMedium(상태 표시)에 적용된다.
 */
private val Base = Typography()
private val Readable = Base.copy(
    bodySmall = Base.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
    labelSmall = Base.labelSmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = Base.labelMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
    // 글자 크기 단계를 또렷하게: 제목 > 소제목 > 본문 > 설명
    headlineMedium = Base.headlineMedium.copy(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold),
    titleMedium = Base.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
    bodyMedium = Base.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
)

private val Rounded = androidx.compose.material3.Shapes(
    small = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
)

/** 다크/라이트는 시스템 설정을 따른다. Android 12+는 기기 색상(dynamic color) 사용. */
@Composable
fun LinkBridgeTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, typography = Readable, shapes = Rounded, content = content)
}
