package com.indexium.linux.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.indexium.linux.core.Annot
import com.indexium.linux.core.Hits
import com.indexium.linux.core.PageLayout
import com.indexium.linux.core.PagePicture
import com.indexium.linux.core.PdfEngine
import com.indexium.linux.core.PxRect
import com.indexium.linux.core.RectF
import com.indexium.linux.core.TextPage
import com.indexium.linux.core.Widget
import com.indexium.linux.core.prettyName
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.awt.EventQueue
import java.io.File
import javax.swing.Timer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

fun PagePicture.toImage(): ImageBitmap =
	Image.makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), bgra, width * 4).toComposeImageBitmap()

/**
 * One open PDF: how it is being looked at, what is selected, its notes and saving. Used on the UI
 * thread only. [say] shows the user a short message.
 */
class DocState(val file: File, private val settings: Settings, val isNotebook: Boolean, private val say: (String) -> Unit) {
	sealed interface Status {
		data object Opening : Status
		data class Password(val wrong: Boolean) : Status
		data class Failed(val error: String) : Status
		data object Ready : Status
	}

	enum class Fit { NONE, WIDTH, PAGE }

	/** A page drawn [fullWidth] pixels wide, or only its [region] (pixels in that full-size picture). */
	class Drawn(val image: ImageBitmap, val fullWidth: Int, val version: Int, val region: PxRect? = null)

	data class TextSel(val page: Int, val anchor: Int, val end: Int) {
		val first get() = minOf(anchor, end)
		val last get() = maxOf(anchor, end)
	}

	/** A pen stroke shown until the page has been drawn again with it. */
	class Stroke(val page: Int, val points: FloatArray, val rgb: Int, val width: Float, val opacity: Float) { var version = Int.MAX_VALUE }

	/** The name shown; the user can give a book another one. */
	var title by mutableStateOf(prettyName(file.name))
	/** Text being typed on the page. */
	var typing by mutableStateOf<Typing?>(null)
	/** The part shown of odd (first, third…) and even pages, as parts of the page; null for all of it. */
	var cropOdd by mutableStateOf<RectF?>(null)
		private set
	var cropEven by mutableStateOf<RectF?>(null)
		private set
	var status by mutableStateOf<Status>(Status.Opening)
		private set
	var layout by mutableStateOf<PageLayout?>(null)
		private set
	/** How it looks unless chosen otherwise. A notebook is paper beside a book: one column, never dark. */
	val usualMode: Layout get() = if (isNotebook) Layout.SCROLL else settings.layout
	val usualColour: PageColour get() = if (isNotebook) PageColour.DAY else settings.usualPages
	var mode by mutableStateOf(usualMode)
		private set
	var colour by mutableStateOf(usualColour)
	var scroll by mutableStateOf(Offset.Zero)
		private set
	/** Pixels per point. */
	var zoom by mutableFloatStateOf(1f)
		private set
	var fit by mutableStateOf(Fit.WIDTH)
		private set
	/** The row shown when only one page is shown at a time. */
	private var single by mutableIntStateOf(0)

	val pages = mutableStateMapOf<Int, Drawn>()
	/** Sharp pictures of the visible part, for pages too large to draw whole. */
	val patches = mutableStateMapOf<Int, Drawn>()
	private val versions = HashMap<Int, Int>()

	val texts = mutableStateMapOf<Int, TextPage>()
	val notes = mutableStateMapOf<Int, List<Annot>>()
	val links = mutableStateMapOf<Int, List<PdfEngine.PLink>>()
	val widgets = mutableStateMapOf<Int, List<Widget>>()
	val strokes = mutableStateListOf<Stroke>()

	var textSel by mutableStateOf<TextSel?>(null)
	/** The selected note: its page and id. */
	var selected by mutableStateOf<Pair<Int, Int>?>(null)
	val selectedNote: Annot? get() = selected?.let { (p, id) -> notes[p]?.firstOrNull { it.id == id } }
	/** A marked-out part of a page, in page points. */
	var area by mutableStateOf<Pair<Int, RectF>?>(null)

	var view = Size.Zero
		private set
	/** Where this view is in the window, for dropping things on it. */
	var inWindow = Rect.Zero
	/** Pixels per point at 100%. */
	var actualSize = 96f / 72f
		private set

	var engine: PdfEngine? = null
		private set
	/** Goes up with every change, so lists of notes know they are old. */
	var changes by mutableIntStateOf(0)
		private set
	var dirty by mutableStateOf(false)
		private set
	var saving by mutableStateOf(false)
		private set
	/** Why the last save failed. */
	var saveError by mutableStateOf<String?>(null)
		private set
	var closed = false
		private set

	private var startAt = 0
	private val whenReady = ArrayList<() -> Unit>()

	private class Request(val job: PdfEngine.Job, val fullWidth: Int, val version: Int, val region: PxRect?)
	private val pageRequests = HashMap<Int, Request>()
	private val patchRequests = HashMap<Int, Request>()
	/** Redrawing at a new size waits until zooming or scrolling pauses; until then the old picture is stretched. */
	private val settle = Timer(120) { refresh(settled = true) }.apply { isRepeats = false }
	private val autosave = Timer(2000) { save() }.apply { isRepeats = false }

	val log: String get() = engine?.logText().orEmpty()
	val currentPage: Int get() = if (mode == Layout.SINGLE) single else layout?.pageAt(scroll.y + view.height / 3) ?: 0
	val visible: IntRange get() {
		val l = layout ?: return IntRange.EMPTY
		return if (mode == Layout.SINGLE) single..single else l.visible(scroll.y, view.height)
	}

	/* ---------- opening ---------- */

	/** Opens the file at [page], looking the way it was left. */
	fun open(page: Int = 0, layout: Int = -1, colour: Int = -1) {
		startAt = page
		Layout.entries.getOrNull(layout)?.let { mode = it }
		PageColour.entries.getOrNull(colour)?.let { this.colour = it }
		engine = PdfEngine(EventQueue::invokeLater).also { it.open(file, ::opened) }
	}

	fun authenticate(password: String) {
		status = Status.Opening
		engine?.authenticate(password, ::opened)
	}

	private fun opened(r: PdfEngine.OpenResult) {
		when (r) {
			is PdfEngine.OpenResult.Failed -> status = Status.Failed(r.error)
			is PdfEngine.OpenResult.NeedsPassword -> status = Status.Password(r.wrong)
			is PdfEngine.OpenResult.Opened -> {
				status = Status.Ready
				if (mode == Layout.SINGLE) fit = Fit.PAGE
				relayout(null)
				goToPage(startAt)
				engine?.measurePages { relayout(layout?.anchorAt(scroll.y)) }
				if (layout != null) ready()
				count.restart()
			}
		}
	}

	private fun ready() { whenReady.toList().also { whenReady.clear() }.forEach { it() } }

	/** Runs [body] now, or once the PDF is open and laid out. */
	fun onReady(body: () -> Unit) { if (status == Status.Ready && layout != null) body() else whenReady.add(body) }

	/** Stops everything. Changes that were not saved are lost, so see [finish]. */
	fun close() {
		if (closed) return
		closed = true
		settle.stop()
		autosave.stop()
		count.stop()
		engine?.close()
	}

	/** Saves if needed and then closes. [done] gets why saving failed; then the PDF stays open. */
	fun finish(done: (String?) -> Unit) {
		if (!dirty && engine?.pendingEdits != true) { close(); done(null); return }
		save { error -> if (error == null) close(); done(error) }
	}

	/* ---------- moving around ---------- */

	fun resized(size: Size, density: Float) {
		if (size == view && density * 96f / 72f == actualSize) return
		val first = view.width <= 0f
		val keep = layout?.anchorAt(scroll.y)
		view = size
		actualSize = density * 96f / 72f
		relayout(keep)
		if (first && status == Status.Ready) { goToPage(startAt); ready() }
	}

	/** Lays the pages out again, keeping [keep] at height [atY] of the view. */
	private fun relayout(keep: PageLayout.Anchor?, atY: Float = 0f) {
		val e = engine ?: return
		if (e.pageCount == 0 || view.width <= 0f) return
		val two = mode == Layout.TWO
		val w = FloatArray(e.pageCount) { shown(it).width() }
		val h = FloatArray(e.pageCount) { shown(it).height() }
		if (fit != Fit.NONE) {
			val widest = w.max() * if (two) 2 else 1
			val tallest = h.max()
			val byWidth = (view.width - 2 * GAP) / widest
			zoom = (if (fit == Fit.PAGE) minOf(byWidth, (view.height - 2 * GAP) / tallest) else byWidth).coerceIn(MIN_ZOOM, MAX_ZOOM)
		}
		val l = PageLayout(w, h, zoom, GAP, two)
		layout = l
		single = single.coerceIn(0, l.count - 1)
		scrollTo(Offset(scroll.x, if (keep == null) scroll.y else l.yOf(keep) - atY))
		settle.restart()
	}

	fun scrollTo(o: Offset) {
		val l = layout ?: return
		val x = o.x.coerceIn(0f, maxOf(0f, l.contentWidth - view.width))
		val y = if (mode == Layout.SINGLE) {
			val top = l.top(single) - GAP
			val height = l.height(single) + 2 * GAP
			// A page that fits is centred.
			if (height <= view.height) top - (view.height - height) / 2 else o.y.coerceIn(top, top + height - view.height)
		} else o.y.coerceIn(0f, maxOf(0f, l.contentHeight - view.height))
		scroll = Offset(x, y)
		refresh(settled = false)
	}

	fun scrollBy(dx: Float, dy: Float) {
		val before = scroll
		scrollTo(scroll + Offset(dx, dy))
		// Past the end of the only page shown, the next one comes.
		if (mode == Layout.SINGLE && dy != 0f && scroll.y == before.y) turn(if (dy > 0) 1 else -1)
	}

	private fun turn(by: Int) {
		val l = layout ?: return
		val to = single + by
		if (to !in 0 until l.count) return
		single = to
		scrollTo(Offset(scroll.x, if (by > 0) 0f else Float.MAX_VALUE))
	}

	/** One screen on, or one page when only one is shown and it fits. */
	fun pageDown(up: Boolean = false) = scrollBy(0f, view.height * if (up) -0.9f else 0.9f)

	fun goToPage(i: Int, y: Float = 0f) {
		val l = layout ?: return
		val page = i.coerceIn(0, l.count - 1)
		single = page
		scrollTo(Offset(scroll.x, l.top(page) - GAP + if (y > 0f) maxOf(0f, (y - shown(page).top) * zoom - view.height / 4) else 0f))
	}

	private val behind = mutableStateListOf<PageLayout.Anchor>()
	private val ahead = mutableStateListOf<PageLayout.Anchor>()
	val canGoBack get() = behind.isNotEmpty()
	val canGoForward get() = ahead.isNotEmpty()

	/** Goes somewhere from a link, the contents or a search, so "back" can return. */
	fun jump(page: Int, y: Float = 0f) {
		here()?.let(behind::add)
		ahead.clear()
		goToPage(page, y)
	}

	fun goBack(forward: Boolean = false) {
		val from = if (forward) ahead else behind
		val to = from.removeLastOrNull() ?: return
		here()?.let((if (forward) behind else ahead)::add)
		single = to.page
		scrollTo(Offset(scroll.x, layout!!.yOf(to)))
	}

	private fun here() = layout?.let { if (mode == Layout.SINGLE) PageLayout.Anchor(single, (scroll.y - it.top(single)) / it.height(single)) else it.anchorAt(scroll.y) }

	fun changeMode(m: Layout) {
		val page = currentPage
		mode = m
		fit = if (m == Layout.SINGLE) Fit.PAGE else if (fit == Fit.PAGE) Fit.WIDTH else fit
		relayout(null)
		goToPage(page)
	}

	/** Zooms by [factor], keeping what is under [focus] in place. */
	fun zoomBy(factor: Float, focus: Offset = Offset(view.width / 2, view.height / 2)) = zoomTo(zoom * factor, focus)

	fun zoomTo(value: Float, focus: Offset = Offset(view.width / 2, view.height / 2)) {
		val l = layout ?: return
		val new = value.coerceIn(MIN_ZOOM, MAX_ZOOM)
		fit = Fit.NONE
		if (new == zoom) return
		val keep = l.anchorAt(scroll.y + focus.y)
		// Pages are centred, so measure sideways from the middle of the column.
		val fromMiddle = (scroll.x + focus.x - columnWidth(l) / 2) * new / zoom
		zoom = new
		relayout(keep, focus.y)
		scrollTo(Offset(columnWidth(layout!!) / 2 + fromMiddle - focus.x, scroll.y))
	}

	fun fitTo(f: Fit) {
		val page = currentPage
		val keep = layout?.anchorAt(scroll.y) ?: return
		fit = f
		relayout(keep)
		if (f == Fit.PAGE) goToPage(page)
	}

	/** The part of page [i] that is shown, in page points. */
	fun shown(i: Int): RectF {
		val e = engine!!
		val c = if (i % 2 == 0) cropOdd else cropEven
		return if (c == null) RectF(0f, 0f, e.widths[i], e.heights[i]) else RectF(c.left * e.widths[i], c.top * e.heights[i], c.right * e.widths[i], c.bottom * e.heights[i])
	}

	/** Shows only parts of the pages, or all of them again (null). */
	fun crop(odd: RectF?, even: RectF?) {
		val page = currentPage
		cropOdd = odd
		cropEven = even
		relayout(null)
		goToPage(page)
	}

	/** Finds the white margins from a number of pages spread over the book, and hides them. */
	fun findMargins(done: () -> Unit) {
		val e = engine ?: return
		val sample = (0 until e.pageCount).let { all -> val step = maxOf(1, all.count() / 40); all.filter { it % step < 2 } }.take(80)
		val odd = RectF.empty()
		val even = RectF.empty()
		for ((k, i) in sample.withIndex()) e.render(i, 200, prio = PdfEngine.P_PREFETCH) { p ->
			p?.let(::inked)?.let { r -> (if (i % 2 == 0) odd else even).run { union(r.left, r.top); union(r.right, r.bottom) } }
			if (k != sample.size - 1) return@render
			fun part(r: RectF, other: RectF) = (if (r.width() > 0.2f && r.height() > 0.2f) r else other).takeIf { it.width() > 0.2f && it.height() > 0.2f }
				?.let { RectF(maxOf(0f, it.left - 0.015f), maxOf(0f, it.top - 0.015f), minOf(1f, it.right + 0.015f), minOf(1f, it.bottom + 0.015f)) }
			crop(part(odd, even), part(even, odd))
			done()
		}
	}

	/** Where there is anything but the paper, as parts of the page. */
	private fun inked(p: PagePicture): RectF? {
		var l = p.width; var t = p.height; var r = -1; var b = -1
		for (y in 0 until p.height) for (x in 0 until p.width) {
			val o = (y * p.width + x) * 4
			if ((0..2).any { (p.bgra[o + it].toInt() and 255) < 225 }) { l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y) }
		}
		return if (r < 0) null else RectF(l.toFloat() / p.width, t.toFloat() / p.height, (r + 1f) / p.width, (b + 1f) / p.height)
	}

	fun columnWidth(l: PageLayout) = maxOf(l.contentWidth, view.width)

	/** A point in the view as page, x and y in page points; the nearest page when [nearest] and between pages. */
	fun toPage(at: Offset, nearest: Int? = null): Triple<Int, Float, Float>? {
		val l = layout ?: return null
		val x = at.x + scroll.x
		val y = at.y + scroll.y
		val page = nearest ?: l.pageUnder(x, y, columnWidth(l))?.takeIf { it in visible } ?: return null
		val s = shown(page)
		return Triple(page, (x - l.left(page, columnWidth(l))) / zoom + s.left, (y - l.top(page)) / zoom + s.top)
	}

	fun toView(page: Int, x: Float, y: Float): Offset {
		val l = layout ?: return Offset.Zero
		val s = shown(page)
		return Offset(l.left(page, columnWidth(l)) + (x - s.left) * zoom - scroll.x, l.top(page) + (y - s.top) * zoom - scroll.y)
	}

	fun toView(page: Int, r: RectF) = Rect(toView(page, r.left, r.top), toView(page, r.right, r.bottom))

	fun pageSize(page: Int) = engine!!.let { Size(it.widths[page], it.heights[page]) }

	/* ---------- asking for pictures and what is on the pages ---------- */

	private fun version(i: Int) = versions[i] ?: 0

	private fun refresh(settled: Boolean) {
		val e = engine ?: return
		val l = layout ?: return
		if (closed) return
		val visible = visible
		val wanted = (visible.first - 1).coerceAtLeast(0)..(visible.last + 1).coerceAtMost(l.count - 1)

		pages.keys.filter { it !in visible.first - 2..visible.last + 2 }.forEach(pages::remove)
		patches.keys.filter { it !in visible }.forEach(patches::remove)
		cancelOutside(pageRequests, wanted)
		cancelOutside(patchRequests, visible)

		// The visible pages first, then their neighbours.
		for (i in visible.toList() + wanted.filter { it !in visible }) {
			val width = baseWidth(l, i)
			val version = version(i)
			val have = pages[i]
			val asked = pageRequests[i]
			if (have?.fullWidth == width && have.version == version) continue
			if (asked?.fullWidth == width && asked.version == version) continue
			// Only a new size can wait, not changed content.
			if ((have?.version == version || asked?.version == version) && !settled) continue
			pageRequests.remove(i)?.job?.cancel()
			val job = e.render(i, width, prio = if (i in visible) PdfEngine.P_VISIBLE else PdfEngine.P_PREFETCH) { p ->
				pageRequests.remove(i)
				if (p != null) {
					pages[i] = Drawn(p.toImage(), width, version)
					if (patches[i] == null) strokes.removeAll { it.page == i && it.version <= version }
				}
			}
			pageRequests[i] = Request(job, width, version, null)
		}
		if (settled) sharpen(e, l, visible) else if (visible.any { baseWidth(l, it) != fullWidth(l, it) }) settle.restart()
		if (settled) for (i in visible) ask(e, i)
		else settle.restart()
	}

	private val askedText = HashSet<Int>()

	/** Words, links, notes and form fields of a page, once it is being looked at. */
	private fun ask(e: PdfEngine, i: Int) {
		if (!askedText.add(i)) return
		e.annots(i) { notes[i] = it }
		e.links(i) { links[i] = it }
		e.widgets(i) { widgets[i] = it }
		e.textPage(i) { if (it != null) texts[i] = it }
	}

	/** Draws just the visible part of pages whose whole picture would be too large. */
	private fun sharpen(e: PdfEngine, l: PageLayout, visible: IntRange) {
		for (i in visible) {
			val full = fullWidth(l, i)
			if (baseWidth(l, i) == full) { patches.remove(i); continue }
			val s = shown(i)
			val x = scroll.x - l.left(i, columnWidth(l)) + s.left * zoom
			val y = scroll.y - l.top(i) + s.top * zoom
			val tall = (e.heights[i] * zoom).toInt()
			val region = PxRect(
				floor(x).toInt().coerceIn(0, full), floor(y).toInt().coerceIn(0, tall),
				ceil(x + view.width).toInt().coerceIn(0, full), ceil(y + view.height).toInt().coerceIn(0, tall)
			)
			if (region.width <= 0 || region.height <= 0) continue
			val version = version(i)
			if (patches[i]?.let { it.fullWidth == full && it.region == region && it.version == version } == true) continue
			if (patchRequests[i]?.let { it.fullWidth == full && it.region == region && it.version == version } == true) continue
			patchRequests.remove(i)?.job?.cancel()
			val job = e.render(i, full, region, PdfEngine.P_VISIBLE_SHARP) { p ->
				patchRequests.remove(i)
				if (p != null) patches[i] = Drawn(p.toImage(), full, version, region)
				strokes.removeAll { it.page == i && it.version <= version }
			}
			patchRequests[i] = Request(job, full, version, region)
		}
	}

	private fun cancelOutside(requests: HashMap<Int, Request>, keep: IntRange) {
		val it = requests.entries.iterator()
		while (it.hasNext()) {
			val r = it.next()
			if (r.key !in keep) { r.value.job.cancel(); it.remove() }
		}
	}

	/** The width of the whole page, also when only a part is shown. */
	fun fullWidth(l: PageLayout, i: Int) = (engine!!.widths[i] * l.zoom).roundToInt().coerceAtLeast(1)
	fun fullHeight(l: PageLayout, i: Int) = (engine!!.heights[i] * l.zoom).roundToInt().coerceAtLeast(1)

	private fun baseWidth(l: PageLayout, i: Int): Int {
		val pixels = fullWidth(l, i).toFloat() * fullHeight(l, i)
		val full = fullWidth(l, i)
		return if (pixels <= MAX_PAGE_PIXELS) full else (full * sqrt(MAX_PAGE_PIXELS / pixels)).toInt().coerceAtLeast(1)
	}

	/* ---------- selecting ---------- */

	fun clearSelection() { textSel = null; selected = null; area = null }

	val selectedText: String get() = textSel?.let { s -> texts[s.page]?.text(s.first, s.last) }.orEmpty()
	val selectedQuads: List<FloatArray> get() = textSel?.let { s -> texts[s.page]?.lineQuads(s.first, s.last) }.orEmpty()

	/** The words of a note, or the words it marks. */
	fun wordsOf(page: Int, a: Annot): String = (if (a.isMarkup) texts[page]?.let { Hits.textUnder(it, a.quads) } else null)?.ifBlank { null } ?: a.text

	/* ---------- changing ---------- */

	/** Starts a change on [page]. [then] gets the id of the new or changed note. */
	fun edit(page: Int, then: (Int) -> Unit = {}, start: PdfEngine.(done: (List<Annot>?, Int) -> Unit) -> Unit) {
		val e = engine ?: return
		e.start { list, id -> if (edited(page, list)) then(id) }
	}

	/** Takes in the notes of [page] after a change to it; null means it failed. */
	fun edited(page: Int, list: List<Annot>?): Boolean {
		if (list == null) {
			say("That could not be done. ${log.lines().last().substringAfter(": ").take(120)}")
			return false
		}
		notes[page] = list
		touched(page)
		return true
	}

	/** Reads the notes of another page that a change has reached. */
	fun reload(page: Int, then: () -> Unit = {}) { engine?.annots(page) { edited(page, it); then() } }

	private fun touched(page: Int) {
		versions[page] = version(page) + 1
		if (selected?.first == page && selectedNote == null) selected = null
		changed()
		if (page in visible) refresh(settled = true)
	}

	/** For each page the colour of its first note, or 0. For the page slider. */
	var marks by mutableStateOf(IntArray(0))
		private set
	private val count = Timer(700) { countNotes() }.apply { isRepeats = false }

	private fun countNotes() {
		val e = engine ?: return
		val all = IntArray(e.pageCount)
		e.scanNotes { from, _, colours -> for (k in colours.indices) if (from + k < all.size) all[from + k] = colours[k]; marks = all.copyOf() }
	}

	private fun changed() {
		count.restart()
		changes++
		dirty = true
		autosaveNow()
	}

	/** Makes the autosave timer match the setting now: starts it for unsaved work, or stops it. */
	fun autosaveNow() {
		if (dirty && (settings.autosave || isNotebook)) autosave.restart() else autosave.stop()
	}

	/** Leaves notes out of the pictures while they are being edited on the page, or none. */
	fun hide(ids: Set<Int>, page: Int) {
		engine?.setDrawFilter(ids) { if (it && page < (engine?.pageCount ?: 0)) { versions[page] = version(page) + 1; refresh(settled = true) } }
	}

	/** After an edit has reached the page: strokes drawn until now may go when it is next drawn. */
	fun landed(s: Stroke) { s.version = version(s.page) }

	/** Changes which pages there are, then goes to [show]. */
	fun editPages(show: Int?, start: PdfEngine.(done: (String?) -> Unit) -> Unit, then: () -> Unit = {}) {
		val e = engine ?: return
		e.start { error ->
			if (error != null) say(error) else { everythingChanged(); show?.let(::goToPage); then() }
		}
	}

	private fun everythingChanged() {
		clearSelection()
		for (m in listOf(texts, notes, links, widgets)) m.clear()
		askedText.clear()
		strokes.clear()
		val n = engine?.pageCount ?: 0
		for (i in 0 until n) versions[i] = version(i) + 1
		pages.keys.filter { it >= n }.forEach(pages::remove)
		changed()
		relayout(layout?.anchorAt(scroll.y))
		refresh(settled = true)
	}

	fun undo(redo: Boolean = false) {
		engine?.undo(redo) { ok -> if (ok) everythingChanged() else say(if (redo) "Nothing to redo" else "Nothing to undo") }
	}

	/* ---------- saving ---------- */

	private val waiting = ArrayList<(String?) -> Unit>()

	/** Saves into the PDF itself. Edits that arrive meanwhile are saved too before [done] is called. */
	fun save(done: ((String?) -> Unit)? = null) {
		val e = engine ?: return
		autosave.stop()
		done?.let(waiting::add)
		if (saving) return
		saving = true
		e.save { error ->
			saving = false
			dirty = e.dirty || e.pendingEdits
			if (error == null && dirty) { save(); return@save }
			// Said once, not after every try.
			if (error != null && saveError == null) say("Not saved: $error")
			saveError = error
			waiting.toList().also { waiting.clear() }.forEach { it(error) }
		}
	}

	companion object {
		const val GAP = 16f
		const val MIN_ZOOM = 0.1f
		const val MAX_ZOOM = 16f
		private const val MAX_PAGE_PIXELS = 6_000_000f
	}
}
