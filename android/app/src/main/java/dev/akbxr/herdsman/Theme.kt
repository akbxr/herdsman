package dev.akbxr.herdsman

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Tokens from DESIGN.md: a near-black ground with grey surfaces, so the state
// colours (Tokyo Night's, as on the Mac) are the only colour on a screen.
object Ink {
    val night = Color(0xFF0E0F13)   // background
    val well = Color(0xFF15161B)    // sunk: code, a picture's ground
    val pen = Color(0xFF1B1D23)     // raised surfaces
    val rule = Color(0xFF2C2F38)    // hairlines, what is selected
    val text = Color(0xFFE6E8EE)
    val dust = Color(0xFF8F94A3)    // secondary text, idle
    val yellow = Color(0xFFE0AF68)  // needs you: the one loud color
    val blue = Color(0xFF7AA2F7)    // working
    val mint = Color(0xFF9ECE6A)    // done
    val red = Color(0xFFF7768E)     // errors
}

val Martian = FontFamily(
    Font(R.font.martian_mono_medium, FontWeight.Medium),
    Font(R.font.martian_mono_bold, FontWeight.Bold),
)
/** The phone's own typeface: what it draws best, at every weight. */
val Sans: FontFamily = FontFamily.Default
val JetBrains = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

object Type {
    val headline = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.3).sp)
    val tag = TextStyle(fontFamily = Martian, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = (-0.3).sp)
    val tagSmall = TextStyle(fontFamily = Martian, fontWeight = FontWeight.Bold, fontSize = 11.sp)
    val title = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 17.sp, lineHeight = 22.sp)
    val body = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 15.5.sp, lineHeight = 23.sp)
    val label = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 13.5.sp, letterSpacing = 0.1.sp)
    val small = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp)
    val terminal = TextStyle(fontFamily = JetBrains, fontWeight = FontWeight.Normal, fontSize = 10.5.sp, lineHeight = 14.sp)
}

@Composable
fun HerdrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Ink.text,
            onPrimary = Ink.night,
            background = Ink.night,
            onBackground = Ink.text,
            surface = Ink.night,
            onSurface = Ink.text,
            surfaceVariant = Ink.pen,
            onSurfaceVariant = Ink.dust,
            outline = Ink.rule,
            error = Ink.red,
        ),
    ) { CompositionLocalProvider(LocalShimmer provides rememberMayMove(), content = content) }
}
