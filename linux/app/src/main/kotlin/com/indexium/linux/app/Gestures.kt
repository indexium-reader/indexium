package com.indexium.linux.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import com.artifex.mupdf.fitz.PDFAnnotation
import com.indexium.linux.core.Annot
import com.indexium.linux.core.ArrowVal
import com.indexium.linux.core.Hits
import com.indexium.linux.core.RectF
import kotlin.math.abs
import kotlin.math.hypot

/** Turns presses, moves and releases on a [PageView] into what the tool in hand does. Positions are in the view. */
class Gestures(private val doc: DocState, private val app: AppState) {
	private val tools get() = app.tools

	private sealed interface Doing
	private data object Nothing : Doing
	/** Pressed on something that acts on release. */
	private class Click(val page: Int, val x: Float, val y: Float, val note: Annot?) : Doing
	private data object Pan : Doing
	private class SelectText(val page: Int, val mark: Boolean) : Doing
	private class Draw(val page: Int) : Doing
	private class Erase(val page: Int) : Doing
	private class Shape(val page: Int, val x: Float, val y: Float) : Doing
	private class Area(val page: Int, val x: Float, val y: Float) : Doing
	private class Move(val page: Int, val note: Annot, val x: Float, val y: Float) : Doing
	private class Resize(val page: Int, val note: Annot) : Doing
	private class Tip(val page: Int, val note: Annot, val arrow: ArrowVal, val elbow: Boolean) : Doing

	private var doing: Doing = Nothing
	private var pressedAt = Offset.Zero
	private var lastAt = Offset.Zero
	private var moved = false
	private var clicks = 0
	private var lastPress = 0L

	/** The line being drawn or rubbed: x, y, x, y… in page points. */
	var line by mutableStateOf<Pair<Int, List<Float>>?>(null)
		private set
	/** How hard the pen is pressed and how far it leans, added up over the line. */
	private var pressureSum = 0f
	private var tiltSum = 0f
	private var pressureCount = 0
	/** One width per stroke, from the pen on the whole, as in the Android app. */
	val widthScale: Float get() {
		if (pressureCount == 0 || tools.tool == Tool.MARKER) return 1f
		val pressed = (0.6f + 0.9f * pressureSum / pressureCount).coerceIn(0.65f, 1.5f)
		val leaning = 1f + 0.3f * (tiltSum / pressureCount / 45f).coerceIn(0f, 1f)
		return (pressed * leaning).coerceIn(0.6f, 1.6f)
	}
	private var pressedWhen = 0L
	/** Where a note would go, or a shape or area being drawn, in page points. */
	var ghost by mutableStateOf<Pair<Int, RectF>?>(null)
		private set
	var ghostArrow by mutableStateOf<Pair<Annot, ArrowVal>?>(null)
		private set
	/** The start and end of a line or arrow being drawn. */
	var ghostLine by mutableStateOf<Pair<Int, FloatArray>?>(null)
		private set
	val erasing get() = doing is Erase

	/** Nothing was selected before the press, so a click on an empty place can start something. */
	private var wasIdle = true

	private val slop get() = 5f / doc.zoom * app.density

	fun press(at: Offset, pan: Boolean, shift: Boolean) {
		val now = System.currentTimeMillis()
		clicks = if (now - lastPress < 400 && (at - lastAt).getDistance() < 6 * app.density) clicks + 1 else 1
		lastPress = now
		pressedWhen = now
		pressedAt = at
		lastAt = at
		moved = false
		wasIdle = doc.textSel == null && doc.selected == null && doc.area == null
		doing = if (pan) Pan else begin(at, shift)
	}

	private fun begin(at: Offset, shift: Boolean): Doing {
		if (tools.tool == Tool.SELECT) grabHandle(at)?.let { return it }
		val (page, x, y) = doc.toPage(at) ?: run { if (tools.tool == Tool.SELECT) doc.clearSelection(); return Pan }
		if (Pen.acting && (Pen.erasing || Pen.side && tools.sideErases)) return startErasing(page, x, y)
		return when (tools.tool) {
			Tool.SELECT -> beginSelect(page, x, y, shift)
			Tool.MARK -> startText(page, x, y, mark = true) ?: Pan
			Tool.PEN, Tool.MARKER -> {
				doc.clearSelection()
				pressureSum = 0f; tiltSum = 0f; pressureCount = 0
				addPoint(page, x, y, first = true)
				Draw(page)
			}
			Tool.ERASER -> startErasing(page, x, y)
			Tool.SHAPE -> { doc.clearSelection(); Shape(page, x, y) }
			Tool.AREA -> { doc.clearSelection(); Area(page, x, y) }
			else -> Click(page, x, y, null)
		}
	}

	private fun startErasing(page: Int, x: Float, y: Float): Doing {
		line = page to listOf(x, y)
		return Erase(page)
	}

	private fun beginSelect(page: Int, x: Float, y: Float, shift: Boolean): Doing {
		val sel = doc.textSel
		if (shift && sel != null && sel.page == page) { extend(page, x, y); return SelectText(page, false) }
		if (clicks == 1) {
			val note = doc.notes[page]?.let { Hits.annotAt(it, x, y, slop) }
			// Dragging over marked words selects the words; a click selects the mark.
			if (note != null && !note.isMarkup) {
				select(page, note)
				return if (note.movable) Move(page, note, x, y) else Click(page, x, y, note)
			}
			if (note != null) { startText(page, x, y, false); doc.textSel = null; return Click(page, x, y, note) }
			if (link(page, x, y) != null || widget(page, x, y) != null || app.markAt(doc, page, x, y) != null) return Click(page, x, y, null)
		} else if (doc.selectedNote != null && clicks == 2) {
			app.editNote(doc, page, doc.selectedNote!!)
			return Nothing
		}
		doc.selected = null
		doc.area = null
		val text = startText(page, x, y, false)
		if (text == null) doc.textSel = null
		return text ?: Pan
	}

	/** The right button: selects the note under it, or shows what can be put here. */
	fun menu(at: Offset) {
		if (tools.tool != Tool.SELECT) { tools.tool = Tool.SELECT; return }
		val (page, x, y) = doc.toPage(at) ?: return
		val note = doc.notes[page]?.let { Hits.annotAt(it, x, y, slop) }
		if (note != null) select(page, note)
		else if (doc.textSel == null) { doc.clearSelection(); app.pageMenu = PlaceOnPage(doc, at, page, x, y) }
	}

	private fun link(page: Int, x: Float, y: Float) = doc.links[page]?.firstOrNull { it.bounds.contains(x, y) }
	private fun widget(page: Int, x: Float, y: Float) = doc.widgets[page]?.let { Hits.widgetAt(it, x, y) }

	private fun select(page: Int, a: Annot) {
		doc.textSel = null
		doc.area = null
		doc.selected = page to a.id
	}

	/** Starts selecting at the words under the pointer; twice takes a word, three times a line. */
	private fun startText(page: Int, x: Float, y: Float, mark: Boolean): Doing? {
		val t = doc.texts[page] ?: return null
		val i = Hits.charAt(t, x, y, if (mark) 14f else 5f)
		if (i < 0) return null
		doc.selected = null
		val r = when { mark || clicks == 1 -> i..i; clicks == 2 -> Hits.wordAt(t, i); else -> Hits.lineAt(t, i) }
		doc.textSel = DocState.TextSel(page, r.first, r.last)
		return SelectText(page, mark)
	}

	private fun extend(page: Int, x: Float, y: Float) {
		val sel = doc.textSel ?: return
		val i = Hits.charAt(doc.texts[page] ?: return, x, y)
		if (i >= 0) doc.textSel = sel.copy(end = i)
	}

	/** The corner that resizes the selected note, or its arrow's end or bend. */
	private fun grabHandle(at: Offset): Doing? {
		val (page, id) = doc.selected ?: return null
		val note = doc.notes[page]?.firstOrNull { it.id == id } ?: return null
		fun near(x: Float, y: Float) = (doc.toView(page, x, y) - at).getDistance() < 9 * app.density
		Hits.arrowOf(note)?.let { a ->
			if (near(a.tx, a.ty)) return Tip(page, note, a, false)
			if (a.mode != 0 && !a.ex.isNaN() && near(a.ex, a.ey)) return Tip(page, note, a, true)
		}
		val box = Hits.box(note)
		if (canResize(note) && near(box.right, box.bottom)) return Resize(page, note)
		return null
	}

	fun move(at: Offset) {
		if (!moved && (at - pressedAt).getDistance() < 4 * app.density) return
		val by = at - lastAt
		lastAt = at
		moved = true
		if (byFinger()) { line = null; doc.textSel = null; doing = Pan }
		val d = doing
		if (d is Pan) { doc.scrollBy(-by.x, -by.y); return }
		val page = when (d) {
			is Click -> d.page; is SelectText -> d.page; is Draw -> d.page; is Erase -> d.page; is Shape -> d.page; is Area -> d.page
			is Move -> d.page; is Resize -> d.page; is Tip -> d.page
			else -> return
		}
		val (_, x, y) = doc.toPage(at, page) ?: return
		when (d) {
			is Click -> if (d.note != null) {
				// A drag that began on marked words selects them.
				clicks = 1
				startText(page, d.x, d.y, false)?.let { doing = it; extend(page, x, y) }
			}
			is SelectText -> extend(page, x, y)
			is Draw, is Erase -> addPoint(page, x, y)
			is Shape -> if (tools.shape == ShapeKind.LINE || tools.shape == ShapeKind.ARROW) ghostLine = page to floatArrayOf(d.x, d.y, x, y)
				else ghost = page to box(d.x, d.y, x, y)
			is Area -> ghost = page to box(d.x, d.y, x, y)
			is Move -> ghost = page to RectF(Hits.box(d.note)).apply { offset(x - d.x, y - d.y) }
			is Resize -> ghost = page to resized(d.note, x, y)
			is Tip -> ghostArrow = d.note to d.arrow.copy().apply { if (d.elbow) { ex = x; ey = y } else { tx = x; ty = y } }
			else -> { }
		}
	}

	/** A finger is drawing although there is a pen. That is known only a moment after the press. */
	private fun byFinger() = app.settings.penSeen && tools.draws && doing !is Pan && doing !is Nothing && Pen.fingerSince(pressedWhen)

	private fun box(x0: Float, y0: Float, x1: Float, y1: Float) = RectF(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1))

	private fun addPoint(page: Int, x: Float, y: Float, first: Boolean = false) {
		val had = if (first) emptyList() else line?.second.orEmpty()
		if (had.isNotEmpty() && hypot(x - had[had.size - 2], y - had[had.size - 1]) * doc.zoom < 1.5f) return
		if (settingsPressure && Pen.acting) Pen.pressure?.let { pressureSum += it; tiltSum += Pen.tilt; pressureCount++ }
		line = page to had + x + y
	}

	private val settingsPressure get() = app.settings.pressure

	/** Pictures and stamps keep their shape, text boxes get as high as their text needs. */
	private fun resized(a: Annot, x: Float, y: Float): RectF {
		val b = Hits.box(a)
		val w = maxOf(12f, x - b.left)
		val h = maxOf(8f, y - b.top)
		val o = a.obj
		if (o != null && o.isText) return RectF(b.left, b.top, b.left + maxOf(24f, w), b.bottom)
		if (o != null || a.isNote) {
			val s = maxOf(w / b.width(), h / b.height())
			return RectF(b.left, b.top, b.left + b.width() * s, b.top + b.height() * s)
		}
		return RectF(b.left, b.top, b.left + w, b.top + h)
	}

	fun release(at: Offset) {
		if (byFinger()) { cancel(); if (tools.tool == Tool.MARK) doc.textSel = null; return }
		val d = doing
		val ghost = ghost
		val drawn = line?.second.orEmpty().toFloatArray()
		doing = Nothing
		this.ghost = null
		line = null
		when (d) {
			is Click -> click(d)
			is Pan -> if (!moved && wasIdle && clicks == 1 && !app.spaceHeld && doc.isNotebook && tools.tool == Tool.SELECT && app.settings.directTyping)
				doc.toPage(at)?.let { (page, x, y) -> app.typeAt(doc, page, x, y) }
			is SelectText -> if (d.mark) markSelection() else if (!moved && clicks == 1) doc.textSel = null
			is Draw -> finishStroke(d.page, drawn)
			is Erase -> {
				val radius = maxOf(3f, 8f / doc.zoom)
				if (!app.settings.eraseWhole) doc.edit(d.page) { eraseInk(d.page, drawn, radius, it) }
				else Hits.rubbed(doc.notes[d.page].orEmpty(), drawn, radius).let { ids -> if (ids.isNotEmpty()) doc.edit(d.page) { deleteAnnots(d.page, ids, it) } }
			}
			is Shape -> {
				val l = ghostLine
				val c = tools.colour()
				val w = tools.width
				val kind = tools.shape.ordinal
				val r = ghost?.second
				val ends = l?.second ?: r?.let { floatArrayOf(it.left, it.top, it.right, it.bottom) }
				if (ends != null) {
					doc.edit(d.page, { doc.selected = d.page to it }) { addShape(d.page, kind, ends[0], ends[1], ends[2], ends[3], c, w, it) }
					// One shape for each time the tool is taken.
					tools.tool = Tool.SELECT
				}
			}
			is Area -> if (ghost != null && ghost.second.width() > 4 && ghost.second.height() > 4) { doc.area = ghost; tools.tool = Tool.SELECT }
			is Move -> if (moved && ghost != null) finishMove(d, at, ghost.second) else if (!moved && d.note.isPicture && clicks == 1) app.showPicture(doc, d.page, d.note)
			is Resize -> if (ghost != null) finishResize(d.page, d.note, ghost.second)
			is Tip -> ghostArrow?.second?.let { a -> if (!d.elbow) a.anchored = false; doc.edit(d.page, { doc.selected = d.page to it }) { setArrow(d.page, d.note.id, a, it) } }
			else -> { }
		}
		ghostLine = null
		ghostArrow = null
	}

	/** The pointer was taken away, e.g. by another window. */
	fun cancel() { doing = Nothing; ghost = null; ghostLine = null; ghostArrow = null; line = null }

	private fun click(d: Click) {
		when (tools.tool) {
			Tool.SELECT -> {
				if (d.note != null) { select(d.page, d.note); return }
				app.markAt(doc, d.page, d.x, d.y)?.let { app.openMark(it); return }
				val w = widget(d.page, d.x, d.y)
				val l = link(d.page, d.x, d.y)
				doc.clearSelection()
				if (w != null) app.fillIn(doc, d.page, w)
				else if (l != null) { if (l.uri != null) app.askToBrowse(l.uri!!) else doc.jump(l.page) }
			}
			Tool.NOTE -> app.newNote(doc, d.page, d.x, d.y)
			Tool.TEXT -> app.typeAt(doc, d.page, d.x, d.y, box = true)
			Tool.TYPE -> app.typeAt(doc, d.page, d.x, d.y)
			Tool.PICTURE -> app.placePicture(doc, d.page, d.x, d.y)
			Tool.ATTACH -> app.placeFile(doc, d.page, d.x, d.y)
			Tool.STAMP -> app.placeStamp(doc, d.page, d.x, d.y)
			else -> { }
		}
	}

	private fun markSelection() {
		val sel = doc.textSel ?: return
		val quads = doc.selectedQuads
		if (quads.isNotEmpty() && (moved || clicks > 1)) app.mark(doc, sel.page, quads, tools.mark, tools.colour(Tool.MARK))
		doc.textSel = null
	}

	private fun finishStroke(page: Int, points: FloatArray) {
		if (points.isEmpty()) return
		// A dot is a very short line.
		val pts = if (points.size == 2) floatArrayOf(points[0], points[1], points[0] + 0.1f, points[1]) else points
		val marker = tools.tool == Tool.MARKER
		val s = DocState.Stroke(page, pts, tools.colour(), tools.width * widthScale, if (marker) 0.35f else 1f)
		doc.strokes.add(s)
		doc.engine?.addInk(page, pts, s.rgb, s.width, s.opacity) { list, _ ->
			if (list == null) doc.strokes.remove(s)
			doc.edited(page, list)
			doc.landed(s)
		}
	}

	private fun finishMove(d: Move, at: Offset, to: RectF) {
		val target = doc.toPage(at)?.first ?: d.page
		val keep: (Int) -> Unit = { doc.selected = target to it }
		if (target == d.page) {
			val box = Hits.box(d.note)
			if (abs(to.left - box.left) + abs(to.top - box.top) < 0.5f) return
			doc.edit(d.page, keep) { moveAnnot(d.page, d.note.id, to.left - box.left, to.top - box.top, it) }
		} else {
			val corner = doc.toView(d.page, to.left, to.top)
			val (_, x, y) = doc.toPage(corner, target) ?: return
			doc.edit(d.page, { id -> doc.reload(target) { keep(id) } }) { moveAnnotAcross(d.page, d.note.id, target, x, y, it) }
		}
	}

	private fun finishResize(page: Int, a: Annot, to: RectF) {
		val o = a.obj?.copy()
		doc.edit(page, { doc.selected = page to it }) { done ->
			if (o != null) { o.box = to; updateObj(page, a.id, o, done) } else resizeAnnot(page, a.id, RectF(a.rect), to, done)
		}
	}

	companion object {
		fun canResize(a: Annot) = a.obj?.let { !it.locked } ?: a.resizable
	}
}
