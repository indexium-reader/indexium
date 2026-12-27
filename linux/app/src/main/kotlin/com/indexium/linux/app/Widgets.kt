package com.indexium.linux.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.awt.Color as AwtColor

/** A square button with an icon, and its name when the pointer rests on it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun IconBtn(icon: String, label: String, on: Boolean = false, enabled: Boolean = true, size: Dp = 34.dp, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, onClick: () -> Unit) = Hint(label) {
	Box(
		Modifier.size(size).clip(RoundedCornerShape(10.dp))
			.background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
			.clickable(enabled, onClick = onClick).alpha(if (enabled) 1f else 0.35f),
		Alignment.Center
	) { Glyph(icon, label, if (size < 28.dp) 16.dp else 20.dp, if (on) MaterialTheme.colorScheme.primary else tint) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Hint(label: String, content: @Composable () -> Unit) = TooltipArea({
	Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface) {
		Text(label, Modifier.padding(8.dp, 4.dp), style = MaterialTheme.typography.bodySmall)
	}
}, content = content)

/** A button with a menu under it. */
@Composable
fun MenuBtn(icon: String, label: String, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
	var open by remember { mutableStateOf(false) }
	Box {
		IconBtn(icon, label) { open = true }
		Menu(open, { open = false }) { content { open = false } }
	}
}

/** The open menu, so that Esc can close it: it does not get the keys itself. */
object OpenMenu { var close: (() -> Unit)? = null }

@Composable
fun Menu(open: Boolean, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
	if (open) DisposableEffect(Unit) {
		val mine = { close() }
		OpenMenu.close = mine
		onDispose { if (OpenMenu.close === mine) OpenMenu.close = null }
	}
	DropdownMenu(open, close, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 12.dp, content = content)
}

@Composable
fun MenuItem(label: String, icon: String? = null, checked: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) = DropdownMenuItem(
	{ Text(label, style = MaterialTheme.typography.bodyMedium) }, onClick, Modifier.height(42.dp), enabled = enabled,
	leadingIcon = icon?.let { { Glyph(it, size = 18.dp) } },
	trailingIcon = if (checked) ({ Glyph(Icons.CHECK, "chosen", 16.dp) }) else null
)

@Composable
fun ColourDot(c: Int, on: Boolean = false, size: Dp = 22.dp, label: String = "Colour", onClick: () -> Unit) = Box(
	Modifier.padding(3.dp).size(size).border(if (on) 2.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f), CircleShape)
		.padding(if (on) 4.dp else 2.dp).clip(CircleShape).background(Color(c)).clickable(onClick = onClick).semantics { contentDescription = label }
)

/** The four colours, ink, and the menu where the colours are changed. */
@Composable
fun Colours(settings: Settings, chosen: Int?, ink: Boolean = true, onPick: (Int) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
	val shown = settings.colours + if (ink) listOf(ToolBox.INK) else emptyList()
	for (c in shown) ColourDot(c, c == chosen) { onPick(c) }
	var open by remember { mutableStateOf(false) }
	Box {
		if (chosen != null && chosen !in shown) ColourDot(chosen, true) { open = true } else IconBtn(Icons.PLUS, "Change the colours", size = 26.dp) { open = true }
		Menu(open, { open = false }) { ColourMenu(settings, chosen ?: settings.colours[0]) { open = false; onPick(it) } }
	}
}

/** The colour something has now, as a dot. A click offers the others. */
@Composable
fun ColourButton(settings: Settings, now: Int, onPick: (Int) -> Unit) = Box {
	var open by remember { mutableStateOf(false) }
	Hint("Colour") { ColourDot(now or (0xFF shl 24)) { open = true } }
	Menu(open, { open = false }) { AllColours(settings, now) { open = false; onPick(it) } }
}

/** The four colours and ink, and below them what [ColourMenu] offers. */
@Composable
fun AllColours(settings: Settings, now: Int, onPick: (Int) -> Unit) {
	Row(Modifier.padding(9.dp, 0.dp, 9.dp, 6.dp)) { for (c in settings.colours + ToolBox.INK) ColourDot(c, c == now, 28.dp) { onPick(c) } }
	ColourMenu(settings, now, onPick)
}

/** Ready sets of colours, and any other colour: to use once, or to keep as one of the four. */
@Composable
private fun ColourMenu(settings: Settings, start: Int, onPick: (Int) -> Unit) = Column(Modifier.padding(12.dp, 2.dp)) {
	val title = MaterialTheme.typography.labelMedium
	Text("Sets", color = MaterialTheme.colorScheme.primary, style = title)
	for ((name, set) in Settings.COLOUR_SETS) Row(
		Modifier.size(270.dp, 32.dp).clip(RoundedCornerShape(8.dp)).background(if (set == settings.colours) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
			.clickable { settings.colours = set }.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically
	) {
		for (c in set) Box(Modifier.padding(3.dp).size(18.dp).clip(CircleShape).background(Color(c)))
		Text(name, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
	}
	HorizontalDivider(Modifier.padding(vertical = 6.dp))
	Text("Your own colour", color = MaterialTheme.colorScheme.primary, style = title)
	var own by remember { mutableStateOf(start) }
	Mixer(start) { own = it }
	Row(verticalAlignment = Alignment.CenterVertically) {
		Text("Keep it in place of", style = MaterialTheme.typography.bodySmall)
		settings.colours.forEachIndexed { i, c -> ColourDot(c, label = "Replace this colour") { settings.colours = settings.colours.toMutableList().also { it[i] = own }; onPick(own) } }
	}
	TextButton({ onPick(own) }) { Text("Use it once") }
}

/** Any colour, by hue, strength, brightness and how solid it is. */
@Composable
private fun Mixer(start: Int, onPick: (Int) -> Unit) = Column(Modifier.padding(0.dp, 4.dp)) {
	val hsb = remember { AwtColor.RGBtoHSB(start shr 16 and 255, start shr 8 and 255, start and 255, null) }
	var hue by remember { mutableStateOf(hsb[0]) }
	var strength by remember { mutableStateOf(hsb[1]) }
	var bright by remember { mutableStateOf(hsb[2]) }
	var solid by remember { mutableStateOf((start ushr 24) / 255f) }
	fun colour() = (AwtColor.HSBtoRGB(hue, strength, bright) and 0xFFFFFF) or ((solid * 255).toInt() shl 24)
	@Composable fun line(name: String, v: Float, range: ClosedFloatingPointRange<Float> = 0f..1f, set: (Float) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
		Text(name, Modifier.size(84.dp, 20.dp), style = MaterialTheme.typography.bodySmall)
		Slider(v, { set(it); onPick(colour()) }, Modifier.size(180.dp, 34.dp), valueRange = range)
	}
	Box(Modifier.size(264.dp, 26.dp).clip(RoundedCornerShape(6.dp)).background(Color(colour())))
	line("Colour", hue) { hue = it }
	line("Strength", strength) { strength = it }
	line("Brightness", bright) { bright = it }
	line("Solid", solid, 0.15f..1f) { solid = it }
}
