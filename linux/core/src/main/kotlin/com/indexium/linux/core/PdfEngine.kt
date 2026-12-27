package com.indexium.linux.core

import com.artifex.mupdf.fitz.Buffer
import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Cookie
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.DisplayListDevice
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.DrawDevice
import com.artifex.mupdf.fitz.Image
import com.artifex.mupdf.fitz.Link
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Outline
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.Pixmap
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.RectI
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A rectangle in whole pixels. */
data class PxRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
	val width get() = right - left
	val height get() = bottom - top
}

/** A drawn picture: opaque BGRA bytes, [width] * 4 bytes a row. */
class PagePicture(val width: Int, val height: Int, val bgra: ByteArray)

/**
 * All PDF work, on one worker thread. Ported from the Android app's PdfEngine. Jobs come from a priority queue: the visible page always goes before
 * background work, which is split into small chunks.
 *
 * MuPDF objects are only touched on the worker. Callbacks run on [ui], and never after [close].
 */
class PdfEngine(private val ui: Executor) {

	companion object {
		const val P_VISIBLE = 0
		const val P_VISIBLE_SHARP = 1
		const val P_SEARCH = 2
		const val P_PREFETCH = 3
		const val P_BACKGROUND = 6
		private const val KEEP_PAGES = 4
		/** A PDF claiming more pages than this is treated as broken: refused before allocating per-page arrays. */
		private const val MAX_PAGES = 50_000
		/** Caps for data taken out of a PDF. */
		private const val MAX_PICTURES_PER_NOTE = 20
		private const val MAX_PICTURE_BYTES = 20 * 1024 * 1024
		private const val MAX_PICTURES_TOTAL_BYTES = 50L * 1024 * 1024
		private const val MAX_EMBEDDED_BYTES = 50 * 1024 * 1024

		private const val PICS = "MgnPics"
		private const val FILES = "MgnFiles"
		private const val SIZE = "MgnSize"
		private const val CAT = "MgnCat"

		/** A file name from inside a PDF, made safe to use as a plain name in a folder. */
		fun safeName(name: String?, default: String): String =
			(name ?: "").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.').take(150).ifEmpty { default }

		private val SEQ = AtomicLong()
	}

	abstract class Job(private val prio: Int) : Comparable<Job> {
		private val seq = SEQ.incrementAndGet()
		@Volatile var cancelled = false
			private set
		abstract fun run()
		open fun cancel() { cancelled = true }
		open fun dispose() {}
		override fun compareTo(other: Job): Int =
			if (prio != other.prio) prio.compareTo(other.prio) else seq.compareTo(other.seq)
	}

	private class Loaded(val page: Page) {
		var list: DisplayList? = null
		var links: List<PLink>? = null
	}

	class PLink(val bounds: RectF, val uri: String?, val page: Int)
	class OItem(val title: String, val page: Int, val depth: Int)
	class Hit(val page: Int, val quads: List<FloatArray>, val snippet: String)

	sealed interface OpenResult {
		data class Opened(val title: String?, val pages: Int, val repaired: Boolean) : OpenResult
		/** [wrong] is true when a password was tried and refused. */
		data class NeedsPassword(val wrong: Boolean) : OpenResult
		data class Failed(val error: String) : OpenResult
	}

	private val queue = PriorityBlockingQueue<Job>()
	@Volatile var closed = false
		private set

	/* ---------- worker-thread state ---------- */
	private var doc: PDFDocument? = null
	private val pdf: PDFDocument? get() = doc
	private var password: String? = null
	/** What the file on disk looked like when it was last read or written here. */
	private var seen: Seen? = null
	private var writeFailed = false
	/** Writing a copy makes MuPDF think its changes are in the file itself. Then the next save must write everything. */
	private var copied = false
	/** The number of pages the UI thread knows of. */
	private var shownPages = 0
	private val loaded = LinkedHashMap<Int, Loaded>(8, 0.75f, true)

	/* ---------- UI-thread state: page sizes in points (the first page's size until each one is known) ---------- */
	var pageCount = 0
		private set
	var widths = FloatArray(0)
		private set
	var heights = FloatArray(0)
		private set

	/** Changes not written to the file yet. */
	var dirty = false
		private set
	/** Grows whenever pages may look different, so drawn pictures can be told apart. */
	var revision = 0
		private set
	private val mutationCount = AtomicInteger()
	/** Edits asked for but not finished. Safe from any thread. */
	val pendingEdits: Boolean get() = mutationCount.get() != 0

	@Volatile var file: File? = null
		private set

	private val logLines = ArrayDeque<String>()
	private val t0 = System.nanoTime()

	fun log(s: String) {
		synchronized(logLines) {
			logLines.addLast(String.format("%6.2fs  %s", (System.nanoTime() - t0) / 1e9, s))
			if (logLines.size > 400) logLines.removeFirst()
		}
	}

	fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

	private val thread = Thread(::loop, "mupdf").apply { isDaemon = true; start() }

	private fun loop() {
		while (true) {
			val j = queue.take()
			if (!j.cancelled) {
				try { j.run() } catch (t: Throwable) { log("job failed: $t") }
			}
			j.dispose()
			if (j is QuitJob) break
		}
		// Anything still queued: free its cookie.
		while (true) { (queue.poll() ?: break).dispose() }
	}

	private fun <T : Job> post(j: T): T {
		if (closed) j.dispose() else queue.add(j)
		return j
	}

	private fun bg(prio: Int, body: () -> Unit) = post(object : Job(prio) { override fun run() = body() })

	private fun ui(body: () -> Unit) { ui.execute { if (!closed) body() } }

	/* ---------- open ---------- */

	fun open(file: File, onDone: (OpenResult) -> Unit) {
		// Through any link, so saving replaces the real file and not the link to it.
		val real = try { file.canonicalFile } catch (_: IOException) { file.absoluteFile }
		this.file = real
		bg(P_VISIBLE) {
			val d = try {
				seen = Seen.of(real)
				Document.openDocument(real.path)
			} catch (t: Throwable) {
				log("open failed: $t")
				ui { onDone(OpenResult.Failed(t.message ?: t.toString())) }
				return@bg
			}
			// MuPDF goes by content, so an archive or e-book renamed to .pdf gets this far.
			if (d !is PDFDocument) {
				d.destroy()
				ui { onDone(OpenResult.Failed("This is not a PDF")) }
				return@bg
			}
			doc = d
			if (d.needsPassword()) ui { onDone(OpenResult.NeedsPassword(false)) } else finishOpen(d, onDone)
		}
	}

	fun authenticate(password: String, onDone: (OpenResult) -> Unit) {
		bg(P_VISIBLE) {
			val d = doc ?: return@bg
			if (d.authenticatePassword(password)) {
				this.password = password
				finishOpen(d, onDone)
			}
			else ui { onDone(OpenResult.NeedsPassword(true)) }
		}
	}

	private fun finishOpen(d: PDFDocument, onDone: (OpenResult) -> Unit) {
		val n = try { d.countPages() } catch (t: Throwable) {
			ui { onDone(OpenResult.Failed(t.message ?: t.toString())) }
			return
		}
		if (n !in 1..MAX_PAGES) {
			log("refusing implausible page count: $n")
			ui { onDone(OpenResult.Failed(if (n < 1) "This file has no pages" else "This file claims $n pages, which is not plausible")) }
			return
		}
		val repaired = d.wasRepaired()
		val title = try { d.getMetaData(Document.META_INFO_TITLE)?.takeIf { it.isNotBlank() } } catch (_: Throwable) { null }
		// Only the first page is measured now; the others are assumed to be the same size until measured.
		var w = 612f
		var h = 792f
		try {
			val b = load(0).page.bounds
			if (b.x1 > b.x0 && b.y1 > b.y0) { w = b.x1 - b.x0; h = b.y1 - b.y0 }
		} catch (t: Throwable) { log("page 1 size failed: $t") }
		try { d.enableJournal() } catch (t: Throwable) { log("undo not available: $t") }
		log("pages: $n" + if (repaired) ", the file was damaged and MuPDF repaired it" else "")
		shownPages = n
		ui {
			pageCount = n
			widths = FloatArray(n) { w }
			heights = FloatArray(n) { h }
			onDone(OpenResult.Opened(title, n, repaired))
		}
	}

	/* ---------- pages (worker only) ---------- */

	private fun load(i: Int): Loaded {
		loaded[i]?.let { return it }
		val l = Loaded(doc!!.loadPage(i))
		loaded[i] = l
		while (loaded.size > KEEP_PAGES) {
			val it = loaded.entries.iterator()
			val old = it.next().value
			it.remove()
			free(old)
		}
		return l
	}

	private fun free(l: Loaded) {
		l.list?.destroy()
		l.page.destroy()
	}

	/** Measures the pages after the first one, a few at a time, so drawing never waits long. */
	fun measurePages(onChange: () -> Unit) = measureFrom(1, onChange)

	private fun measureFrom(from: Int, onChange: () -> Unit) {
		bg(P_BACKGROUND) {
			val d = doc ?: return@bg
			val n = d.countPages()
			val to = minOf(n, from + 8)
			val sizes = arrayOfNulls<Pair<Float, Float>>(maxOf(0, to - from))
			for (i in from until to) {
				try {
					val cached = loaded[i]
					val p = cached?.page ?: d.loadPage(i)
					val b = p.bounds
					if (b.x1 > b.x0 && b.y1 > b.y0) sizes[i - from] = (b.x1 - b.x0) to (b.y1 - b.y0)
					if (cached == null) p.destroy()
				} catch (t: Throwable) { log("page ${i + 1} size failed: $t") }
			}
			ui {
				var changed = false
				sizes.forEachIndexed { k, s ->
					val i = from + k
					if (s != null && i in widths.indices && (widths[i] != s.first || heights[i] != s.second)) {
						widths[i] = s.first; heights[i] = s.second
						changed = true
					}
				}
				if (changed) onChange()
			}
			if (to < n && !closed) measureFrom(to, onChange)
		}
	}

	/* ---------- drawing ---------- */

	/**
	 * Draws [page] as if it were [fullWidth] pixels wide. With [region] (pixels in that full-size
	 * picture) only that part is drawn, for sharp zoomed views. [done] gets null when drawing fails,
	 * and is not called for a cancelled job.
	 */
	fun render(page: Int, fullWidth: Int, region: PxRect? = null, prio: Int = P_VISIBLE, done: (PagePicture?) -> Unit): Job =
		post(RenderJob(page, fullWidth, region, prio, done))

	private inner class RenderJob(
		val page: Int, val fullWidth: Int, val region: PxRect?, prio: Int, val done: (PagePicture?) -> Unit
	) : Job(prio) {
		private val lock = Any()
		private var cookie: Cookie? = Cookie()

		override fun cancel() {
			super.cancel()
			synchronized(lock) { cookie?.abort() }
		}

		override fun dispose() {
			synchronized(lock) { cookie?.destroy(); cookie = null }
		}

		override fun run() {
			val picture = try { draw(this, cookie) } catch (t: Throwable) {
				if (!cancelled) log("draw failed on page ${page + 1}: $t")
				null
			}
			ui { if (!cancelled) done(picture) }
		}
	}

	private fun draw(job: RenderJob, cookie: Cookie?): PagePicture? {
		if (doc == null) return null
		val l = load(job.page)
		val b = l.page.bounds
		val pw = b.x1 - b.x0
		val ph = b.y1 - b.y0
		if (pw <= 0f || ph <= 0f) return null
		val scale = job.fullWidth / pw
		val r = job.region ?: PxRect(0, 0, job.fullWidth, Math.round(ph * scale))
		if (r.width <= 0 || r.height <= 0) return null
		val list = l.list ?: (filtered(l.page) ?: l.page.toDisplayList()).also { l.list = it }
		val ctm = Matrix(scale, scale)
		val origin = RectI(Rect(b).transform(ctm))
		val pix = Pixmap(ColorSpace.DeviceBGR, origin.x0 + r.left, origin.y0 + r.top, r.width, r.height, true)
		try {
			pix.clear(255)
			val dev = DrawDevice(pix)
			try {
				list.run(dev, ctm, cookie)
				dev.close()
			} finally { dev.destroy() }
			if (job.cancelled) return null
			return PagePicture(r.width, r.height, pix.samples)
		} finally { pix.destroy() }
	}

	/* ---------- links ---------- */

	fun links(page: Int, onDone: (List<PLink>) -> Unit) {
		bg(P_PREFETCH) {
			val d = doc ?: return@bg
			val l = try { load(page) } catch (t: Throwable) { return@bg }
			val res = l.links ?: run {
				val out = ArrayList<PLink>()
				try {
					val ls: Array<Link>? = l.page.links
					if (ls != null) for (k in ls) {
						val r = k.getBounds()
						val rf = RectF(r.x0, r.y0, r.x1, r.y1)
						if (k.isExternal()) { val u = k.getURI(); if (NoteLink.isSafeWeb(u)) out.add(PLink(rf, u, -1)) else log("dropped link: " + u?.take(80)) }
						else {
							val target = try { d.pageNumberFromLocation(d.resolveLink(k)) } catch (_: Throwable) { -1 }
							out.add(PLink(rf, null, target))
						}
					}
				} catch (t: Throwable) { log("links failed on page " + (page + 1) + ": $t") }
				l.links = out
				out
			}
			ui { onDone(res) }
		}
	}

	/* ---------- outline ---------- */

	fun outline(onDone: (List<OItem>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val d = doc ?: return@bg
			val out = ArrayList<OItem>()
			try {
				val ol: Array<Outline>? = d.loadOutline()
				if (ol != null) flatten(d, ol, 0, out)
			} catch (t: Throwable) { log("outline failed: $t") }
			// Some PDFs ship an "outline" that is just the file name repeated per page (R7):
			// show those as "Page N" instead of the same long name on every row.
			val bases = ArrayList<String>()
			file?.let { bases.add(prettyName(it.name)) }
			if (bases.isNotEmpty()) for (i in out.indices) {
				val t = out[i].title.trim()
				if (out[i].page >= 0 && bases.any { b -> b.isNotEmpty() && (t == b || t.startsWith(b)) }) out[i] = OItem("Page " + (out[i].page + 1), out[i].page, out[i].depth)
			}
			ui { onDone(out) }
		}
	}

	private fun flatten(d: Document, list: Array<Outline>, depth: Int, out: ArrayList<OItem>) {
		for (node in list) {
			if (out.size >= 3000) return
			val title = node.title
			if (title != null) {
				val p = try { d.pageNumberFromLocation(d.resolveLink(node)) } catch (_: Throwable) { -1 }
				out.add(OItem(title, p, depth))
			}
			val down = node.down
			if (down != null && depth < 8) flatten(d, down, depth + 1, out)
		}
	}

	/* ---------- search ---------- */

	class SearchToken { @Volatile var stopped = false }

	/** Searches page by page from [from], wrapping round, and reports each page with hits. */
	fun search(q: String, from: Int, onHits: (Hit) -> Unit, onProgress: (Int, Int) -> Unit, onDone: (Int) -> Unit): SearchToken {
		val tok = SearchToken()
		searchStep(q, from, 0, 0, tok, onHits, onProgress, onDone)
		return tok
	}

	private fun searchStep(
		q: String, from: Int, done: Int, found: Int, tok: SearchToken,
		onHits: (Hit) -> Unit, onProgress: (Int, Int) -> Unit, onDone: (Int) -> Unit
	) {
		bg(P_SEARCH) {
			val d = doc ?: return@bg
			if (tok.stopped) return@bg
			val n = d.countPages()
			var k = done
			var f = found
			val end = minOf(n, done + 4)
			while (k < end) {
				val i = (from + k) % n
				try {
					val p = load(i).page
					val hits: Array<Array<Quad>>? = p.search(q)
					if (hits != null && hits.isNotEmpty()) {
						val lines = lineTexts(i)
						for (h in hits) {
							val quads = h.map { floatArrayOf(it.ul_x, it.ul_y, it.ur_x, it.ur_y, it.ll_x, it.ll_y, it.lr_x, it.lr_y) }
							val qd = quads.firstOrNull()
							var snip = ""
							if (qd != null) {
								val cx = (qd[0] + qd[6]) / 2
								val cy = (qd[1] + qd[7]) / 2
								snip = lines.firstOrNull { it.first.contains(cx, cy) }?.second
									?: lines.minByOrNull { Math.abs(it.first.centerY() - cy) }?.second ?: ""
							}
							val hit = Hit(i, quads, snip.trim())
							f++
							ui { if (!tok.stopped) onHits(hit) }
						}
					}
				} catch (t: Throwable) { log("search failed on page " + (i + 1) + ": $t") }
				k++
			}
			val kk = k
			val ff = f
			ui { if (!tok.stopped) onProgress(kk, n) }
			if (kk < n && !tok.stopped) searchStep(q, from, kk, ff, tok, onHits, onProgress, onDone)
			else ui { if (!tok.stopped) onDone(ff) }
		}
	}

	/** Each text line of a page with its box. */
	private fun lineTexts(page: Int): List<Pair<RectF, String>> {
		val tp = readText(page)
		val out = ArrayList<Pair<RectF, String>>()
		var a = 0
		while (a < tp.size) {
			var b = a
			while (b + 1 < tp.size && tp.line[b + 1] == tp.line[a]) b++
			val box = RectF.empty()
			for (k in a * 8 until (b + 1) * 8 step 2) box.union(tp.quads[k], tp.quads[k + 1])
			out.add(box to tp.text(a, b))
			a = b + 1
		}
		return out
	}

	/* ---------- notes already in the PDF ---------- */

	/**
	 * Counts the notes on each page by reading the page's /Annots entry, without loading the page.
	 * Hidden annotations (pictures and links that belong to a note), popups and links
	 * are not counted.
	 */
	fun scanNotes(onChunk: (Int, IntArray, IntArray) -> Unit) {
		scanFrom(0, onChunk)
	}

	private fun scanFrom(from: Int, onChunk: (Int, IntArray, IntArray) -> Unit) {
		bg(P_BACKGROUND) {
			val d = doc ?: return@bg
			val p = pdf ?: return@bg
			val n = d.countPages()
			val to = minOf(n, from + 40)
			val counts = IntArray(to - from)
			val cols = IntArray(to - from)
			for (i in from until to) {
				try { counts[i - from] = notesOn(p, i); if (counts[i - from] > 0) cols[i - from] = firstColour(p, i) } catch (_: Throwable) { }
			}
			ui { onChunk(from, counts, cols) }
			if (to < n && !closed) scanFrom(to, onChunk)
		}
	}

	/** The entries of a page's /Annots that are notes: not links, popups, form fields or hidden ones. */
	private fun noteObjects(p: PDFDocument, i: Int): List<PDFObject> {
		val an = p.findPage(i).get("Annots") ?: return emptyList()
		if (an.isNull) return emptyList()
		return (0 until an.size()).map { an.get(it) }.filter { a ->
			val sub = a.get("Subtype")
			val name = if (sub == null || sub.isNull) "" else sub.asName()
			val f = a.get("F")
			val hidden = f != null && !f.isNull && f.asInteger() and 2 != 0
			name !in setOf("", "Link", "Popup", "Widget") && !hidden
		}
	}

	private fun notesOn(p: PDFDocument, i: Int) = noteObjects(p, i).size

	/** The colour of the first note on a page; orange when it has none. */
	private fun firstColour(p: PDFDocument, i: Int): Int {
		for (a in noteObjects(p, i)) {
			val c = a.get("C")
			if (c == null || c.isNull || c.size() < 3) continue
			fun ch(j: Int) = (c.get(j).asFloat() * 255f).toInt().coerceIn(0, 255)
			return Rgb.rgb(ch(0), ch(1), ch(2))
		}
		return 0xFFE07B39.toInt()
	}

	/* ---------- text on a page (for selecting) ---------- */

	fun textPage(page: Int, onDone: (TextPage?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			doc ?: return@bg
			val tp = try { readText(page) } catch (t: Throwable) { log("text failed on page " + (page + 1) + ": $t"); null }
			ui { onDone(tp) }
		}
	}

	private fun readText(page: Int): TextPage {
		val p = load(page).page
		val st = p.toStructuredText("preserve-whitespace,preserve-ligatures")
		val cps = ArrayList<Int>()
		val qs = ArrayList<Float>()
		val ln = ArrayList<Int>()
		val bk = ArrayList<Int>()
		try {
			var lineNo = 0
			var blockNo = 0
			val blocks = st.blocks
			if (blocks != null) for (b in blocks) {
				val lines = b?.lines ?: continue
				for (l in lines) {
					val chars = l?.chars ?: continue
					for (c in chars) {
						val q = c?.quad ?: continue
						cps.add(c.c)
						qs.add(q.ul_x); qs.add(q.ul_y); qs.add(q.ur_x); qs.add(q.ur_y)
						qs.add(q.ll_x); qs.add(q.ll_y); qs.add(q.lr_x); qs.add(q.lr_y)
						ln.add(lineNo); bk.add(blockNo)
					}
					lineNo++
				}
				blockNo++
			}
		} finally {
			st.destroy()
		}
		return TextPage(page, cps.toIntArray(), qs.toFloatArray(), ln.toIntArray(), bk.toIntArray())
	}

	/* ---------- annotations (notes) on a page ---------- */

	fun annots(page: Int, onDone: (List<Annot>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			doc ?: return@bg
			val out = try { readAnnots(page) } catch (t: Throwable) { log("notes failed on page " + (page + 1) + ": $t"); emptyList() }
			ui { onDone(out) }
		}
	}

	private fun readAnnots(page: Int): List<Annot> {
		val pg = load(page).page as? PDFPage ?: return emptyList()
		val out = ArrayList<Annot>()
		val list: Array<PDFAnnotation>? = pg.annotations
		if (list != null) for (a in list) {
			try { readOne(a)?.let { out.add(it) } } catch (_: Throwable) { }
		}
		return out
	}

	private fun str(o: PDFObject?, key: String): String? = try {
		val v = o?.get(key)
		if (v == null || v.isNull) null else v.asString()
	} catch (_: Throwable) { null }

	private fun readOne(a: PDFAnnotation): Annot? {
		val t = a.type
		if (t == PDFAnnotation.TYPE_LINK || t == PDFAnnotation.TYPE_POPUP || t == PDFAnnotation.TYPE_WIDGET) return null
		val o = a.getObject()
		val b = a.bounds
		val qs = ArrayList<FloatArray>()
		if (t == PDFAnnotation.TYPE_HIGHLIGHT || t == PDFAnnotation.TYPE_UNDERLINE || t == PDFAnnotation.TYPE_SQUIGGLY || t == PDFAnnotation.TYPE_STRIKE_OUT) {
			val q: Array<Quad>? = try { a.quadPoints } catch (_: Throwable) { null }
			if (q != null) for (x in q) qs.add(floatArrayOf(x.ul_x, x.ul_y, x.ur_x, x.ur_y, x.ll_x, x.ll_y, x.lr_x, x.lr_y))
		}
		val ink = ArrayList<FloatArray>()
		if (t == PDFAnnotation.TYPE_INK) try {
			val il = a.inkList
			if (il != null) for (stroke in il) {
				if (stroke == null) continue
				val f = FloatArray(stroke.size * 2)
				for ((k, pt) in stroke.withIndex()) { f[k * 2] = pt.x; f[k * 2 + 1] = pt.y }
				ink.add(f)
			}
		} catch (_: Throwable) { }
		val c = try { a.color } catch (_: Throwable) { null }
		// Fold the annotation's PDF opacity back into the colour's alpha, so
		// translucent highlights/strokes keep their transparency in Indexium
		// (dots, previews, copies) instead of coming back opaque.
		val alpha = Math.round(opacityOf(a) * 255f)
		val rgb = if (c != null && c.size >= 3) Rgb.argb(alpha, (c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt())
			else if (c != null && c.size == 1) Rgb.argb(alpha, (c[0] * 255).toInt(), (c[0] * 255).toInt(), (c[0] * 255).toInt())
			else Rgb.YELLOW
		val contents = try { a.contents ?: "" } catch (_: Throwable) { "" }
		val obj = Obj.parse(str(o, Obj.KEY), contents)
		val pics = try { val p = o.get(PICS); if (p == null || p.isNull) 0 else p.size() } catch (_: Throwable) { 0 }
		if (obj != null) obj.pics = pics
		val replyTo = try { val irt = o.get("IRT"); if (irt == null || irt.isNull) 0 else irt.asIndirect() } catch (_: Throwable) { 0 }
		val icon = if (t == PDFAnnotation.TYPE_TEXT || t == PDFAnnotation.TYPE_FILE_ATTACHMENT) try { a.icon ?: "" } catch (_: Throwable) { "" } else ""
		var fileName = ""
		if (t == PDFAnnotation.TYPE_FILE_ATTACHMENT) try {
			val fs = a.filespec
			if (fs != null && !fs.isNull) fileName = pdf?.getFilespecParams(fs)?.filename ?: ""
		} catch (_: Throwable) { }
		var line: FloatArray? = null
		if (t == PDFAnnotation.TYPE_LINE) try { val l = a.line; if (l != null && l.size == 2) line = floatArrayOf(l[0].x, l[0].y, l[1].x, l[1].y) } catch (_: Throwable) { }
		val id = try { o.asIndirect() } catch (_: Throwable) { 0 }
		val files = ArrayList<String>()
		try {
			val arr = o.get(FILES)
			if (arr != null && !arr.isNull) for (k in 0 until arr.size()) files.add(pdf?.getFilespecParams(arr.get(k))?.filename ?: "file")
		} catch (_: Throwable) { }
		return Annot(id, t, RectF(b.x0, b.y0, b.x1, b.y1), qs, rgb, a.flags and 2 != 0, contents, ink, obj,
			TextStyle.parse(str(o, TextStyle.KEY)), pics, replyTo, icon, fileName, line, files,
			NoteLink.parse(str(o, NoteLink.KEY)), str(o, CAT) ?: "", ArrowVal.parse(str(o, ArrowVal.KEY)))
	}

	private fun findAnnot(pg: PDFPage, id: Int): PDFAnnotation? {
		val list: Array<PDFAnnotation> = pg.annotations ?: return null
		return list.firstOrNull { try { it.getObject().asIndirect() == id } catch (_: Throwable) { false } }
	}

	/** After an edit: rebuild the page's picture data and mark the file as changed. */
	private fun edited(page: Int, pg: PDFPage) {
		try { pg.update() } catch (_: Throwable) { }
		loaded[page]?.let { l -> try { l.list?.destroy() } catch (_: Throwable) { }; l.list = null }
		ui { dirty = true; revision++ }
	}


	/** An annotation's PDF opacity (1 when it can't be read). */
	private fun opacityOf(a: PDFAnnotation): Float {
		return try { a.opacity.coerceIn(0f, 1f) } catch (_: Throwable) { 1f }
	}

	/** A colour's alpha as a 0–1 opacity; alpha 0 (unset/legacy colours) counts as opaque. */
	private fun alphaOf(rgb: Int): Float {
		val a = Rgb.alpha(rgb)
		return if (a == 0) 1f else a / 255f
	}

	/**
	 * Writes a standard annotation's colour and transparency. The alpha of
	 * [rgb] (from the picker's opacity slider) becomes the PDF opacity (CA),
	 * always set — including back to 1 — so recolouring a translucent
	 * annotation opaque clears its old transparency. Not for Indexium objects:
	 * their appearance bitmap already carries alpha (see writeObj).
	 */
	private fun setColourAlpha(a: PDFAnnotation, rgb: Int) {
		a.setColor(Rgb.floats(rgb))
		try { a.setOpacity(alphaOf(rgb)) } catch (_: Throwable) { }
	}

	/** One undoable step (MuPDF's journal). */
	private fun <T> op(name: String, body: () -> T): T {
		val p = pdf
		var began = false
		try { if (p != null) { p.beginOperation(name); began = true } } catch (_: Throwable) { }
		try {
			val r = body()
			if (began) try { p!!.endOperation() } catch (_: Throwable) { }
			return r
		} catch (t: Throwable) {
			if (began) try { p!!.abandonOperation() } catch (_: Throwable) { }
			throw t
		}
	}

	/** What an edit returns when there was nothing to change. */
	private val UNCHANGED = -1

	/** Runs an edit on [page] on the worker; calls back with the page's annotations (null if it failed) and a new annotation's id. */
	private fun edit(page: Int, name: String, onDone: (List<Annot>?, Int) -> Unit, body: (PDFPage) -> Int) {
		if (closed) return
		mutationCount.incrementAndGet()
		fun complete(list: List<Annot>?, id: Int) {
			ui.execute {
				try { if (!closed) onDone(list,id) }
				finally { mutationCount.decrementAndGet() }
			}
		}
		bg(P_VISIBLE) {
			try {
				if (doc == null) throw IllegalStateException("Document not open")
				val pg = load(page).page as? PDFPage ?: throw IllegalStateException("Only PDF files can have notes")
				val newId = op(name) {
					val id = body(pg)
					if (id != UNCHANGED) edited(page, pg)
					id
				}
				complete(readAnnots(page),newId)
			} catch (t: Throwable) {
				log("$name failed on page " + (page + 1) + ": $t")
				complete(null,0)
			}
		}
	}

	private fun idOf(a: PDFAnnotation) = try { a.getObject().asIndirect() } catch (_: Throwable) { 0 }

	private fun stamp(a: PDFAnnotation) {
		try { a.setModificationDate(java.util.Date()) } catch (_: Throwable) { }
	}

	/** Note text with its style: plain text for every app, rich text for Adobe & co, and Indexium's own copy of the style. */
	private fun writeText(a: PDFAnnotation, text: String, st: TextStyle?) {
		a.setContents(text)
		if (st != null) {
			try { a.setRichContents(text, st.rich(text)) } catch (_: Throwable) { }
			a.getObject().put(TextStyle.KEY, st.json())
		}
	}

	/* ----- highlights, underlines, strike-outs, squiggles ----- */

	fun addMarkup(page: Int, type: Int, quads: List<FloatArray>, rgb: Int, note: String?, st: TextStyle?, pics: List<ByteArray>,
		ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Mark text", onDone) { pg ->
		val a = pg.createAnnotation(type)
		a.setQuadPoints(quads.map { Quad(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7]) }.toTypedArray())
		setColourAlpha(a, rgb)
		if (!note.isNullOrEmpty()) writeText(a, note, st)
		addPics(a, pics)
		applyExtras(a, ex)
		stamp(a)
		upd(a)
		idOf(a)
	}

	fun recolor(page: Int, id: Int, rgb: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Colour", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = readOne(a)?.obj
		if (o != null) { o.color = rgb; writeObj(pg, a, o) } else { setColourAlpha(a, rgb); upd(a); id }
	}

	/** Turns a highlight into an underline or back (a new annotation with the same quads, colour and note). */
	fun switchType(page: Int, id: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change type", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val nt = if (a.type == PDFAnnotation.TYPE_HIGHLIGHT) PDFAnnotation.TYPE_UNDERLINE else PDFAnnotation.TYPE_HIGHLIGHT
		val n = pg.createAnnotation(nt)
		n.setQuadPoints(a.quadPoints)
		n.setColor(a.color)
		try { n.setOpacity(opacityOf(a)) } catch (_: Throwable) { }
		val ct = a.contents
		if (!ct.isNullOrEmpty()) writeText(n, ct, TextStyle.parse(str(a.getObject(), TextStyle.KEY)))
		copyPics(a, n)
		copyKeys(a, n)
		upd(n)
		pg.deleteAnnotation(a)
		idOf(n)
	}

	/** Deletes notes, with their replies and the text boxes that belong to a picture. */
	fun deleteAnnots(page: Int, ids: List<Int>, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Delete", onDone) { pg ->
		val all = pg.annotations ?: emptyArray()
		val gone = HashSet(ids)
		for (a in all) {
			val r = try { readOne(a) } catch (_: Throwable) { null } ?: continue
			if (r.replyTo in ids || (r.obj?.group ?: 0) in ids) gone.add(r.id)
		}
		for (a in all) if (idOf(a) in gone) pg.deleteAnnotation(a)
		0
	}

	/** Sets the text (and style) of a note, highlight note, text box or typewriter text. */
	fun setText(page: Int, id: Int, text: String, st: TextStyle, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Edit text", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = readOne(a)?.obj
		if (o != null) { o.text = text; o.style = st; writeObj(pg, a, o) }
		else { writeText(a, text, st); stamp(a); upd(a); id }
	}

	/* ----- sticky notes and replies ----- */

	fun addNote(page: Int, x: Float, y: Float, rgb: Int, text: String, st: TextStyle, icon: String, pics: List<ByteArray>,
		ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Note", onDone) { pg ->
		val a = pg.createAnnotation(PDFAnnotation.TYPE_TEXT)
		a.setRect(Rect(x, y, x + 40f, y + 40f))
		try { a.setIcon(icon) } catch (_: Throwable) { }
		setColourAlpha(a, rgb)
		writeText(a, text, st)
		addPics(a, pics)
		applyExtras(a, ex)
		stamp(a)
		upd(a)
		idOf(a)
	}

	fun setIcon(page: Int, id: Int, icon: String, rgb: Int?, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Icon", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		a.setIcon(icon); if (rgb != null) setColourAlpha(a, rgb); upd(a); id
	}

	/** A reply to a note: a hidden note that points at it (the PDF "in reply to" link, as Adobe does). */
	fun addReply(page: Int, parentId: Int, text: String, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Reply", onDone) { pg ->
		val parent = findAnnot(pg, parentId) ?: throw IllegalStateException("note not found")
		val r = parent.rect
		val a = pg.createAnnotation(PDFAnnotation.TYPE_TEXT)
		a.setRect(Rect(r.x0, r.y0, r.x0 + 20f, r.y0 + 20f))
		try { a.setIcon("Comment") } catch (_: Throwable) { }
		a.setContents(text)
		a.setFlags(2)
		a.getObject().put("IRT", parent.getObject())
		a.getObject().put("RT", pdf!!.newName("R"))
		stamp(a)
		upd(a)
		idOf(a)
	}

	/* ----- pictures kept inside notes ----- */


	private fun addPics(a: PDFAnnotation, pics: List<ByteArray>) {
		if (pics.isEmpty()) return
		val p = pdf ?: return
		val o = a.getObject()
		val old = o.get(PICS)
		val arr = p.newArray()
		if (old != null && !old.isNull) for (k in 0 until old.size()) arr.push(old.get(k))
		for (raw in pics) {
			val bytes = Pictures.shrink(raw)
			val buf = Buffer()
			buf.writeBytes(bytes)
			val now = System.currentTimeMillis()
			val fs = p.addEmbeddedFile("picture-" + now + "-" + arr.size() + ".jpg", "image/jpeg", buf, now, now, false)
			arr.push(fs)
		}
		o.put(PICS, arr)
	}

	private fun copyPics(from: PDFAnnotation, to: PDFAnnotation) {
		val old = from.getObject().get(PICS)
		if (old != null && !old.isNull) to.getObject().put(PICS, old)
	}

	fun addPictures(page: Int, id: Int, pics: List<ByteArray>, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Add picture", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		addPics(a, pics)
		val o = readOne(a)?.obj
		if (o != null && o.isText) writeObj(pg, a, o) else { upd(a); id }
	}

	fun removePicture(page: Int, id: Int, index: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Remove picture", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = a.getObject()
		val old = o.get(PICS)
		if (old != null && !old.isNull) {
			val arr = pdf!!.newArray()
			for (k in 0 until old.size()) if (k != index) arr.push(old.get(k))
			if (arr.size() == 0) o.delete(PICS) else o.put(PICS, arr)
		}
		val ob = readOne(a)?.obj
		if (ob != null && ob.isText) writeObj(pg, a, ob) else { upd(a); id }
	}

	/** The pictures of a note (JPEG bytes), for showing them. */
	fun loadPictures(page: Int, id: Int, onDone: (List<ByteArray>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val out = ArrayList<ByteArray>()
			try {
				val pg = load(page).page as? PDFPage
				val a = pg?.let { findAnnot(it, id) }
				val arr = a?.getObject()?.get(PICS)
				var total = 0L
				if (arr != null && !arr.isNull) for (k in 0 until minOf(arr.size(), MAX_PICTURES_PER_NOTE)) {
					try {
						val bytes = pdf!!.loadEmbeddedFileContents(arr.get(k))?.asByteArray() ?: continue
						if (bytes.size > MAX_PICTURE_BYTES || total + bytes.size > MAX_PICTURES_TOTAL_BYTES) { log("picture in PDF too large, skipped"); continue }
						total += bytes.size; out.add(bytes)
					} catch (_: Throwable) { }
				}
			} catch (t: Throwable) { log("pictures failed: $t") }
			ui { onDone(out) }
		}
	}

	/* ----- text boxes, typewriter text, pictures, stamps ----- */

	private fun wantType(o: Obj) = if (o.isText) PDFAnnotation.TYPE_FREE_TEXT else PDFAnnotation.TYPE_STAMP

	fun addObj(page: Int, o: Obj, pics: List<ByteArray>, ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Add", onDone) { pg ->
		val a = pg.createAnnotation(wantType(o))
		addPics(a, pics)
		applyExtras(a, ex)
		writeObj(pg, a, o)
	}

	fun duplicateObj(page: Int, id: Int, o: Obj, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Duplicate", onDone) { pg ->
		val old = findAnnot(pg, id) ?: throw IllegalStateException("annotation not found")
		val a = pg.createAnnotation(wantType(o))
		copyPics(old, a); copyKeys(old, a)
		writeObj(pg, a, o)
	}

	fun updateObj(page: Int, id: Int, o: Obj, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
		writeObj(pg, a, o)
	}

	private fun fmt(f: Float) = String.format(java.util.Locale.US, "%.3f", f)

	/**
	 * Saves an object. Text objects become standard FreeText annotations (text box / typewriter,
	 * editable in Adobe) whose look is Indexium's own drawing; pictures and stamps become
	 * Stamp annotations. Returns the annotation's id (a new one if its type had to change).
	 */
	private fun writeObj(pg: PDFPage, a0: PDFAnnotation, o: Obj): Int {
		val p = pdf ?: throw IllegalStateException("not a PDF")
		var a = a0
		if (a.type != wantType(o)) {
			// e.g. an object saved by an older version with a different type: replace it.
			val n = pg.createAnnotation(wantType(o))
			copyPics(a, n)
			copyKeys(a, n)
			pg.deleteAnnotation(a)
			a = n
		}
		val po = a.getObject()
		o.pics = try { val x = po.get(PICS); if (x == null || x.isNull) 0 else x.size() } catch (_: Throwable) { 0 }
		if (o.isText || o.kind == Obj.STAMP) Art.fit(o)
		var picture: BufferedImage? = null
		if (o.kind == Obj.PICTURE) {
			val arr = po.get(PICS)
			if (arr != null && !arr.isNull && arr.size() > 0) {
				val bytes = p.loadEmbeddedFileContents(arr.get(0))?.asByteArray()
				if (bytes != null) picture = Pictures.decode(bytes)
			}
		}
		val (bm, r) = Art.render(o, picture, if (o.kind == Obj.PICTURE) 900f else 1000f)
		val png = Pictures.png(bm)
		val img = Image(png)
		try {
			if (o.isText) {
				a.setIntent(if (o.kind == Obj.TYPEWRITER) PDFAnnotation.IT_FREETEXT_TYPEWRITER else PDFAnnotation.IT_DEFAULT)
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				try { a.setDefaultAppearance("Helv", o.style.pt.toFloat(), Rgb.floats(o.style.color)) } catch (_: Throwable) { }
				writeText(a, o.text, o.style)
				// No setColourAlpha here: the appearance bitmap below already
				// carries the colour's alpha; CA would apply it a second time.
				a.setColor(Rgb.floats(o.color))
				try { a.setBorderWidth(if (o.kind == Obj.TYPEWRITER || o.design == Art.PLAIN_SRC) 0f else 0.9f) } catch (_: Throwable) { }
				// Where the text box sits inside the annotation (for apps that redraw it).
				val rd = p.newArray()
				rd.push(o.box.left - r.left); rd.push(o.box.top - r.top); rd.push(r.right - o.box.right); rd.push(r.bottom - o.box.bottom)
				po.put("RD", rd)
				po.put(Obj.KEY, o.json())
				stamp(a)
				upd(a)
				// Indexium's drawing as the annotation's look (set last, so MuPDF keeps it).
				val ref = p.addImage(img)
				val xo = p.newDictionary()
				xo.put("I", ref)
				val res = p.newDictionary()
				res.put("XObject", xo)
				val w = r.width(); val h = r.height()
				val buf = Buffer()
				buf.writeLine("q " + fmt(w) + " 0 0 " + fmt(h) + " 0 0 cm /I Do Q")
				// MuPDF's update() can change a FreeText's rectangle; put back the real one
				// before the look (which is set last, so MuPDF keeps both).
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				a.setAppearance(Rect(0f, 0f, w, h), res, buf)
			} else {
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				a.setContents(if (o.kind == Obj.STAMP) o.label else o.text)
				// As above: stamp image carries alpha, CA would double it.
				a.setColor(Rgb.floats(o.color))
				po.put(Obj.KEY, o.json())
				a.setStampImage(img)
				stamp(a)
				upd(a)
			}
		} finally {
			img.destroy()
		}
		return idOf(a)
	}

	/** A picture placed on the page: the full picture is kept inside, the page shows a small version. */
	fun addPicture(page: Int, x: Float, y: Float, jpeg: ByteArray, w: Int, h: Int, long: Float = 110f, label: String = "", ex: Extras? = null, design: Int = 0, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Picture", onDone) { pg ->
		val s = long / maxOf(w, h)
		// A plain-source picture (Art.PLAIN_SRC) gets a strip under the image for its source line.
		val strip = if (design == Art.PLAIN_SRC && label.isNotEmpty()) Art.CHIP_H + 2f else 0f
		val o = Obj(Obj.PICTURE, RectF(x, y, x + w * s, y + h * s + strip), color = if (label.isEmpty()) Rgb.BLACK else 0xFF2F6F6A.toInt(), design = design, label = label)
		val a = pg.createAnnotation(PDFAnnotation.TYPE_STAMP)
		addPics(a, listOf(jpeg))
		applyExtras(a, ex)
		writeObj(pg, a, o)
	}

	/** Moves a note, object, attachment or shape by (dx, dy) page points. A picture's text boxes move with it. */
	fun moveAnnot(page: Int, id: Int, dx: Float, dy: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Move", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val r0 = readOne(a)
		val o = r0?.obj
		var nid = id
		if (o != null) {
			if (o.locked) return@edit id
			o.box.offset(dx, dy)
			// The arrow travels with its box: elbow always, target unless pinned to text.
			if (o.hasTip && !o.arrowAnchored) { o.tipX += dx; o.tipY += dy }
			if (!o.elbowX.isNaN()) { o.elbowX += dx; o.elbowY += dy }
			nid = writeObj(pg, a, o)
			if (o.kind == Obj.PICTURE) for (x in pg.annotations ?: emptyArray()) {
				val xo = try { readOne(x)?.obj } catch (_: Throwable) { null } ?: continue
				if (xo.group == id) { xo.box.offset(dx, dy); xo.group = nid; writeObj(pg, x, xo) }
			}
		} else if (a.type == PDFAnnotation.TYPE_INK) {
			val il = a.inkList
			if (il != null) a.setInkList(il.filterNotNull().map { st -> st.map { Point(it.x + dx, it.y + dy) }.toTypedArray() }.toTypedArray())
			upd(a)
		} else if (a.type == PDFAnnotation.TYPE_LINE) {
			val l = a.line
			a.setLine(Point(l[0].x + dx, l[0].y + dy), Point(l[1].x + dx, l[1].y + dy))
			upd(a)
		} else {
			// A sticky note's arrow travels with it the same way (elbow always; target unless pinned).
			val ar = r0?.arrow
			if (ar != null) {
				if (!ar.ex.isNaN()) ar.ex += dx
				if (!ar.ey.isNaN()) ar.ey += dy
				if (!ar.anchored) { ar.tx += dx; ar.ty += dy }
				a.getObject().put(ArrowVal.KEY, ar.json())
			}
			val r = a.rect
			a.setRect(Rect(r.x0 + dx, r.y0 + dy, r.x1 + dx, r.y1 + dy))
			upd(a)
		}
		nid
	}

	/**
	 * Moves an annotation to another page, landing its reference corner at ([newX], [newY]) on that page:
	 * the annotation is recreated there (pictures, files, link and arrow carried over) and deleted here,
	 * in one undoable operation. Markup and attachments cannot cross pages.
	 */
	fun moveAnnotAcross(fromPage: Int, id: Int, toPage: Int, newX: Float, newY: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(fromPage, "Move to page", onDone) { pgFrom ->
		if (toPage == fromPage) throw IllegalStateException("same page")
		val pgTo = load(toPage).page as? PDFPage ?: throw IllegalStateException("no target page")
		val a = findAnnot(pgFrom, id) ?: throw IllegalStateException("note not found")
		val r0 = readOne(a) ?: throw IllegalStateException("note not found")
		fun refOf(an: Annot): RectF {
			an.obj?.let { return RectF(it.box) }
			if (an.ink.isNotEmpty()) {
				val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
				for (s in an.ink) for (k in 0 until s.size - 1 step 2) r.union(s[k], s[k + 1])
				if (r.left <= r.right) return r
			}
			return RectF(an.rect)
		}
		val ref = refOf(r0)
		val dx = newX - ref.left; val dy = newY - ref.top
		fun tr(x: Float, y: Float) = Point(x + dx, y + dy)
		val nid: Int
		val o = r0.obj
		if (o != null) {
			val no = o.copy()
			no.box.offset(dx, dy)
			if (no.hasTip && !no.arrowAnchored) { no.tipX += dx; no.tipY += dy }
			if (!no.elbowX.isNaN()) { no.elbowX += dx; no.elbowY += dy }
			val na = pgTo.createAnnotation(wantType(no))
			copyPics(a, na); copyKeys(a, na)
			nid = writeObj(pgTo, na, no)
		} else if (a.type == PDFAnnotation.TYPE_TEXT) {
			val na = pgTo.createAnnotation(PDFAnnotation.TYPE_TEXT)
			val r = a.rect
			val s = noteSize(a)
			val sz = if (s > 20) s.toFloat() else maxOf(r.y1 - r.y0, r.x1 - r.x0)
			na.setRect(Rect(newX, newY, newX + sz, newY + sz))
			try { na.setIcon(r0.icon) } catch (_: Throwable) { }
			setColourAlpha(na, r0.color)
			writeText(na, a.contents, r0.style)
			copyPics(a, na); copyKeys(a, na)
			if (s > 20) na.getObject().put(SIZE, s)
			stamp(na); upd(na); nid = idOf(na)
		} else if (a.type == PDFAnnotation.TYPE_INK) {
			val na = pgTo.createAnnotation(PDFAnnotation.TYPE_INK)
			for (st in r0.ink) na.addInkList(Array(st.size / 2) { k -> tr(st[k * 2], st[k * 2 + 1]) })
			setColourAlpha(na, r0.color)
			copyPics(a, na); copyKeys(a, na)
			stamp(na); upd(na); nid = idOf(na)
		} else if (a.type == PDFAnnotation.TYPE_LINE) {
			val l = r0.line ?: throw IllegalStateException("no line")
			val na = pgTo.createAnnotation(PDFAnnotation.TYPE_LINE)
			na.setLine(tr(l[0], l[1]), tr(l[2], l[3]))
			setColourAlpha(na, r0.color)
			copyKeys(a, na)
			stamp(na); upd(na); nid = idOf(na)
		} else if (a.type == PDFAnnotation.TYPE_SQUARE || a.type == PDFAnnotation.TYPE_CIRCLE) {
			val na = pgTo.createAnnotation(a.type)
			val r = a.rect
			na.setRect(Rect(newX, newY, newX + (r.x1 - r.x0), newY + (r.y1 - r.y0)))
			setColourAlpha(na, r0.color)
			copyKeys(a, na)
			stamp(na); upd(na); nid = idOf(na)
		} else throw IllegalStateException("this annotation cannot move to another page")
		pgFrom.deleteAnnotation(a)
		edited(toPage, pgTo)
		edited(fromPage, pgFrom)
		nid
	}

	/** Makes a pen stroke or shape fill [to] instead of [from] (page points). */
	fun resizeAnnot(page: Int, id: Int, from: RectF, to: RectF, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Resize", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
		val sx = if (from.width() > 0.1f) to.width() / from.width() else 1f
		val sy = if (from.height() > 0.1f) to.height() / from.height() else 1f
		fun pt(x: Float, y: Float) = Point(to.left + (x - from.left) * sx, to.top + (y - from.top) * sy)
		when (a.type) {
			PDFAnnotation.TYPE_INK -> {
				val il = a.inkList
				if (il != null) a.setInkList(il.filterNotNull().map { st -> st.map { pt(it.x, it.y) }.toTypedArray() }.toTypedArray())
			}
			PDFAnnotation.TYPE_LINE -> { val l = a.line; a.setLine(pt(l[0].x, l[0].y), pt(l[1].x, l[1].y)) }
			PDFAnnotation.TYPE_TEXT -> {
				val s = Math.round(maxOf(to.width(), to.height())).coerceIn(10, 72)
				if (s <= 20) a.getObject().delete(SIZE) else a.getObject().put(SIZE, s)
				a.setRect(Rect(to.left, to.top, to.left + s, to.top + s))
			}
			else -> { val r = a.rect; val p0 = pt(r.x0, r.y0); val p1 = pt(r.x1, r.y1); a.setRect(Rect(minOf(p0.x, p1.x), minOf(p0.y, p1.y), maxOf(p0.x, p1.x), maxOf(p0.y, p1.y))) }
		}
		upd(a)
		id
	}

	/* ----- what a note holds besides its text: files, a link, a note kind ----- */


	private fun noteSize(a: PDFAnnotation): Int = try { val v = a.getObject().get(SIZE); if (v == null || v.isNull) 0 else v.asInteger() } catch (_: Throwable) { 0 }

	/** Updates an annotation's look. A sticky note larger than the standard 20 pt gets Indexium's own drawing (MuPDF keeps icons at 20 pt), and so does every underline (MuPDF's rule is quad height/16 with no width setting). */
	private fun upd(a: PDFAnnotation) {
		val big = a.type == PDFAnnotation.TYPE_TEXT && noteSize(a) > 20
		val r0 = if (big) a.rect else null
		a.update()
		if (big && r0 != null) try { noteLook(a, r0) } catch (t: Throwable) { log("note icon failed: $t") }
		else if (a.type == PDFAnnotation.TYPE_UNDERLINE) try { underlineLook(a) } catch (t: Throwable) { log("underline look failed: $t") }
	}

	/* Underline rule drawn by Indexium itself. Defaults chosen by the user
	   2026-12-20: 1.41 pt thick, centred 2.00 pt below the baseline, at
	   10 pt text (quad ~11.6 pt). Thickness scales with the quad height
	   (floor 2/3 pt); the gap is absolute points below the estimated
	   baseline (baseline ~0.18 of the quad height above its bottom
	   edge), clamped to the bottom edge for small text. MuPDF/stock
	   drawing would be height/16 (~0.72 pt at 10 pt) — see
	   plans-and-demos/UNDERLINE_THICKNESS_PLAN.md in the workspace. */
	private val UNDERLINE_W_SCALE = 1.41f / 11.6f
	private val UNDERLINE_GAP_PT = 2.0f
	private val UNDERLINE_DESCENT = 0.18f

	/** Indexium's own underline appearance, set last so MuPDF keeps it (as in writeObj). */
	private fun underlineLook(a: PDFAnnotation) {
		val p = pdf ?: return
		val quads = try { a.quadPoints } catch (_: Throwable) { null } ?: return
		if (quads.isEmpty()) return
		val c = try { a.color } catch (_: Throwable) { null }
		if (c == null || c.size < 3) return
		val lines = ArrayList<FloatArray>()
		var x0 = Float.POSITIVE_INFINITY; var y0 = Float.POSITIVE_INFINITY
		var x1 = Float.NEGATIVE_INFINITY; var y1 = Float.NEGATIVE_INFINITY
		for (q in quads) {
			val h = Math.hypot((q.ul_x - q.ll_x).toDouble(), (q.ul_y - q.ll_y).toDouble()).toFloat()
			if (!(h > 0f)) continue
			val w = Math.max(h * UNDERLINE_W_SCALE, 2f / 3f)
			val f = ((h * UNDERLINE_DESCENT - UNDERLINE_GAP_PT) / h).coerceIn(0f, 0.3f)
			// Line centre, f of the way from the quad's bottom edge to its top edge.
			val ax = q.ll_x + (q.ul_x - q.ll_x) * f; val ay = q.ll_y + (q.ul_y - q.ll_y) * f
			val bx = q.lr_x + (q.ur_x - q.lr_x) * f; val by = q.lr_y + (q.ur_y - q.lr_y) * f
			lines.add(floatArrayOf(ax, ay, bx, by, w))
			val pad = w / 2f + 1f
			x0 = minOf(x0, q.ul_x, q.ur_x, q.ll_x, q.lr_x) - pad
			y0 = minOf(y0, q.ul_y, q.ur_y, q.ll_y, q.lr_y) - pad
			x1 = maxOf(x1, q.ul_x, q.ur_x, q.ll_x, q.lr_x) + pad
			y1 = maxOf(y1, q.ul_y, q.ur_y, q.ll_y, q.lr_y) + pad
		}
		if (lines.isEmpty()) return
		val bw = x1 - x0; val bh = y1 - y0
		if (!(bw > 0f) || !(bh > 0f)) return
		val buf = Buffer()
		buf.writeLine(fmt(c[0]) + " " + fmt(c[1]) + " " + fmt(c[2]) + " RG")
		for (ln in lines) {
			// Appearance space: origin at the box's corner, y up (as MuPDF writes it).
			buf.writeLine(fmt(ln[4]) + " w")
			buf.writeLine(fmt(ln[0] - x0) + " " + fmt(bh - (ln[1] - y0)) + " m")
			buf.writeLine(fmt(ln[2] - x0) + " " + fmt(bh - (ln[3] - y0)) + " l")
			buf.writeLine("S")
		}
		a.setRect(Rect(x0, y0, x1, y1))
		a.setAppearance(Rect(0f, 0f, bw, bh), p.newDictionary(), buf)
	}

	private fun noteLook(a: PDFAnnotation, r0: Rect) {
		val p = pdf ?: return
		val s = noteSize(a).toFloat()
		val c = try { a.color } catch (_: Throwable) { null }
		val rgb = if (c != null && c.size >= 3) Rgb.rgb((c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt()) else Rgb.YELLOW
		val icon = try { a.icon ?: "Note" } catch (_: Throwable) { "Note" }
		val png = Pictures.png(Art.noteIcon(icon, rgb, s))
		val img = Image(png)
		try {
			a.setRect(Rect(r0.x0, r0.y0, r0.x0 + s, r0.y0 + s))
			val ref = p.addImage(img)
			val xo = p.newDictionary(); xo.put("I", ref)
			val rd = p.newDictionary(); rd.put("XObject", xo)
			val buf = Buffer()
			buf.writeLine("q " + fmt(s) + " 0 0 " + fmt(s) + " 0 0 cm /I Do Q")
			a.setAppearance(Rect(0f, 0f, s, s), rd, buf)
		} finally { img.destroy() }
	}

	private fun embed(p: PDFDocument, f: File, maxMb: Int): PDFObject {
		if (f.length() > maxMb * 1024L * 1024) throw IOException(f.name + " is larger than $maxMb MB")
		val buf = Buffer()
		buf.writeBytes(f.readBytes())
		val mime = Files.probeContentType(f.toPath()) ?: "application/octet-stream"
		val now = System.currentTimeMillis()
		return p.addEmbeddedFile(f.name, mime, buf, now, now, true)
	}

	private fun applyExtras(a: PDFAnnotation, ex: Extras?) {
		if (ex == null || ex.empty) return
		val p = pdf ?: return
		val o = a.getObject()
		if (ex.setLink) { if (ex.link == null) o.delete(NoteLink.KEY) else o.put(NoteLink.KEY, ex.link.json()) }
		if (ex.cat != null) { if (ex.cat.isEmpty()) o.delete(CAT) else o.put(CAT, ascii(ex.cat)) }
		if (ex.setArrow) { val ar = ex.arrow; if (ar == null) o.delete(ArrowVal.KEY) else o.put(ArrowVal.KEY, ar.json()) }
		if (ex.size != null && a.type == PDFAnnotation.TYPE_TEXT) {
			val r = a.rect
			val s = ex.size.coerceIn(10, 72)
			if (s <= 20) o.delete(SIZE) else o.put(SIZE, s)
			a.setRect(Rect(r.x0, r.y0, r.x0 + s, r.y0 + s))
		}
		if (ex.removeFiles.isNotEmpty() || ex.files.isNotEmpty()) {
			val old = o.get(FILES)
			val arr = p.newArray()
			if (old != null && !old.isNull) for (k in 0 until old.size()) if (k !in ex.removeFiles) arr.push(old.get(k))
			for (f in ex.files) arr.push(embed(p, f, 40))
			if (arr.size() == 0) o.delete(FILES) else o.put(FILES, arr)
		}
	}

	/** Changes only the files, link or kind of a note. */
	fun setExtras(page: Int, id: Int, ex: Extras, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change note", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		applyExtras(a, ex)
		val o = readOne(a)?.obj
		if (o != null && o.isText) writeObj(pg, a, o) else { upd(a); id }
	}

	/** Sets (or, with null, removes) a note's arrow; a text box keeps its arrow in its own details. */
	fun setArrow(page: Int, id: Int, arrow: ArrowVal?, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Arrow", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = readOne(a)?.obj
		if (o != null) {
			if (arrow == null) o.arrowOn = false
			else {
				o.arrowOn = true; o.arrowMode = arrow.mode
				o.tipX = arrow.tx; o.tipY = arrow.ty
				o.elbowX = arrow.ex; o.elbowY = arrow.ey
				o.arrowAnchored = arrow.anchored
			}
			writeObj(pg, a, o)
		} else {
			val po = a.getObject()
			if (arrow == null) po.delete(ArrowVal.KEY) else po.put(ArrowVal.KEY, arrow.json())
			stamp(a); upd(a); id
		}
	}

	private fun copyKeys(from: PDFAnnotation, to: PDFAnnotation) {
		val f = from.getObject(); val t = to.getObject()
		for (k in arrayOf(FILES, NoteLink.KEY, CAT, ArrowVal.KEY)) { val v = f.get(k); if (v != null && !v.isNull) t.put(k, v) }
	}

	/** Reads a file kept inside a note. The caller decides where, and whether, to write it. */
	fun openNoteFile(page: Int, id: Int, index: Int, onDone: (String?, ByteArray?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			try {
				val pg = load(page).page as PDFPage
				val a = findAnnot(pg, id) ?: throw IOException("not found")
				val fs = a.getObject().get(FILES).get(index)
				val name = safeName(pdf!!.getFilespecParams(fs)?.filename, "file")
				val bytes = pdf!!.loadEmbeddedFileContents(fs)?.asByteArray() ?: throw IOException("the file is empty")
				if (bytes.size > MAX_EMBEDDED_BYTES) throw IOException("the file is too large (${bytes.size} bytes)")
				ui { onDone(name, bytes) }
			} catch (t: Throwable) {
				log("file failed: $t")
				ui { onDone(null, null) }
			}
		}
	}

	/* ----- what Indexium leaves out when drawing (the object being edited) ----- */

	@Volatile private var skipIds: Set<Int> = emptySet()

	/** Keeps the annotations being edited out of the drawing until the next call. */
	fun setDrawFilter(skip: Set<Int>, onDone: (Boolean) -> Unit) {
		bg(P_VISIBLE - 1) {
			val changed = skipIds != skip
			if (changed) {
				skipIds = skip
				for (l in loaded.values) { try { l.list?.destroy() } catch (_: Throwable) { }; l.list = null }
			}
			ui { if (changed) revision++; onDone(changed) }
		}
	}

	private fun filtered(p: Page): DisplayList? {
		val pg = p as? PDFPage ?: return null
		if (skipIds.isEmpty()) return null
		val dl = DisplayList(pg.bounds)
		val dev = DisplayListDevice(dl)
		val id = Matrix.Identity()
		try {
			pg.runPageContents(dev, id, null)
			for (a in pg.annotations ?: emptyArray()) {
				try {
					if (a.type == PDFAnnotation.TYPE_POPUP || (a.flags and (PDFAnnotation.IS_HIDDEN or PDFAnnotation.IS_NO_VIEW)) != 0) continue
					if (idOf(a) in skipIds) continue
					a.run(dev, id, null)
				} catch (_: Throwable) { }
			}
			pg.runPageWidgets(dev, id, null)
			dev.close()
		} finally { dev.destroy() }
		return dl
	}

	/* ----- pen, shapes, eraser ----- */

	fun addInk(page: Int, stroke: FloatArray, rgb: Int, width: Float, opacity: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Pen", onDone) { pg ->
		val a = pg.createAnnotation(PDFAnnotation.TYPE_INK)
		val pts = Array(stroke.size / 2) { Point(stroke[it * 2], stroke[it * 2 + 1]) }
		a.addInkList(pts)
		a.setColor(Rgb.floats(rgb))
		a.setBorderWidth(width)
		// The caller's base opacity (pen 1, freehand highlighter 0.35) scaled by
		// the picked colour's own alpha from the opacity slider.
		val eff = opacity * alphaOf(rgb)
		if (eff < 1f) a.setOpacity(eff)
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Shapes: 0 rectangle, 1 oval, 2 line, 3 arrow; from (x0, y0) to (x1, y1). */
	fun addShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, rgb: Int, width: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Shape", onDone) { pg ->
		val a: PDFAnnotation
		if (kind <= 1) {
			a = pg.createAnnotation(if (kind == 0) PDFAnnotation.TYPE_SQUARE else PDFAnnotation.TYPE_CIRCLE)
			a.setRect(Rect(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)))
		} else {
			a = pg.createAnnotation(PDFAnnotation.TYPE_LINE)
			a.setLine(Point(x0, y0), Point(x1, y1))
			if (kind == 3) a.setLineEndingStyles(PDFAnnotation.LINE_ENDING_NONE, PDFAnnotation.LINE_ENDING_CLOSED_ARROW)
		}
		setColourAlpha(a, rgb)
		a.setBorderWidth(width)
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Partial eraser: removes the parts of pen strokes within [radius] of the eraser's path; strokes split where cut. */
	fun eraseInk(page: Int, path: FloatArray, radius: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Erase", onDone) { pg ->
		val r2 = radius * radius
		/** Whether the point is under the eraser's path, the straight parts between its points included. */
		fun near(x: Float, y: Float): Boolean {
			var k = 0
			while (k + 1 < path.size) {
				val ax = path[maxOf(0, k - 2)]; val ay = path[maxOf(1, k - 1)]
				val vx = path[k] - ax; val vy = path[k + 1] - ay
				val l = vx * vx + vy * vy
				val t = if (l == 0f) 0f else (((x - ax) * vx + (y - ay) * vy) / l).coerceIn(0f, 1f)
				val dx = x - ax - vx * t; val dy = y - ay - vy * t
				if (dx * dx + dy * dy <= r2) return true
				k += 2
			}
			return false
		}
		/** A quick stroke has points far apart: adds some between, so its middle can be rubbed out too. */
		fun dense(s: Array<Point>): List<Point> {
			val out = ArrayList<Point>()
			for (pt in s) {
				val a = out.lastOrNull()
				if (a != null) {
					val n = (Math.hypot((pt.x - a.x).toDouble(), (pt.y - a.y).toDouble()) / (radius / 2)).toInt()
					for (j in 1 until n) out.add(Point(a.x + (pt.x - a.x) * j / n, a.y + (pt.y - a.y) * j / n))
				}
				out.add(pt)
			}
			return out
		}
		var any = false
		for (a in pg.annotations ?: emptyArray()) {
			if (a.type != PDFAnnotation.TYPE_INK) continue
			val strokes = a.inkList ?: continue
			var changed = false
			val keep = ArrayList<Array<Point>>()
			for (s in strokes) {
				if (s == null) continue
				val points = dense(s)
				if (points.none { near(it.x, it.y) }) { keep.add(s); continue }
				var run = ArrayList<Point>()
				for (pt in points) {
					if (near(pt.x, pt.y)) { changed = true; if (run.size >= 2) keep.add(run.toTypedArray()); run = ArrayList() }
					else run.add(pt)
				}
				if (run.size >= 2) keep.add(run.toTypedArray())
			}
			if (!changed) continue
			any = true
			if (keep.isEmpty()) pg.deleteAnnotation(a)
			else { a.setInkList(keep.toTypedArray()); upd(a) }
		}
		if (any) 0 else UNCHANGED
	}

	/* ----- attachments (paperclip) ----- */

	fun addAttachment(page: Int, x: Float, y: Float, file: File, rgb: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Attach file", onDone) { pg ->
		val p = pdf ?: throw IllegalStateException("not a PDF")
		val fs = embed(p, file, 80)
		val a = pg.createAnnotation(PDFAnnotation.TYPE_FILE_ATTACHMENT)
		a.setRect(Rect(x, y, x + 14f, y + 20f))
		try { a.setIcon("Paperclip") } catch (_: Throwable) { }
		a.setFilespec(fs)
		a.setContents(file.name)
		setColourAlpha(a, rgb)
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Reads an attached file. */
	fun openAttachment(page: Int, id: Int, onDone: (String?, ByteArray?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			try {
				val pg = load(page).page as PDFPage
				val a = findAnnot(pg, id) ?: throw IOException("not found")
				val fs = a.filespec
				val name = safeName(pdf!!.getFilespecParams(fs)?.filename, "attachment")
				val bytes = pdf!!.loadEmbeddedFileContents(fs)?.asByteArray() ?: throw IOException("the file is empty")
				if (bytes.size > MAX_EMBEDDED_BYTES) throw IOException("the file is too large (${bytes.size} bytes)")
				ui { onDone(name, bytes) }
			} catch (t: Throwable) {
				log("attachment failed: $t")
				ui { onDone(null, null) }
			}
		}
	}

	/* ----- forms ----- */

	fun widgets(page: Int, onDone: (List<Widget>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val out = ArrayList<Widget>()
			try {
				val pg = load(page).page as? PDFPage
				val ws = pg?.widgets
				if (ws != null) for (w in ws) try {
					val b = w.bounds
					val opts = if (w.isChoice) (w.options ?: emptyArray()) else emptyArray()
					out.add(Widget(idOf(w), w.fieldType, RectF(b.x0, b.y0, b.x1, b.y1), w.value ?: "", opts, w.isReadOnly, w.isText && w.isMultiline, w.name ?: ""))
				} catch (_: Throwable) { }
			} catch (t: Throwable) { log("form fields failed on page " + (page + 1) + ": $t") }
			ui { onDone(out) }
		}
	}

	/** Fills a form field: a text or choice value, or toggles a check box / radio button. */
	fun setWidget(page: Int, id: Int, value: String?, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Fill in", onDone) { pg ->
		val w = pg.widgets?.firstOrNull { idOf(it) == id } ?: throw IllegalStateException("field not found")
		when {
			w.isCheckbox || w.isRadioButton -> w.toggle()
			w.isChoice -> w.setChoiceValue(value ?: "")
			else -> w.setTextValue(value ?: "")
		}
		w.update()
		0
	}

	/* ---------- undo / redo ---------- */

	fun undo(redo: Boolean, onDone: (Boolean) -> Unit) {
		if (closed) { onDone(false); return }
		mutationCount.incrementAndGet()
		bg(P_VISIBLE) {
			val p = pdf
			if (p == null) { ui.execute { try { if (!closed) onDone(false) } finally { mutationCount.decrementAndGet() } }; return@bg }
			var ok = false
			try {
				if (if (redo) p.canRedo() else p.canUndo()) {
					if (redo) p.redo() else p.undo()
					ok = true
					// Pages may have changed anywhere: load them again.
					dropPages()
					resized()
				}
			} catch (t: Throwable) { log("undo failed: $t") }
			val d = copied || try { p.hasUnsavedChanges() } catch (_: Throwable) { true }
			ui.execute { try { if (!closed) { if (ok) { dirty = d; revision++ }; onDone(ok) } } finally { mutationCount.decrementAndGet() } }
		}
	}

	/* ---------- adding and removing pages ---------- */

	/** Changes which pages there are. [onDone] gets what went wrong, or null; the sizes are already updated then. */
	private fun editPages(name: String, onDone: (String?) -> Unit, body: (PDFDocument) -> Unit) {
		if (closed) return
		mutationCount.incrementAndGet()
		bg(P_VISIBLE) {
			val error = try {
				val p = pdf ?: throw IOException("No PDF is open")
				op(name) { body(p) }
				arranged = true
				dropPages()
				resized()
				ui { dirty = true; revision++ }
				null
			} catch (t: Throwable) {
				log("$name failed: $t")
				t.message ?: t.toString()
			}
			ui.execute { try { if (!closed) onDone(error) } finally { mutationCount.decrementAndGet() } }
		}
	}

	/** Adds a sheet of notebook paper after page [after], as large as that page (-1: before the first). */
	fun addPage(after: Int, paper: Int, onDone: (String?) -> Unit) = editPages("Add page", onDone) { p ->
		val b = load(after.coerceIn(0, p.countPages() - 1)).page.bounds
		p.insertPage(after + 1, Notebooks.newPage(p, paper, b.x1 - b.x0, b.y1 - b.y0))
	}

	/** Keeps only the pages in [order], in that order. */
	fun arrangePages(order: List<Int>, onDone: (String?) -> Unit) = editPages("Arrange pages", onDone) { p ->
		if (order.isEmpty()) throw IOException("A notebook keeps at least one page")
		p.rearrangePages(order.toIntArray())
	}

	/** Copies [pages] of another PDF, with their notes, in front of page [at]. */
	fun insertPages(at: Int, from: File, pages: List<Int>, onDone: (String?) -> Unit) = editPages("Add pages", onDone) {
		PageOps.graftFrom(from, pages, it, at.coerceIn(0, it.countPages()))
	}

	/** Pages were added, removed or moved, so an undo can change their sizes too. */
	private var arranged = false

	/** Worker thread: tells the UI thread about new page sizes when the pages have changed. */
	private fun resized() {
		val d = doc ?: return
		val n = d.countPages()
		if (n == shownPages && !arranged) return
		shownPages = n
		val w = FloatArray(n)
		val h = FloatArray(n)
		for (i in 0 until n) {
			val pg = d.loadPage(i)
			try { pg.bounds.let { w[i] = it.x1 - it.x0; h[i] = it.y1 - it.y0 } } finally { pg.destroy() }
		}
		ui { pageCount = n; widths = w; heights = h }
	}

	fun notesOnPage(page: Int, onDone: (Int) -> Unit) {
		bg(P_BACKGROUND) {
			val p = pdf ?: return@bg
			val c = try { notesOn(p, page) } catch (_: Throwable) { 0 }
			ui { onDone(c) }
		}
	}

	/* ---------- all notes, for the Notes panel ---------- */

	class NoteItem(val page: Int, val annot: Annot, val quote: String)

	/** Every note in the PDF, page by page ([onPage] for each page with notes, then [onDone]). */
	fun allNotes(onPage: (Int, List<NoteItem>) -> Unit, onDone: () -> Unit): SearchToken {
		val tok = SearchToken()
		bg(P_SEARCH) {
			val d = doc ?: return@bg
			val p = pdf
			if (p == null) { ui { onDone() }; return@bg }
			val n = d.countPages()
			val withNotes = ArrayList<Int>()
			for (i in 0 until n) { if (tok.stopped) return@bg; try { if (notesOn(p, i) > 0) withNotes.add(i) } catch (_: Throwable) { } }
			if (withNotes.isEmpty()) { ui { onDone() }; return@bg }
			for ((k, i) in withNotes.withIndex()) {
				val last = k == withNotes.size - 1
				bg(P_SEARCH) {
					if (tok.stopped) return@bg
					val items = ArrayList<NoteItem>()
					try {
						val list = readAnnots(i).filter { !it.hidden }
						val tp = if (list.any { it.isMarkup }) try { readText(i) } catch (_: Throwable) { null } else null
						for (an in list) {
							val quote = if (an.isMarkup && tp != null) textUnder(tp, an.quads) else ""
							items.add(NoteItem(i, an, quote))
						}
					} catch (t: Throwable) { log("notes list failed on page " + (i + 1) + ": $t") }
					ui { if (!tok.stopped) { if (items.isNotEmpty()) onPage(i, items); if (last) onDone() } }
				}
			}
		}
		return tok
	}

	private fun textUnder(tp: TextPage, quads: List<FloatArray>): String {
		var a = -1
		var b = -1
		for (i in 0 until tp.size) {
			val x = tp.cx(i); val y = tp.cy(i)
			if (quads.any { q -> x >= minOf(q[0], q[4]) && x <= maxOf(q[2], q[6]) && y >= minOf(q[1], q[3]) && y <= maxOf(q[5], q[7]) }) {
				if (a < 0) a = i
				b = i
			}
		}
		return if (a >= 0) tp.text(a, b).trim() else ""
	}

	/* ---------- saving into the original file ---------- */

	/** Size and time of a file, to notice when another program has changed it. */
	private data class Seen(val size: Long, val modified: Long) {
		companion object {
			fun of(f: File) = if (f.exists()) Seen(f.length(), Files.getLastModifiedTime(f.toPath()).toMillis()) else null
		}
	}

	/**
	 * Writes the changes into the PDF itself. Normally MuPDF adds only the changes to the end of the
	 * file, so even a 500 MB PDF saves quickly. When that can't be done, the whole PDF goes to a new
	 * file beside it, is checked, and then replaces the original in one step.
	 * [onDone] gets null when all went well, or what went wrong.
	 */
	fun save(onDone: (String?) -> Unit) {
		bg(P_PREFETCH) {
			val p = doc
			val f = file
			if (p == null || f == null) { ui { onDone("No PDF is open") }; return@bg }
			if (!writeFailed && !copied && !p.hasUnsavedChanges()) { ui { dirty = false; onDone(null) }; return@bg }
			val error = try {
				// Adding to the end of a file that is no longer the one we read would ruin it.
				if (Seen.of(f) != seen) throw IOException("The file was changed or removed by another program. Use Save as to keep your changes.")
				if (writeFailed || copied || !p.canBeSavedIncrementally() || !appendTo(p, f)) fullSave(p, f)
				null
			} catch (t: Throwable) {
				log("save failed: $t")
				t.message ?: t.toString()
			}
			writeFailed = error != null
			ui { dirty = error != null; onDone(error) }
		}
	}

	/** The quick save. On failure the file is cut back to what it was. */
	private fun appendTo(p: PDFDocument, f: File): Boolean {
		val before = f.length()
		return try {
			java.io.RandomAccessFile(f, "rw").use { raf ->
				p.save(GrowingFile(raf), "incremental")
				raf.fd.sync()
			}
			seen = Seen.of(f)
			log("saved by adding ${f.length() - before} bytes")
			true
		} catch (t: Throwable) {
			log("quick save failed: $t")
			if (f.exists() && f.length() > before) java.io.RandomAccessFile(f, "rw").use { it.setLength(before) }
			false
		}
	}

	private fun fullSave(p: PDFDocument, f: File) {
		// Beside the original, so the last step is a rename and never a half-written file.
		val tmp = File.createTempFile("." + f.name.take(32) + "-", ".pdf", f.parentFile)
		try {
			p.save(tmp.path, "garbage=1,compress=yes")
			val fresh = reopen(tmp)
			try {
				if (fresh.countPages() != p.countPages()) throw IOException("The new file did not come out right, so the old one was kept")
				java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
				replace(tmp, f)
			} catch (t: Throwable) {
				fresh.destroy()
				throw t
			}
			copied = false
			// The new document keeps reading the same file after the rename.
			dropPages()
			p.destroy()
			doc = fresh
			try { fresh.enableJournal() } catch (_: Throwable) { }
			seen = Seen.of(f)
			log("saved by writing the whole file again")
		} finally { tmp.delete() }
	}

	private fun reopen(f: File): PDFDocument {
		val d = Document.openDocument(f.path) as? PDFDocument ?: throw IOException("The new file could not be read")
		if (d.needsPassword() && !d.authenticatePassword(password ?: "")) {
			d.destroy()
			throw IOException("The new file could not be unlocked")
		}
		return d
	}

	/** Writes everything, with the changes, to another file. The open document stays where it is. */
	fun saveCopy(out: File, onDone: (String?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val p = doc
			val error = try {
				if (p == null) throw IOException("No PDF is open")
				if (out.canonicalFile == file) throw IOException("Choose another name: that is the file you have open")
				if (try { p.hasUnsavedChanges() } catch (_: Throwable) { true }) copied = true
				PageOps.writeSafely(out) { tmp -> p.save(tmp.path, "compress=yes") }
				null
			} catch (t: Throwable) { t.message ?: t.toString() }
			ui { onDone(error) }
		}
	}

	/** Writes everything to another file with the pages in [order]. The open document stays as it is. */
	fun saveArranged(order: List<Int>, out: File, onDone: (String?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val error = try {
				val p = pdf ?: throw IOException("No PDF is open")
				if (out.canonicalFile == file) throw IOException("Choose another name: that is the file you have open")
				if (order.isEmpty()) throw IOException("A PDF needs at least one page")
				if (try { p.hasUnsavedChanges() } catch (_: Throwable) { true }) copied = true
				PageOps.writeSafely(out) { tmp ->
					// A whole copy first: moving its pages keeps the contents list and links, which copying single pages would lose.
					p.save(tmp.path, "compress=yes")
					PageOps.arrange(tmp, order) || run { PageOps.copyPages(p, order, tmp); true }
				}
				null
			} catch (t: Throwable) { log("saving a rearranged copy failed: $t"); t.message ?: t.toString() }
			ui { onDone(error) }
		}
	}

	/** Copies [pages] of the open document, with their notes, to a new file. */
	fun exportPages(pages: List<Int>, out: File, onDone: (String?) -> Unit) {
		bg(P_PREFETCH) {
			val error = try {
				if (out.canonicalFile == file) throw IOException("Choose another name: that is the file you have open")
				PageOps.copyPages(doc ?: throw IOException("No PDF is open"), pages, out)
				null
			} catch (t: Throwable) { t.message ?: t.toString() }
			ui { onDone(error) }
		}
	}

	private fun dropPages() {
		loaded.values.forEach(::free)
		loaded.clear()
	}

	/* ---------- close ---------- */

	private inner class QuitJob : Job(-100) {
		override fun run() {
			loaded.values.forEach(::free)
			loaded.clear()
			doc?.destroy()
			doc = null
		}
	}

	fun close() {
		if (closed) return
		closed = true
		queue.add(QuitJob())
	}

	/** Waits for the worker to finish after [close]. */
	fun awaitClosed(millis: Long): Boolean { thread.join(millis); return !thread.isAlive }
}
