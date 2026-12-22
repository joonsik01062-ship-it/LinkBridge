package app.linkbridge.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * LinkBridge 디자인 토큰(한 곳). 방향: '어두운 프로 도구' — 진한 네이비·차콜 바탕, 청록 강조색 하나, 얇은 글자, 넓은 여백.
 * 모든 화면은 MaterialTheme(아래 colorScheme·typography·shapes)과 [LB] 토큰만 쓴다. 새 색이 필요하면 여기에 이름을 붙여 추가한다.
 * 다크 고정: 시스템 라이트 모드·기기 색상(dynamic color)을 따르지 않는다(사용자가 어두운 방향을 선택).
 * 글자-바탕 대비(계산값): 본문 15.8:1 · 보조 8.5:1 · 강조 8.7:1 · 오류 9.2:1 (모두 WCAG 4.5:1 이상). 데스크톱 UI의 CSS 변수와 같은 값이다.
 */
object LB {
    // 바탕 3단계: 화면 < 카드 < 떠 있는 것(시트·대화상자)
    val Bg = Color(0xFF0B1220)
    val Surface = Color(0xFF121B2D)
    val SurfaceHigh = Color(0xFF1A2740)
    val Line = Color(0xFF26344F)        // 장식 경계선(카드 테두리)
    val LineStrong = Color(0xFF6B7FA3)  // 입력칸·스위치 등 조작 요소 경계(3:1 이상)

    // 글자
    val Text = Color(0xFFE6ECF5)
    val TextMuted = Color(0xFF9FB0C8)

    // 강조색은 청록 하나뿐. 상태(켜짐·연결됨·선택됨)와 주 버튼에만 쓴다.
    val Accent = Color(0xFF4FC3B0)
    val OnAccent = Color(0xFF04201B)
    val AccentSoft = Color(0xFF0F3D3A)  // 강조 바탕(선택된 칩 등)
    val OnAccentSoft = Color(0xFF7FE0D0)

    // 경고·오류(강조색과 구분되는 붉은 계열 하나)
    val Danger = Color(0xFFFF9A92)
    val DangerSoft = Color(0xFF3B1D22)
    val OnDangerSoft = Color(0xFFFFD9D5)

    // 도구 탭 구역 색(점·얇은 선에만 쓴다. 글자색·상태색으로 쓰지 않는다)
    val ZoneSend = Color(0xFF4FC3B0)
    val ZoneFind = Color(0xFF6FA8E8)
    val ZoneGuard = Color(0xFFE0A066)
    val ZoneAuto = Color(0xFFA996E0)
    val ZoneStudy = Color(0xFFA8C272)
    val ZoneControl = Color(0xFFD98CB0)

    // 간격(4dp 단위)
    val GapXs: Dp = 4.dp
    val GapSm: Dp = 8.dp
    val GapMd: Dp = 16.dp
    val GapLg: Dp = 24.dp
    /** 모든 누를 곳의 최소 크기. */
    val Touch: Dp = 48.dp
    /** 화면 좌우 여백. */
    val PagePad: Dp = 20.dp
}

private val LinkBridgeColors = darkColorScheme(
    primary = LB.Accent, onPrimary = LB.OnAccent,
    primaryContainer = LB.AccentSoft, onPrimaryContainer = LB.OnAccentSoft,
    secondary = LB.Accent, onSecondary = LB.OnAccent,
    secondaryContainer = LB.SurfaceHigh, onSecondaryContainer = LB.Text,
    tertiary = LB.Accent, onTertiary = LB.OnAccent,
    tertiaryContainer = LB.AccentSoft, onTertiaryContainer = LB.OnAccentSoft,
    background = LB.Bg, onBackground = LB.Text,
    surface = LB.Bg, onSurface = LB.Text,
    surfaceVariant = LB.SurfaceHigh, onSurfaceVariant = LB.TextMuted,
    surfaceTint = LB.Accent,
    surfaceContainerLowest = LB.Bg, surfaceContainerLow = LB.Surface, surfaceContainer = LB.Surface,
    surfaceContainerHigh = LB.SurfaceHigh, surfaceContainerHighest = LB.SurfaceHigh,
    inverseSurface = LB.Text, inverseOnSurface = LB.Bg, inversePrimary = LB.AccentSoft,
    error = LB.Danger, onError = LB.Bg, errorContainer = LB.DangerSoft, onErrorContainer = LB.OnDangerSoft,
    outline = LB.LineStrong, outlineVariant = LB.Line,
    scrim = Color(0xFF000000),
)

/**
 * 얇은 글자: 제목은 Light, 소제목은 Medium, 본문은 Normal(어두운 바탕에서 본문까지 얇게 하면 읽기 어려워 본문만 보통 굵기).
 * 설명·상태 글자는 14sp 이상(글자 1.3배에서도 줄바꿈으로 읽히게 lineHeight를 넉넉히).
 */
private val Base = Typography()
private val LinkBridgeType = Base.copy(
    headlineLarge = Base.headlineLarge.copy(fontWeight = FontWeight.Light),
    headlineMedium = Base.headlineMedium.copy(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Light),
    headlineSmall = Base.headlineSmall.copy(fontWeight = FontWeight.Light),
    titleLarge = Base.titleLarge.copy(fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Light),
    titleMedium = Base.titleMedium.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
    titleSmall = Base.titleSmall.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    bodyLarge = Base.bodyLarge.copy(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = Base.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = Base.bodySmall.copy(fontSize = 14.sp, lineHeight = 21.sp),
    labelLarge = Base.labelLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = Base.labelMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
    labelSmall = Base.labelSmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
)

private val LinkBridgeShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** 앱 전체 테마(다크 고정). 모든 Activity가 이 함수로 감싼다. */
@Composable
fun LinkBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = LinkBridgeColors, typography = LinkBridgeType, shapes = LinkBridgeShapes, content = content)
}
