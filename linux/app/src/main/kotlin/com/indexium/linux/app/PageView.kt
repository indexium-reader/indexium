package com.indexium.linux.app

import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.atan2
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.indexium.linux.core.Art
import com.indexium.linux.core.Hits
import com.indexium.linux.core.PageLayout
import java.awt.Cursor
import kotlin.math.pow
import kotlin.math.roundToInt

val PageColour.ground: Color get() = when (this) {
	PageColour.DAY -> Color.Unspecified; PageColour.SEPIA -> Color(0xFFE4DAC6); PageColour.NIGHT -> Color(0xFF1A1917); PageColour.BLACK -> Color.Black
}
private val PageColour.paper: Color get() = when (this) {
	PageColour.DAY -> Color.White; PageColour.SEPIA -> Color(0xFFF5E6C7); PageColour.NIGHT -> Color(0xFF2B2A27); PageColour.BLACK -> Color.Black
}
private val PageColour.filter: ColorFilter? get() = when (this) {
	PageColour.DAY -> null
	PageColour.SEPIA -> ColorFilter.tint(Color(0.96f, 0.90f, 0.78f), BlendMode.Modulate)
	PageColour.NIGHT -> invert(216f, 43f)
	PageColour.BLACK -> invert(205f, 0f)
}

/** Black becomes [ink] and white becomes [paper] (0 to 255). */
private fun invert(ink: Float, paper: Float): ColorFilter {
	val k = (paper - ink) / 255f
	return ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, ink, 0f, k, 0f, 0f, ink, 0f, 0f, k, 0f, ink, 0f, 0f, 0f, 1f, 0f)))
}

private val ACCENT = Color(0xFF0F9E92)
private val SELECT = Color(0x553584E4)
private val FOUND = Color(0x55FF9500)

/**
 * The pages of one PDF. The wheel scrolls, Ctrl+wheel zooms at the pointer, the middle button drags
 * the page, and the left button does what the tool in hand does. [over] is drawn on top.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PageView(doc: DocState, app: AppState, modifier: Modifier = Modifier, over: @Composable BoxScope.() -> Unit = {}) {
	val density = LocalDensity.current.density
	app.density = density
	val gestures = remember(doc) { Gestures(doc, app) }
	val cursor = when (app.tools.tool) { Tool.SELECT -> Cursor.DEFAULT_CURSOR; Tool.MARK, Tool.TYPE -> Cursor.TEXT_CURSOR; else -> Cursor.CROSSHAIR_CURSOR }
	Box(
		modifier.clipToBounds().onSizeChanged { doc.resized(Size(it.width.toFloat(), it.height.toFloat()), density) }
			.onGloballyPositioned { doc.inWindow = it.boundsInWindow() }
	) {
		Canvas(
			Modifier.fillMaxSize().pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursor)))
				.onPointerEvent(PointerEventType.Scroll) { e ->
					val change = e.changes.first()
					val d = change.scrollDelta
					val step = 60f * density
					when {
						e.keyboardModifiers.isCtrlPressed -> doc.zoomBy(1.15f.pow(-d.y), change.position)
						e.keyboardModifiers.isShiftPressed && d.x == 0f -> doc.scrollBy(d.y * step, 0f)
						else -> doc.scrollBy(d.x * step, d.y * step)
					}
					change.consume()
				}
				.onPointerEvent(PointerEventType.Press) { e ->
					app.finishTyping()
					app.focus(doc)
					if (e.button == PointerButton.Primary || e.button == PointerButton.Tertiary || e.button == null)
						gestures.press(e.changes.first().position + Pen.rest, e.button == PointerButton.Tertiary || app.spaceHeld, e.keyboardModifiers.isShiftPressed)
					else if (e.button == PointerButton.Secondary) gestures.menu(e.changes.first().position)
				}
				.onPointerEvent(PointerEventType.Move) { e ->
					val c = e.changes.first()
					if (c.pressed) {
						// A fast pen gives several points at once.
						c.historical.forEach { gestures.move(it.position) }
						gestures.move(c.position + Pen.rest)
					}
				}
				.onPointerEvent(PointerEventType.Release) { gestures.release(it.changes.first().position + Pen.rest) }
		) {
			val l = doc.layout ?: return@Canvas
			val scroll = doc.scroll
			val column = doc.columnWidth(l)
			val filter = doc.colour.filter
			for (i in doc.visible) {
				// Whole pixels, so text is not blurred by drawing between them.
				val at = IntOffset((l.left(i, column) - scroll.x).roundToInt(), (l.top(i) - scroll.y).roundToInt())
				val part = Size(l.width(i).roundToInt().toFloat(), l.height(i).roundToInt().toFloat())
				drawRect(doc.colour.paper, Offset(at.x.toFloat(), at.y.toFloat()), part)
				clipRect(at.x.toFloat(), at.y.toFloat(), at.x + part.width, at.y + part.height) { page(doc, app, l, i, at, filter) }
			}
			doc.textSel?.let { if (it.page in doc.visible) quads(doc, it.page, doc.selectedQuads, SELECT) }
			for (s in doc.strokes) if (s.page in doc.visible) stroke(doc, s.page, s.points.asList(), Color(s.rgb).copy(alpha = s.opacity), s.width)
			arrows(doc, gestures)
			live(doc, gestures, app.tools)
			selection(doc, gestures)
		}
		val adapter = remember(doc) {
			object : ScrollbarAdapter {
				override val scrollOffset get() = doc.scroll.y.toDouble()
				override val contentSize get() = doc.layout?.contentHeight?.toDouble() ?: 0.0
				override val viewportSize get() = doc.view.height.toDouble()
				override suspend fun scrollTo(scrollOffset: Double) {
					if (doc.mode == Layout.SINGLE) doc.layout?.let { doc.goToPage(it.pageAt(scrollOffset.toFloat() + doc.view.height / 2)) }
					else doc.scrollTo(Offset(doc.scroll.x, scrollOffset.toFloat()))
				}
			}
		}
		VerticalScrollbar(adapter, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
		over()
		doc.typing?.let { TypingField(app, doc, it) }
		PageMenu(app, doc)
	}
}

/** One page, with [corner] where its shown part begins. */
private fun DrawScope.page(doc: DocState, app: AppState, l: PageLayout, i: Int, corner: IntOffset, filter: ColorFilter?) {
	val full = IntSize(doc.fullWidth(l, i), doc.fullHeight(l, i))
	val s = doc.shown(i)
	val at = corner - IntOffset((s.left * l.zoom).roundToInt(), (s.top * l.zoom).roundToInt())
	doc.pages[i]?.let { p ->
		val quality = if (p.fullWidth == full.width) FilterQuality.None else FilterQuality.Medium
		drawImage(p.image, dstOffset = at, dstSize = full, filterQuality = quality, colorFilter = filter)
	}
	doc.patches[i]?.takeIf { it.fullWidth == full.width }?.let { p ->
		val r = p.region!!
		drawImage(p.image, dstOffset = at + IntOffset(r.left, r.top), dstSize = IntSize(r.width, r.height), filterQuality = FilterQuality.None, colorFilter = filter)
	}
	app.search.takeIf { it.doc === doc && app.panel == Panel.SEARCH }?.let { s ->
		for (h in s.hits) if (h.page == i) quads(doc, i, h.quads, if (h === s.current) FOUND.copy(alpha = 0.6f) else FOUND)
	}
	if (doc === app.book) for (m in app.marksOn(doc, i)) {
		val r = doc.toView(i, m.rect)
		val d = MARK_SIZE * density
		drawPath(Path().apply { moveTo(r.right - d / 2, r.top - d / 2); lineTo(r.right + d / 2, r.top - d / 2); lineTo(r.right + d / 2, r.top + d / 2); close() }, ACCENT)
	}
}

/** The corner mark of a place that was taken into a notebook. */
const val MARK_SIZE = 12f

private fun DrawScope.quads(doc: DocState, page: Int, quads: List<FloatArray>, c: Color) {
	for (q in quads) {
		val path = Path()
		for ((k, corner) in listOf(0, 2, 6, 4).withIndex()) doc.toView(page, q[corner], q[corner + 1]).let { if (k == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) }
		path.close()
		drawPath(path, c)
	}
}

private fun DrawScope.stroke(doc: DocState, page: Int, points: List<Float>, c: Color, width: Float) {
	if (points.size < 2) return
	val path = Path()
	for (k in 0 until points.size - 1 step 2) doc.toView(page, points[k], points[k + 1]).let { if (k == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) }
	if (points.size == 2) doc.toView(page, points[0], points[1]).let { path.lineTo(it.x + 0.1f, it.y) }
	drawPath(path, c, style = Stroke(width * doc.zoom, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** The arrows of notes, in the colour of the note. Text boxes have theirs in their own picture on the page. */
private fun DrawScope.arrows(doc: DocState, g: Gestures) {
	for (page in doc.visible) for (a in doc.notes[page].orEmpty()) {
		val own = a.arrow ?: continue
		if (a.hidden || a.obj != null) continue
		val chosen = doc.selected == page to a.id
		val pulled = g.ghostArrow?.takeIf { it.first.id == a.id }?.second
		val host = g.ghost?.takeIf { chosen && it.first == page }?.second ?: Hits.box(a)
		val by = Offset(host.left - Hits.box(a).left, host.top - Hits.box(a).top)
		// While the note is dragged its arrow goes along, but an end that is tied to words stays there.
		val ar = pulled ?: own.copy().apply { if (!ex.isNaN()) { ex += by.x; ey += by.y }; if (!anchored) { tx += by.x; ty += by.y } }
		arrow(doc, page, Art.arrowPoints(host, ar), Color(a.color or 0xFF000000.toInt()))
	}
}

/** A line with a filled head at its end. */
private fun DrawScope.arrow(doc: DocState, page: Int, points: List<FloatArray>, c: Color) {
	val at = points.map { doc.toView(page, it[0], it[1]) }
	if (at.size < 2) return
	val end = at.last()
	val from = at[at.size - 2]
	val turn = atan2(end.y - from.y, end.x - from.x)
	val long = 8f * doc.zoom
	val line = Path().apply { moveTo(at[0].x, at[0].y); for (p in at.drop(1).dropLast(1)) lineTo(p.x, p.y); lineTo(end.x - long * 0.6f * cos(turn), end.y - long * 0.6f * sin(turn)) }
	drawPath(line, c, style = Stroke(1.6f * doc.zoom, cap = StrokeCap.Round, join = StrokeJoin.Round))
	drawPath(Path().apply {
		moveTo(end.x, end.y); lineTo(end.x - long * cos(turn + 0.46f), end.y - long * sin(turn + 0.46f)); lineTo(end.x - long * cos(turn - 0.46f), end.y - long * sin(turn - 0.46f)); close()
	}, c)
}

/** What the tool in hand is drawing right now. */
private fun DrawScope.live(doc: DocState, g: Gestures, tools: ToolBox) {
	val c = Color(tools.colour())
	g.line?.let { (page, points) ->
		if (g.erasing) {
			val r = maxOf(3f, 8f / doc.zoom) * doc.zoom
			val at = doc.toView(page, points[points.size - 2], points.last())
			drawCircle(Color.White.copy(alpha = 0.7f), r, at)
			drawCircle(Color.Gray, r, at, style = Stroke(1.5f))
		} else stroke(doc, page, points, c.copy(alpha = if (tools.tool == Tool.MARKER) 0.35f else 1f), tools.width * g.widthScale)
	}
	g.ghostLine?.let { (page, l) -> stroke(doc, page, l.asList(), c, tools.width) }
	g.ghost?.let { (page, r) ->
		val box = doc.toView(page, r)
		if (tools.tool == Tool.SHAPE) {
			val style = Stroke(tools.width * doc.zoom)
			if (tools.shape == ShapeKind.OVAL) drawOval(c, box.topLeft, box.size, style = style) else drawRect(c, box.topLeft, box.size, style = style)
		} else dashed(box)
	}
}

private fun DrawScope.dashed(r: Rect) =
	drawRect(ACCENT, r.topLeft, r.size, style = Stroke(1.5f * density, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * density, 4f * density))))

private fun DrawScope.selection(doc: DocState, g: Gestures) {
	doc.area?.let { (page, r) -> if (page in doc.visible) dashed(doc.toView(page, r)) }
	val page = doc.selected?.first?.takeIf { it in doc.visible } ?: return
	val a = doc.selectedNote ?: return
	if (g.ghost == null) dashed(doc.toView(page, Hits.box(a)).inflate(2f * density))
	fun handle(x: Float, y: Float) = doc.toView(page, x, y).let {
		drawCircle(Color.White, 5.5f * density, it)
		drawCircle(ACCENT, 5.5f * density, it, style = Stroke(2f * density))
	}
	if (Gestures.canResize(a) && g.ghost == null) Hits.box(a).let { handle(it.right, it.bottom) }
	val moving = g.ghostArrow?.second
	(moving ?: Hits.arrowOf(a))?.let { ar ->
		if (moving != null && a.obj != null) arrow(doc, page, Art.arrowPoints(Hits.box(a), ar), Color(a.color or 0xFF000000.toInt()))
		handle(ar.tx, ar.ty)
		if (ar.mode != 0 && !ar.ex.isNaN()) handle(ar.ex, ar.ey)
	}
}
