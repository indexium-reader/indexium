package com.indexium.linux.app

import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The look of the whole app: quiet greys, one accent, one font, soft corners. */
private val Light = lightColorScheme(
	primary = Color(0xFF0F766E), onPrimary = Color.White, background = Color(0xFFEEF1F3), surface = Color.White,
	onBackground = Color(0xFF14191D), onSurface = Color(0xFF14191D), onSurfaceVariant = Color(0xFF5A6570),
	surfaceVariant = Color(0xFFF1F4F6), surfaceContainerLow = Color.White, surfaceContainer = Color.White, surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFE6EAED),
	secondaryContainer = Color(0xFFDDF1EE), onSecondaryContainer = Color(0xFF0B4F4A), outline = Color(0xFFB4BEC6), outlineVariant = Color(0xFFE1E6EA),
	inverseSurface = Color(0xFF1F262B), inverseOnSurface = Color(0xFFF2F5F7)
)
private val Dark = darkColorScheme(
	primary = Color(0xFF4FD1BE), onPrimary = Color(0xFF05302B), background = Color(0xFF0F1315), surface = Color(0xFF191E21),
	onBackground = Color(0xFFE7ECEF), onSurface = Color(0xFFE7ECEF), onSurfaceVariant = Color(0xFF98A4AD),
	surfaceVariant = Color(0xFF22292D), surfaceContainerLow = Color(0xFF191E21), surfaceContainer = Color(0xFF20272B), surfaceContainerHigh = Color(0xFF20272B), surfaceContainerHighest = Color(0xFF2D363B),
	secondaryContainer = Color(0xFF17403B), onSecondaryContainer = Color(0xFFBDEFE6), outline = Color(0xFF4A555C), outlineVariant = Color(0xFF2A3236),
	inverseSurface = Color(0xFFE7ECEF), inverseOnSurface = Color(0xFF14191D)
)

/** Inter comes with the app, so it looks the same on every distribution. */
private val Inter by lazy {
	FontFamily(listOf("Regular" to FontWeight.Normal, "Medium" to FontWeight.Medium, "SemiBold" to FontWeight.SemiBold, "Bold" to FontWeight.Bold).map { (n, w) ->
		Font("Inter$n", AppState::class.java.getResourceAsStream("/font/Inter-$n.ttf")!!.use { it.readBytes() }, w)
	})
}

private val Type by lazy {
	val t = Typography()
	Typography(
		headlineSmall = t.headlineSmall.copy(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, letterSpacing = (-0.2).sp),
		titleLarge = t.titleLarge.copy(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, letterSpacing = (-0.2).sp),
		titleMedium = t.titleMedium.copy(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, letterSpacing = 0.sp),
		bodyLarge = t.bodyLarge.copy(fontFamily = Inter, fontSize = 16.sp, letterSpacing = 0.sp),
		bodyMedium = t.bodyMedium.copy(fontFamily = Inter, fontSize = 15.sp, letterSpacing = 0.sp),
		bodySmall = t.bodySmall.copy(fontFamily = Inter, fontSize = 13.5.sp, letterSpacing = 0.sp),
		labelLarge = t.labelLarge.copy(fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 15.sp, letterSpacing = 0.sp),
		labelMedium = t.labelMedium.copy(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, letterSpacing = 0.sp),
		labelSmall = t.labelSmall.copy(fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 12.sp, letterSpacing = 0.sp)
	)
}

private val Corners = Shapes(RoundedCornerShape(12.dp), RoundedCornerShape(12.dp), RoundedCornerShape(14.dp), RoundedCornerShape(16.dp), RoundedCornerShape(22.dp))

/** [size] is how large the user wants all words of the window. */
@Composable
fun Look(dark: Boolean, size: TextSize = TextSize.NORMAL, content: @Composable () -> Unit) = MaterialTheme(if (dark) Dark else Light, Corners, Type) {
	val d = LocalDensity.current
	CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * size.scale), content = content)
}

/** A panel that lies on the window: the tools, the contents, the page bar. */
@Composable
fun Card(modifier: Modifier = Modifier, lift: Dp = 0.dp, corner: Dp = 14.dp, content: @Composable () -> Unit) =
	Surface(modifier, RoundedCornerShape(corner), MaterialTheme.colorScheme.surface, shadowElevation = lift, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), content = content)
