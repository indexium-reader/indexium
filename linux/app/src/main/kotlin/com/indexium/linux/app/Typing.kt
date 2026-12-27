package com.indexium.linux.app

import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.indexium.linux.core.Annot
import com.indexium.linux.core.Art
import com.indexium.linux.core.Bullets
import com.indexium.linux.core.Obj
import com.indexium.linux.core.TextStyle
import kotlin.math.roundToInt

/** Words being written, with the look of each part. */
class RichText(text: String, val style: TextStyle) {
	var value by mutableStateOf(TextFieldValue(text, TextRange(text.length)))
		private set
	/** The style is changed in place, so this says when to draw again. */
	private var restyled by mutableIntStateOf(0)

	fun type(v: TextFieldValue) {
		val old = value.text
		if (v.text != old) style.follow(old, v.text, v.selection.end)
		value = v
		if (v.text != old && v.selection.collapsed) Bullets.typed(old, v.text, v.selection.end)?.let { change(listOf(it)) }
	}

	private fun change(all: List<Bullets.Change>) {
		for (c in all) {
			val old = value
			val text = old.text.replaceRange(c.at, c.at + c.remove, c.add)
			fun moved(p: Int) = when { p < c.at -> p; p < c.at + c.remove -> c.at + c.add.length; else -> p - c.remove + c.add.length }
			style.follow(old.text, text, c.at + c.add.length)
			value = TextFieldValue(text, TextRange(moved(old.selection.start), moved(old.selection.end)))
		}
	}

	val inBullet: Boolean get() = Bullets.on(value.text, value.selection.min)
	fun bullets() = change(Bullets.toggle(value.text, value.selection.min, value.selection.max))
	fun indent(inward: Boolean) = change(Bullets.indent(value.text, value.selection.min, value.selection.max, inward))

	/** The keys that work wherever words are written. */
	fun key(e: KeyEvent): Boolean {
		if (e.type != KeyEventType.KeyDown) return false
		when {
			e.isCtrlPressed && e.key == Key.B -> bold()
			e.isCtrlPressed && e.key == Key.I -> italic()
			e.isCtrlPressed && e.key == Key.L -> bullets()
			e.key == Key.Tab && !e.isCtrlPressed && inBullet -> indent(!e.isShiftPressed)
			else -> return false
		}
		return true
	}

	/** Colour, bold, italic and size where the caret is. */
	val now: IntArray get() = restyled.let { style.at(value.selection.min.coerceAtMost(maxOf(0, value.text.length - 1))) }

	/** Changes the selected words, or everything when nothing is selected. */
	private fun look(type: Char, v: Int, base: () -> Unit) {
		val sel = value.selection
		if (sel.collapsed) { base(); style.spans.removeAll { it.type == type } } else style.set(sel.min, sel.max, type, v)
		restyled++
	}

	fun bold() = (1 - now[1]).let { look('b', it) { style.bold = it == 1 } }
	fun italic() = (1 - now[2]).let { look('i', it) { style.italic = it == 1 } }
	fun size(by: Int) = (now[3] + by).coerceIn(5, 96).let { look('p', it) { style.pt = it } }
	fun colour(c: Int) = look('c', c) { style.color = c }
	fun font(i: Int) { style.font = i; restyled++ }
	val font: Int get() = restyled.let { style.font }
	val family: FontFamily get() = when (font) { 1 -> FontFamily.Cursive; 2 -> FontFamily.Serif; else -> FontFamily.SansSerif }

	/** Shows the words the way they will look on the page, with [scale] sp for each point. [onDark] draws ink light, where the paper is dark. */
	fun shown(scale: Float, onDark: Boolean = false): VisualTransformation = restyled.let { Styled(style.copy(), scale, onDark) }

	private class Styled(private val st: TextStyle, private val scale: Float, private val onDark: Boolean) : VisualTransformation {
		private fun seen(c: Color) = if (onDark && c.luminance() < 0.08f) Color(0xFFE7ECEF) else c

		override fun filter(text: AnnotatedString) = TransformedText(buildAnnotatedString {
			val cuts = (listOf(0, text.length) + st.spans.flatMap { listOf(it.start, it.end) }).map { it.coerceIn(0, text.length) }.distinct().sorted()
			append(text.text)
			for ((a, b) in cuts.zipWithNext()) st.at(a).let { v ->
				addStyle(SpanStyle(seen(Color(v[0])), (v[3] * scale).sp, if (v[1] == 1) FontWeight.Bold else FontWeight.Normal, if (v[2] == 1) FontStyle.Italic else FontStyle.Normal), a, b)
			}
		}, OffsetMapping.Identity)

		override fun equals(other: Any?) = false
		override fun hashCode() = 0
	}
}

/** Bold, italic, bullet points, size, font and colour. */
@Composable
fun StyleButtons(app: AppState, text: RichText) {
	val now = text.now
	Choice("B", now[1] == 1) { text.bold() }
	Choice("I", now[2] == 1) { text.italic() }
	BulletButtons(text)
	SizeAndFont(text)
	Colours(app.settings, now[0]) { text.colour(it) }
}

@Composable
fun BulletButtons(text: RichText) {
	IconBtn(Icons.BULLETS, "Bullet points (Ctrl+L, or type - and a space)", on = text.inBullet, size = 30.dp) { text.bullets() }
	if (!text.inBullet) return
	IconBtn(Icons.OUTWARD, "One step out (Shift+Tab)", size = 30.dp) { text.indent(false) }
	IconBtn(Icons.INWARD, "One step in (Tab)", size = 30.dp) { text.indent(true) }
}

@Composable
fun SizeAndFont(text: RichText) {
	IconBtn(Icons.MINUS, "Smaller", size = 28.dp) { text.size(-1) }
	Text("${text.now[3]}", style = MaterialTheme.typography.bodyMedium)
	IconBtn(Icons.PLUS, "Larger", size = 28.dp) { text.size(1) }
	for ((i, n) in listOf("Sans", "Hand", "Serif").withIndex()) Choice(n, text.font == i) { text.font(i) }
}

/** A text box or typewriter text being written on the page itself: a new one, or [note]. */
class Typing(val page: Int, val obj: Obj, val note: Annot?) {
	val text = RichText(obj.text, obj.style)
	val isNew get() = note == null
	/** Words straight on the page, without a box around them. */
	val plain get() = obj.kind == Obj.TYPEWRITER
}

/** The words being typed, on the page where they will be, with their look above. */
@Composable
fun BoxScope.TypingField(app: AppState, doc: DocState, t: Typing) {
	if (doc.layout == null || t.page !in doc.visible) return
	val density = LocalDensity.current.density
	val focus = remember(t) { FocusRequester() }
	LaunchedEffect(t) { focus.requestFocus() }
	val at = doc.toView(t.page, t.obj.box.left, t.obj.box.top)
	val scale = doc.zoom / density
	val pad = (Art.pad(t.obj) * scale).dp
	var size by remember(t) { mutableStateOf(IntSize.Zero) }
	// On the bare page the caret is all there is to see at first, so it is large.
	var laid by remember(t) { mutableStateOf<TextLayoutResult?>(null) }
	var lit by remember(t) { mutableStateOf(true) }
	LaunchedEffect(t, t.text.value) { lit = true; while (true) { delay(530); lit = !lit } }
	val caret = MaterialTheme.colorScheme.primary
	Box(
		Modifier.align(Alignment.TopStart).offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }.width((t.obj.box.width() * scale).dp)
			.onSizeChanged { size = it }.then(if (t.plain) Modifier else Modifier.background(Color.White.copy(alpha = 0.94f)).border(1.dp, MaterialTheme.colorScheme.primary))
	) {
		BasicTextField(
			t.text.value, { t.text.type(it) },
			Modifier.padding(pad).width((t.obj.box.width() * scale).dp).heightIn(min = (t.obj.style.pt * 1.3f * scale).dp).drawWithContent {
				drawContent()
				val l = laid
				if (t.plain && lit && l != null) l.getCursorRect(t.text.value.selection.end.coerceAtMost(l.layoutInput.text.length)).let { r ->
					val h = maxOf(r.height, 28.dp.toPx())
					drawRect(caret, Offset(r.left, r.center.y - h / 2), Size(2.5.dp.toPx(), h))
				}
			}.focusRequester(focus).onPreviewKeyEvent { e ->
				if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
				when {
					e.key == Key.Escape || (e.key == Key.Enter && e.isCtrlPressed) -> app.finishTyping()
					e.key == Key.V && e.isCtrlPressed && Files.hasOnlyPicture() -> {
						app.finishTyping()
						app.paste(doc, Triple(t.page, t.obj.box.left, t.obj.box.top + if (t.text.value.text.isBlank()) 0f else size.height / doc.zoom + 4f))
					}
					else -> return@onPreviewKeyEvent t.text.key(e)
				}
				true
			},
			// The line height of the finished text, see Art.
			textStyle = androidx.compose.ui.text.TextStyle(
				fontFamily = t.text.family, fontSize = (t.text.style.pt * scale / LocalDensity.current.fontScale).sp, lineHeight = 1.34.em,
				lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Top, LineHeightStyle.Trim.None)
			),
			visualTransformation = t.text.shown(scale / LocalDensity.current.fontScale),
			onTextLayout = { laid = it }, cursorBrush = SolidColor(if (t.plain) Color.Transparent else Color.Black)
		)
	}
	if (t.plain && t.isNew && t.text.value.text.isEmpty()) return
	var bar by remember { mutableStateOf(IntSize.Zero) }
	Surface(
		Modifier.align(Alignment.TopStart).offset {
			val gap = 8.dp.roundToPx()
			val above = at.y.roundToInt() - bar.height - gap
			IntOffset(at.x.roundToInt().coerceIn(4, maxOf(4, doc.view.width.toInt() - bar.width - 14)), if (above >= 0) above else (at.y.roundToInt() + size.height + gap))
		}.onSizeChanged { bar = it },
		shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 6.dp
	) {
		// In a narrow notebook the bar scrolls sideways.
		Row(Modifier.widthIn(max = with(LocalDensity.current) { (doc.view.width - 18).coerceAtLeast(120f).toDp() }).horizontalScroll(rememberScrollState()).padding(4.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) {
			StyleButtons(app, t.text)
			IconBtn(Icons.CLIP, "Pictures, files and a link…") { app.typingToDialog(doc) }
			IconBtn(Icons.TRASH, if (t.isNew) "Don't keep it" else "Delete") { app.dropTyping(doc) }
			IconBtn(Icons.CHECK, "Done (Esc)") { app.finishTyping() }
		}
	}
}
