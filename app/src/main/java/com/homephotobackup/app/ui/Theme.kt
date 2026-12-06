package com.homephotobackup.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.homephotobackup.app.R

/** 앱 색상: 밝은 회청색 바탕, 흰 카드, 청록(틸) 강조, 기능별 색 타일(파랑·하늘·주황·분홍). */
object Palette {
    val Teal = Color(0xFF2EB5A9)
    val TealLight = Color(0xFF5ED0C4)
    val TealSoft = Color(0xFFE2F6F3)
    val Blue = Color(0xFF5B6FE6)
    val Sky = Color(0xFF4FA9F5)
    val Orange = Color(0xFFFF9A4D)
    val Pink = Color(0xFFF2607F)
    val Ink = Color(0xFF2D3250)
    val InkMuted = Color(0xFF9097B0)
    val Page = Color(0xFFF6F7FB)
    val Shadow = Color(0xFF9AA3C4)
    val Line = Color(0xFFE4E8F2)
    val Ok = Color(0xFF22A398)
    val Bad = Color(0xFFE5546F)
}

/** 밝은 바탕에 흰 카드. 카드 안의 작은 카드(Card)는 아주 옅은 회청색으로 구분한다. */
private val AppColors = lightColorScheme(
    primary = Palette.Teal,
    onPrimary = Color.White,
    primaryContainer = Palette.TealSoft,
    onPrimaryContainer = Palette.Ink,
    secondary = Palette.Blue,
    onSecondary = Color.White,
    secondaryContainer = Palette.TealSoft,
    onSecondaryContainer = Palette.Ink,
    tertiary = Palette.Orange,
    background = Palette.Page,
    onBackground = Palette.Ink,
    surface = Color.White,
    onSurface = Palette.Ink,
    surfaceVariant = Color(0xFFF4F6FB),
    onSurfaceVariant = Palette.InkMuted,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F8FC),
    surfaceContainer = Color(0xFFF4F6FB),
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color.White,
    inverseSurface = Palette.Ink,
    inverseOnSurface = Color.White,
    outline = Color(0xFFC9CEDD),
    outlineVariant = Palette.Line,
    error = Palette.Bad,
    onError = Color.White,
)

/**
 * 글꼴: 나눔스퀘어라운드(NanumSquareRound, SIL OFL). 획 끝이 둥근 반듯한 글꼴로 한글·영문·숫자를 모두 같은 모양으로 쓴다.
 * 파일은 가늘게·보통·굵게·아주 굵게 4가지이므로 가까운 굵기로 묶는다.
 */
private val AppFont = FontFamily(
    Font(R.font.nsr_light, FontWeight.Light),
    Font(R.font.nsr_regular, FontWeight.Normal),
    Font(R.font.nsr_regular, FontWeight.Medium),
    Font(R.font.nsr_bold, FontWeight.SemiBold),
    Font(R.font.nsr_bold, FontWeight.Bold),
    Font(R.font.nsr_extrabold, FontWeight.ExtraBold),
)

/** 모든 글씨에 나눔스퀘어라운드를 쓰고, 제목은 굵게 한다. */
private val AppTypography = Typography().let { t ->
    fun TextStyle.g(weight: FontWeight? = null) = copy(fontFamily = AppFont, fontWeight = weight ?: fontWeight)
    t.copy(
        displayLarge = t.displayLarge.g(FontWeight.ExtraBold),
        displayMedium = t.displayMedium.g(FontWeight.ExtraBold),
        displaySmall = t.displaySmall.g(FontWeight.ExtraBold),
        headlineLarge = t.headlineLarge.g(FontWeight.ExtraBold),
        headlineMedium = t.headlineMedium.g(FontWeight.ExtraBold),
        headlineSmall = t.headlineSmall.g(FontWeight.ExtraBold),
        titleLarge = t.titleLarge.g(FontWeight.Bold),
        titleMedium = t.titleMedium.g(FontWeight.Medium),
        titleSmall = t.titleSmall.g(FontWeight.Medium),
        bodyLarge = t.bodyLarge.g(),
        bodyMedium = t.bodyMedium.g(),
        bodySmall = t.bodySmall.g(),
        labelLarge = t.labelLarge.g(FontWeight.Medium),
        labelMedium = t.labelMedium.g(FontWeight.Medium),
        labelSmall = t.labelSmall.g(FontWeight.Medium),
    )
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = AppColors, typography = AppTypography, content = content)
}
