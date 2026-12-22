package com.indexium.reader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Magnifier
import android.widget.OverScroller

/**
 * The pages. Three layouts: Scroll (continuous, pages fit the width), Single page and Two pages
 * (swipe sideways, one screen at a time). Optional crop margins. Pinch or double-tap to zoom.
 *
 * Only what is on screen is drawn: a small preview first, then the page at screen size, and when
 * zoomed in and still, a sharp picture of just the visible part.
 *
 * Touch: long-press text to select it (handles + magnifier); tap a note, highlight or pen stroke
 * to select it; drag a selected note to move it. Tools: highlighter (drag over
 * text), pen, eraser, and placing a note.
 *
 * Tabs: [park] keeps the pictures of the visible pages for a quick return, [show] puts a document on screen.
 */
class PageScrollView(ctx: Context) : View(ctx) {

	interface Listener {
		fun onPageChanged(page: Int)
		fun onTap()
		fun onUserScroll()
		fun onFirstPageShown()
		fun onLink(link: PdfEngine.PLink)
		/** The text selection or the selected note changed or moved (or went away). */
		fun onSelectionChanged()
		fun onHighlighterDone(page: Int, quads: List<FloatArray>)
		/** A finished pen stroke; [byFinger] is true when a finger (not stylus/mouse) drew it.
		 *  [widthScale] is the stylus pressure/tilt factor (1 for finger/mouse/highlighter). */
		fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean, byFinger: Boolean, widthScale: Float)
		fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float)
		fun onErase(page: Int, ids: List<Int>)
		fun onErasePartial(page: Int, path: FloatArray, radius: Float)
		fun onOpenPicture(page: Int, an: PdfEngine.Annot)
		fun onWidget(page: Int, w: PdfEngine.Widget)
		fun onPlaceNote(page: Int, x: Float, y: Float)
		fun onLongPressEmpty(page: Int, x: Float, y: Float)
		fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float)
		/** An annotation dropped on another (visible) page at page point (newX, newY) there. */
		fun onMoveAnnotAcross(fromPage: Int, id: Int, toPage: Int, newX: Float, newY: Float)
		fun onObjChange(page: Int, id: Int, o: Obj)
		/** An arrow's elbow or target was dragged to a new place. */
		fun onArrowChange(page: Int, id: Int, arrow: PdfEngine.ArrowVal)
		/** Placing something (text box…): a tap at (x0, y0), or a drag from (x0, y0) to (x1, y1). */
		fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean)
		/** A pen stroke or shape was made larger or smaller. */
		fun onResize(page: Int, id: Int, from: RectF, to: RectF)
		/** A tap on a text box that is already selected: write in it. */
		fun onEditSelected()
		/** Barrel-button tap while hovering (tip never landed): toggle pen/eraser. */
		fun onStylusButtonTap()
	}

	enum class Tool { NONE, HIGHLIGHTER, PEN, HPEN, SHAPE, ERASER, NOTE, PLACE, SELECT }

	/** What a tab keeps while another tab is on screen. */
	class Parked(
		val page: Int, val frac: Float, val zoom: Float, val offX: Float,
		val thumbs: Map<Int, Bitmap>, val fulls: Map<Int, Bitmap>
	)

	class Sel(val page: Int, val a: Int, val b: Int)

	var listener: Listener? = null

	/** Where this view sits on the reader screen (added to the screen places it reports). */
	var screenDx = 0f
	var screenDy = 0f
	/** A finger went down on this view (the reader makes it the active one). */
	var onTouchStart: (() -> Unit)? = null
	var onBlankTap: ((Int, Float, Float) -> Boolean)? = null
	/**
	 * Notebook only: taps on notes/pictures/text only select them (no popover/viewer/editor;
	 * opening is via the selection bar only), and blank-area typing starts on a
	 * double-tap — a single tap never hijacks focus/scroll taps or pops the keyboard.
	 */
	var notebookSelectFirstTap = false
	var readOnly = false
	/** Places taken into a notebook: small corner marks; a tap on one calls [onMarkTap] with its index. */
	var marks: List<Pair<Int, RectF>> = emptyList()
		set(v) { field = v; invalidate() }
	var onMarkTap: ((Int) -> Unit)? = null
	/** A tap on the "↩ Book · p.42" label of a piece in a notebook. */
	var onBackChip: ((Int, PdfEngine.Annot) -> Unit)? = null
	var engine: PdfEngine? = null
		private set

	/* ---------- layout ---------- */

	var layoutMode = Store.SCROLL
		private set
	var crop = false
		private set
	private var evenCrop = false
	private var cropSelection: Set<Int>? = null
	private var oddManual = ""
	private var evenManual = ""
	private var n = 0
	/** Each page's box on the "base" plane (pixels at zoom 1): l, t, r, b. */
	private var pr = FloatArray(0)
	/** Base pixels per page point, for each page. */
	private var ps = FloatArray(0)
	/** The part of each page shown (page points): l, t, r, b. The whole page unless margins are cropped. */
	private var cr = FloatArray(0)
	private var contentW = 0f
	private var contentH = 0f
	private var laidW = 0
	private var laidH = 0
	private val gap = Ui.dpf(ctx, 6f)

	var zoom = 1f
		private set
	private var offX = 0f
	private var offY = 0f
	private var currentPage = -1
	private var pendingPage = -1
	private var pendingFrac = 0f

	private val paged: Boolean get() = layoutMode != Store.SCROLL

	/* ---------- pictures ---------- */

	private class Patch(val bm: Bitmap, val zoom: Float, val base: RectF)

	private val thumbs = BitmapLru(36)
	private val warmed = BitmapLru(100, 5L * 1024 * 1024)
	private var warmSeen = BooleanArray(0)
	private var warmCursor = 0
	private var warmEnabled = true
	private val fulls = BitmapLru(6)
	private val patches = HashMap<Int, Patch>()
	private val jobs = HashMap<String, PdfEngine.RenderJob>()
	private val staleT = HashSet<Int>()
	private val staleF = HashSet<Int>()
	private val staleP = HashSet<Int>()
	private var firstShown = false

	/* Per page: links, notes, text. */
	private val links = HashMap<Int, List<PdfEngine.PLink>>()
	private val linkAsked = HashSet<Int>()
	private val annots = HashMap<Int, List<PdfEngine.Annot>>()
	private val annotAsked = HashSet<Int>()
	private val widgets = HashMap<Int, List<PdfEngine.Widget>>()
	private val texts = HashMap<Int, PdfEngine.TextPage>()
	private val textAsked = HashSet<Int>()

	private var hitPage = -1
	private var hitQuads: List<FloatArray> = emptyList()

	/* ---------- selection and tools ---------- */

	var selection: Sel? = null
		private set
	var selectedAnnot: Pair<Int, PdfEngine.Annot>? = null
		private set

	var tool = Tool.NONE
		private set
	private var toolColour = Color.YELLOW
	private var penWidth = 1.5f
	/** Shape tool: 0 rectangle, 1 oval, 2 line, 3 arrow. */
	var shapeKind = 0
	/** Eraser: rub out only the touched part of strokes (true) or whole strokes (false). */
	var eraserPartial = false
	private var shape0x = 0f
	private var shape0y = 0f
	private var shape1x = 0f
	private var shape1y = 0f
	private val erasePath = ArrayList<Float>()
	/** The object being dragged, as a picture cut from the screen, for moving it live. */
	private var dragShot: Bitmap? = null
	private var dragShotRect = RectF()
	/** After a drop: the object keeps showing in its new place until the page has been drawn again. */
	private var ghostPage = -1
	private var ghostCover = RectF()
	private var ghostDest = RectF()
	private var ghostShot: Bitmap? = null
	private var ghostObj: Obj? = null
	private var ghostArmed = false
	private val ghostTimeout = Runnable { clearGhost(); invalidate() }

	private var dragging = 0 // 1/2 text handles, 3 highlighter, 4 pen, 5 eraser, 6 move, 8 width, 9 picture corner, 10 shape, 11 resize, 12 place, 15/16 arrow elbow/target, 17 highlighter direction pending
	/** What Tool.PLACE places ("textbox"…), for the feedback while dragging. */
	var placeKind = ""
	/** Called after each frame (the reader moves the text editor that sits on the page). */
	var onFrame: (() -> Unit)? = null
	/** Draw the text of [editPreview] too (after Done, until the page shows the saved object). */
	var previewText = false
	private var previewArmed = false
	private val previewTimeout = Runnable { editPreview = null; previewText = false; previewArmed = false }
	/** An object being written on the page: its frame is drawn here (the text is the editor over it). */
	var editPreview: Pair<Int, Obj>? = null
		set(v) { field = v; invalidate() }
	private var resizeFrom = RectF()
	private var resizeTo = RectF()
	private var dragAnchor = -1
	private var longPressDrag = false
	private var magnifier: Magnifier? = null
	private var stroke = ArrayList<Float>()
	private var strokePage = -1
	/** The stroke being drawn came from a finger (not stylus/mouse): on touch‑only
	 *  devices a scroll‑like finger drag is recognised from this at lift. */
	private var strokeByFinger = false
	/* Live pen preview, Samsung Notes-style: every batched sample is consumed,
	   [livePath] is extended incrementally (midpoint quadratics, screen coords),
	   and only the tail strip is invalidated per frame. [stroke] above still
	   holds the accepted raw page points saved on lift (fixed PDF border width). */
	private val livePath = Path()
	/** Screen position of the last accepted sample (the next quadratic's control point). */
	private var liveAccX = 0f
	private var liveAccY = 0f
	/** Screen position where [livePath] currently ends (midpoint of the last two accepted samples). */
	private var liveMidX = 0f
	private var liveMidY = 0f
	/** Latest sample position, accepted or not: the drawn tail always reaches the tip. */
	private var liveTipX = 0f
	private var liveTipY = 0f
	/** View geometry [livePath] was built under; rebuilt from [stroke] if it changes mid-stroke. */
	private var liveOffX = 0f
	private var liveOffY = 0f
	private var liveZoom = 1f
	/** The tail strip to redraw after the latest samples (old tail ∪ new tail, expanded). */
	private val strokeDirty = RectF()
	private val erasing = LinkedHashSet<Int>()
	private var erasePage = -1
	private var eraseX = 0f
	private var eraseY = 0f
	private var lastUpX = 0f
	private var lastUpY = 0f
	private var downX = 0f
	private var downY = 0f
	private var moveDx = 0f
	private var moveDy = 0f
	private var editObj: Obj? = null
	/** The arrow being dragged by its elbow (15) or target (16), drawn live until saved. */
	private var editArrow: PdfEngine.ArrowVal? = null
	/** Where on the annotation the finger grabbed it (page points past its reference corner), for cross-page drops. */
	private var grabOffX = 0f
	private var grabOffY = 0f
	/** The annotation currently excluded from the page drawing while dragged (no static shadow behind it). */
	private var dragFilterId = 0

	private fun beginDragFilter(id: Int) {
		if (id == 0 || dragFilterId == id) return
		dragFilterId = id
		engine?.setDrawFilter(0, setOf(id)) { redrawAll() }
	}

	private fun endDragFilter() {
		if (dragFilterId == 0) return
		dragFilterId = 0
		engine?.setDrawFilter(0, emptySet()) { redrawAll() }
	}
	private var multiTouch = false
	/** This finger sequence navigates even though a drawing tool is active: a stylus
	 *  has been seen on this device ([Store.stylusSeen], shared by both panes and
	 *  kept across launches), so only the stylus draws and fingers scroll. */
	private var fingerNav = false
	/* Palm rejection (on top of [fingerNav]): the pointer that owns the current
	   sequence and its tool type; finger pointers that land while a stylus is
	   down — or are already down when the stylus lands — are palm touches and
	   are ignored (no stroke cancel, no navigation) until they lift. */
	private var downPointerId = -1
	private var downToolType = MotionEvent.TOOL_TYPE_UNKNOWN
	private val rejectedPointers = HashSet<Int>()

	private fun isStylusTool(tt: Int) = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
	/* Barrel button, Samsung Notes-style: hold while writing = temporary eraser
	   (press/release mid-stroke switches segments), tap while hovering toggles
	   pen/eraser via the listener. [buttonErasing] marks an erase segment that
	   the button started, so releasing it returns to the pen. */
	private var buttonHeld = false
	private var buttonErasing = false
	private var hoverX = 0f
	private var hoverY = 0f
	private var hoverEraserShown = false
	private var hoverCursorShown = false
	private var hoverPage = -1
	private var hoverButtonHeld = false
	private var hoverTapCandidate = false
	/* Pressure/tilt: running means over accepted stylus points, smoothed into
	   [liveScaleSmooth]. The preview draws at that scale and the saved stroke
	   width is scaled by it too, so preview and PDF ink always match (the PDF
	   border width itself stays fixed per stroke). */
	private var pressureSum = 0f
	private var tiltSum = 0f
	private var pressureCount = 0
	private var liveScaleSmooth = 1f
	/** One-finger scroll with a tool active: 0 undecided, 1 horizontal, 2 vertical. */
	private var axisLock = 0
	/** Highlighter finger-down waiting for its direction: horizontal highlights, vertical scrolls. */
	private var hlPendPage = -1
	private var hlPendChar = -1
	private var lastFocusX = 0f
	private var lastFocusY = 0f
	/** The current one-finger sequence started an annotation; suppress navigation until a second finger arrives. */
	private var annotationGesture = false
	/** Annotation taps are handled by ownUp(), not by the navigation tap recognizer. */
	private var suppressGestureTap = false

	/** Set while the page slider is dragged: only previews are drawn. */
	var fastMode = false
		set(v) { field = v; if (!v) schedule() }

	private val bmPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
	private val paperPaint = Paint()

	/** The paper colour currently shown (Day/Sepia/Night/Black): the ground on-page text is read against. */
	val paperColor: Int get() = paperPaint.color
	private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66F2B33D }
	private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Ui.ACCENT and 0x00FFFFFF) or 0x40000000 }
	private val toolPaint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
	private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
	private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
	private val eraserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55D7263D; style = Paint.Style.FILL }
	private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = Ui.ACCENT
		style = Paint.Style.STROKE
		strokeWidth = Ui.dpf(ctx, 1.5f)
		pathEffect = DashPathEffect(floatArrayOf(Ui.dpf(ctx, 4f), Ui.dpf(ctx, 3f)), 0f)
	}
	private var groundColor = Ui.GROUND
	private val coverPaint = Paint().apply { color = 0xB0FFFFFF.toInt() }
	private val eraseTrail = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40D7263D; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; strokeWidth = Ui.dpf(ctx, 28f) }
	private val handleR = Ui.dpf(ctx, 10f)
	private var hideOverlays = false

	private val scroller = OverScroller(ctx, DecelerateInterpolator())
	private var scaling = false
	private var settled = true
	private var zoomAnim: ValueAnimator? = null
	private var flung = false

	private val settle = Runnable { settled = true; schedule() }

	init {
		setPageColour(Store.DAY)
		isFocusable = true
	}

	/* ---------- documents (tabs) ---------- */

	fun show(e: PdfEngine, startPage: Int, frac: Float, parked: Parked?, layout: Int, cropMargins: Boolean, even: Boolean = false, selectedPages: Set<Int>? = null, odd: String = "", evenTemplate: String = "") {
		clearAll()
		oddManual = odd; evenManual = evenTemplate
		engine = e
		n = e.pageCount
		layoutMode = layout
		crop = cropMargins
		evenCrop = even
		cropSelection = selectedPages
		warmSeen = BooleanArray(n)
		warmCursor = startPage.coerceIn(0, maxOf(0, n - 1))
		warmEnabled = true
		zoom = parked?.zoom ?: 1f
		offX = parked?.offX ?: 0f
		pendingPage = (parked?.page ?: startPage).coerceIn(0, maxOf(0, n - 1))
		pendingFrac = parked?.frac ?: frac
		if (parked != null) {
			for ((k, v) in parked.thumbs) thumbs.put(k, v)
			for ((k, v) in parked.fulls) fulls.put(k, v)
			if (parked.fulls.isNotEmpty()) firstShown = true
		}
		pr = FloatArray(0)
		laidW = 0
		relayout()
		invalidate()
	}

	fun park(): Parked? {
		val e = engine ?: return null
		if (e.closed) { clearAll(); return null }
		val (a, b) = visibleRange()
		val pt = HashMap<Int, Bitmap>()
		val pf = HashMap<Int, Bitmap>()
		for (i in a..b) {
			thumbs.take(i)?.let { pt[i] = it }
			fulls.take(i)?.let { pf[i] = it }
		}
		val p = Parked(page, pageFraction, zoom, offX, pt, pf)
		clearAll()
		return p
	}

	fun clearAll() {
		for (j in jobs.values) j.cancel()
		jobs.clear()
		thumbs.clear()
		warmed.clear(); warmSeen = BooleanArray(0)
		fulls.clear()
		dropPatches()
		staleT.clear(); staleF.clear(); staleP.clear()
		links.clear(); linkAsked.clear()
		annots.clear(); annotAsked.clear(); widgets.clear()
		texts.clear(); textAsked.clear()
		dragShot?.recycle(); dragShot = null
		clearGhost()
		selection = null
		selectedAnnot = null
		hitPage = -1
		hitQuads = emptyList()
		firstShown = false
		currentPage = -1
		engine = null
		n = 0
		dragging = 0
		endLiveStroke()
		buttonHeld = false; buttonErasing = false
		hoverEraserShown = false; hoverCursorShown = false; hoverPage = -1; hoverButtonHeld = false; hoverTapCandidate = false
		scroller.forceFinished(true)
		clearMagnifier()
	}

	fun release() = clearAll()

	fun sizesChanged() = relayout()

	/** Changes layout or crop margins, staying on the same page. */
	fun setLayout(mode: Int, cropMargins: Boolean, even: Boolean = evenCrop, selectedPages: Set<Int>? = cropSelection) {
		if (mode == layoutMode && cropMargins == crop && even == evenCrop && selectedPages == cropSelection) return
		evenCrop = even
		cropSelection = selectedPages
		val p = page
		layoutMode = mode
		// Margins are measured from the small previews: draw them again when cropping is turned on.
		if (cropMargins && !crop) thumbs.clear()
		if (cropMargins) engine?.let { e ->
			for (i in 0 until n) if (selectedPages?.contains(i) != false && !e.crops.containsKey(i)) thumbs.get(i)?.let { e.crops[i] = findMargins(it) }
		}
		crop = cropMargins
		zoom = 1f
		pendingPage = p
		pendingFrac = 0f
		fulls.clear()
		dropPatches()
		for (j in jobs.values) j.cancel()
		jobs.clear()
		laidW = 0
		relayout()
	}

	fun setTool(t: Tool, colour: Int, width: Float) {
		tool = t
		toolColour = colour
		penWidth = width
		if (t != Tool.NONE) clearSelection()

		// Tool selection can be restored while a tab is being switched or its
		// page geometry is not ready yet. Do not request MuPDF annotations until
		// a live engine and a valid visible page range are available.
		val activeEngine = engine
		if (activeEngine != null && !activeEngine.closed && n > 0) {
			val (a, b) = visibleRange()
			if (a in 0 until n && b in a until n) {
				if (t == Tool.ERASER || t == Tool.PEN || t == Tool.HPEN || t == Tool.SHAPE || t == Tool.HIGHLIGHTER) {
					for (i in a..b) if (!annotAsked.contains(i)) {
						annotAsked.add(i)
						activeEngine.annots(i) { ls -> if (engine === activeEngine) annots[i] = ls }
					}
				}
				if (t == Tool.HIGHLIGHTER || t == Tool.SELECT) for (i in a..b) needText(i)
			}
		}
		invalidate()
	}

	fun setPageColour(c: Int) {
		val m: ColorMatrix? = when (c) {
			Store.SEPIA -> ColorMatrix(floatArrayOf(
				0.96f, 0f, 0f, 0f, 0f,
				0f, 0.90f, 0f, 0f, 0f,
				0f, 0f, 0.78f, 0f, 0f,
				0f, 0f, 0f, 1f, 0f))
			Store.NIGHT -> invert(216f, 43f)
			Store.BLACK -> invert(205f, 0f)
			else -> null
		}
		bmPaint.colorFilter = if (m != null) ColorMatrixColorFilter(m) else null
		paperPaint.color = when (c) {
			Store.SEPIA -> 0xFFF5E6C7.toInt()
			Store.NIGHT -> 0xFF2B2A27.toInt()
			Store.BLACK -> 0xFF000000.toInt()
			else -> 0xFFFFFFFF.toInt()
		}
		groundColor = when (c) {
			Store.SEPIA -> 0xFFE4DAC6.toInt()
			Store.NIGHT -> 0xFF1A1917.toInt()
			Store.BLACK -> 0xFF000000.toInt()
			else -> Ui.GROUND
		}
		invalidate()
	}

	private fun invert(dark: Float, light: Float): ColorMatrix {
		val a = (light - dark) / 255f
		return ColorMatrix(floatArrayOf(
			a, 0f, 0f, 0f, dark,
			0f, a, 0f, 0f, dark,
			0f, 0f, a, 0f, dark,
			0f, 0f, 0f, 1f, 0f))
	}

	fun resumePreviews() {
		if (!warmEnabled) { warmEnabled = true; warmSeen = BooleanArray(n); warmCursor = page.coerceIn(0, maxOf(0, n - 1)); schedule() }
	}

	fun trim() {
		val (a, b) = visibleRange()
		thumbs.keepOnly(a - 1, b + 1)
		warmEnabled = false; warmed.clear()
		jobs.entries.filter { it.key.startsWith("w") }.forEach { jobs.remove(it.key)?.cancel() }
		fulls.keepOnly(a, b)
	}

	/** A note on [page] changed: redraw that page (the old picture stays until the new one is ready). */
	fun pageEdited(page: Int, newAnnots: List<PdfEngine.Annot>) {
		editObj = null
		if (page == ghostPage) ghostArmed = true
		if (previewText && editPreview?.first == page) { previewArmed = true; removeCallbacks(previewTimeout); postDelayed(previewTimeout, 3000) }
		annots[page] = newAnnots
		annotAsked.add(page)
		engine?.let { e -> e.widgets(page) { ws -> if (engine === e) widgets[page] = ws } }
		markStale(page)
		val sa = selectedAnnot
		if (sa != null && sa.first == page) {
			val again = newAnnots.firstOrNull { it.id == sa.second.id }
			selectedAnnot = if (again != null) Pair(page, again) else null
			listener?.onSelectionChanged()
		}
		schedule()
		invalidate()
	}

	/** After undo/redo: everything may have changed. */
	fun refreshAll() {
		annots.clear(); annotAsked.clear(); widgets.clear()
		selectedAnnot = null
		val (a, b) = visibleRange()
		for (i in (a - 1)..(b + 1)) if (i in 0 until n) markStale(i)
		thumbs.keepOnly(a - 1, b + 1)
		listener?.onSelectionChanged()
		schedule()
		invalidate()
	}

	private fun markStale(page: Int) {
		for (k in listOf("t$page", "f$page", "p$page", "w$page")) jobs.remove(k)?.cancel()
		warmed.take(page)?.recycle()
		if (page in warmSeen.indices) warmSeen[page] = false
		staleT.add(page); staleF.add(page); staleP.add(page)
	}

	/** Selects a note by id once its page's notes are known (Notes panel, a note just made). */
	fun selectAnnotById(page: Int, id: Int) {
		val e = engine ?: return
		val ls = annots[page]
		val an = ls?.firstOrNull { it.id == id }
		if (an != null) { selectAnnot(page, an); return }
		e.annots(page) { list -> if (engine === e) { annots[page] = list; annotAsked.add(page); list.firstOrNull { it.id == id }?.let { selectAnnot(page, it) } } }
	}

	/* ---------- layout ---------- */

	fun setManualCrop(odd: String, even: String) {
		oddManual = odd; evenManual = even
		cropSelection = null; evenCrop = false
		crop = true
		fulls.clear(); dropPatches()
		for ((key, job) in jobs) if (!key.startsWith("t")) { job.cancel(); if (key.startsWith("w") && job.page in warmSeen.indices) warmSeen[job.page] = false }
		jobs.keys.removeAll { !it.startsWith("t") }
		laidW = 0
		relayout(); invalidate(); schedule()
	}

	private fun crBox(i: Int, e: PdfEngine): RectF {
		val ox = e.originX[i]; val oy = e.originY[i]; val w = e.widths[i]; val h = e.heights[i]
		if (!crop || (cropSelection?.contains(i) == false)) return RectF(ox, oy, ox + w, oy + h)
		if (oddManual.isNotEmpty() || evenManual.isNotEmpty()) {
			val f = CropEditor.decode(if (i % 2 == 0) oddManual else evenManual)
			return RectF(ox + f.left*w, oy+f.top*h, ox+f.right*w, oy+f.bottom*h)
		}
		val f = RectF(e.crops[i] ?: return RectF(ox, oy, ox + w, oy + h))
		if (evenCrop) {
			val side = minOf(f.left, 1f - f.right).coerceIn(0f, 0.3f)
			val vertical = minOf(f.top, 1f - f.bottom).coerceIn(0f, 0.3f)
			f.set(side, vertical, 1f - side, 1f - vertical)
		}
		return RectF(ox + f.left * w, oy + f.top * h, ox + f.right * w, oy + f.bottom * h)
	}


	private fun relayout() {
		val e = engine ?: return
		if (width == 0 || height == 0 || n == 0) return
		// Remember where we are, as a page and a fraction of it.
		var anchor = pendingPage
		var frac = pendingFrac
		if (anchor < 0 && pr.size == n * 4) {
			anchor = pageAtScreenCenter()
			val h = pr[anchor * 4 + 3] - pr[anchor * 4 + 1]
			frac = if (!paged && h > 0f) (offY - pr[anchor * 4 + 1]) / h else 0f
		}
		val W = width.toFloat()
		val H = height.toFloat()
		if (laidW != width || laidH != height) {
			if (laidW != 0) { fulls.clear(); dropPatches(); for ((k, j) in jobs) if (!k.startsWith("t")) { j.cancel(); if (k.startsWith("w") && j.page in warmSeen.indices) warmSeen[j.page] = false }; jobs.keys.removeAll { !it.startsWith("t") } }
			laidW = width; laidH = height
		}
		if (pr.size != n * 4) { pr = FloatArray(n * 4); ps = FloatArray(n); cr = FloatArray(n * 4) }
		for (i in 0 until n) {
			val c = crBox(i, e)
			cr[i * 4] = c.left; cr[i * 4 + 1] = c.top; cr[i * 4 + 2] = c.right; cr[i * 4 + 3] = c.bottom
		}
		when (layoutMode) {
			Store.SCROLL -> {
				var y = 0f
				for (i in 0 until n) {
					val cw = cr[i * 4 + 2] - cr[i * 4]
					val ch = cr[i * 4 + 3] - cr[i * 4 + 1]
					val s = if (cw > 0f) W / cw else 1f
					setBox(i, 0f, y, W, y + ch * s, s)
					y += ch * s + gap
				}
				contentW = W
				contentH = maxOf(0f, y - gap)
			}
			Store.SINGLE -> {
				for (i in 0 until n) fitInto(i, i * W + gap, gap, maxOf(1f, W - 2 * gap), H - 2 * gap, 0)
				contentW = n * W
				contentH = H
			}
			else -> {
				val slots = (n + 1) / 2
				for (k in 0 until slots) {
					val a = k * 2
					val b = a + 1
					val half = (W - 3 * gap) / 2f
					if (b < n) {
						fitInto(a, k * W + gap, gap, maxOf(1f, half), H - 2 * gap, 1)
						fitInto(b, k * W + 2 * gap + half, gap, maxOf(1f, half), H - 2 * gap, -1)
					} else fitInto(a, k * W + gap, gap, maxOf(1f, W - 2 * gap), H - 2 * gap, 0)
				}
				contentW = slots * W
				contentH = H
			}
		}
		if (anchor >= 0) {
			val a = anchor.coerceIn(0, n - 1)
			if (paged) { offX = slotOf(a) * W; offY = 0f }
			else offY = pr[a * 4 + 1] + frac * (pr[a * 4 + 3] - pr[a * 4 + 1])
			pendingPage = -1
		}
		clamp()
		reportPage()
		invalidate()
		schedule()
	}

	private fun setBox(i: Int, l: Float, t: Float, r: Float, b: Float, s: Float) {
		pr[i * 4] = l; pr[i * 4 + 1] = t; pr[i * 4 + 2] = r; pr[i * 4 + 3] = b
		ps[i] = s
	}

	/** Fits page i into a box; align 1 = against the right edge, -1 = against the left edge, 0 = centred. */
	private fun fitInto(i: Int, x: Float, y: Float, w: Float, h: Float, align: Int) {
		val cw = cr[i * 4 + 2] - cr[i * 4]
		val ch = cr[i * 4 + 3] - cr[i * 4 + 1]
		val s = if (cw > 0f && ch > 0f) minOf(w / cw, h / ch) else 1f
		val pw = cw * s
		val ph = ch * s
		val l = when (align) { 1 -> x + w - pw; -1 -> x; else -> x + (w - pw) / 2f }
		val t = y + (h - ph) / 2f
		setBox(i, l, t, l + pw, t + ph, s)
	}

	private fun slotOf(page: Int) = if (layoutMode == Store.TWO) page / 2 else page

	override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
		super.onSizeChanged(w, h, oldw, oldh)
		// Fit-width state (zoom == 1) re-fits cleanly at the new width; a manual pinch zoom is kept
		// (relayout preserves the page/anchor and clamp() keeps both page edges reachable by pan).
		if (oldw > 0 && w != oldw && zoom <= 1.02f) zoom = 1f
		relayout()
	}

	private fun visW() = width / zoom
	private fun visH() = height / zoom

	private fun clamp() {
		offX = if (contentW <= visW()) (contentW - visW()) / 2f else offX.coerceIn(0f, contentW - visW())
		offY = if (contentH <= visH()) (contentH - visH()) / 2f else offY.coerceIn(0f, contentH - visH())
	}

	/** First page whose top is at or above base y (Scroll layout). */
	private fun pageAtY(by: Float): Int {
		if (n == 0) return 0
		var lo = 0
		var hi = n - 1
		while (lo < hi) {
			val mid = (lo + hi + 1) / 2
			if (pr[mid * 4 + 1] <= by) lo = mid else hi = mid - 1
		}
		return lo
	}

	private fun visibleRange(): Pair<Int, Int> {
		if (n == 0 || pr.size != n * 4 || width == 0) return Pair(0, -1)
		if (!paged) return Pair(pageAtY(offY), pageAtY(offY + visH()))
		val W = width.toFloat()
		val s0 = maxOf(0, Math.floor((offX / W).toDouble()).toInt())
		val s1 = maxOf(s0, Math.floor(((offX + visW() - 1f) / W).toDouble()).toInt())
		val per = if (layoutMode == Store.TWO) 2 else 1
		return Pair((s0 * per).coerceIn(0, n - 1), (s1 * per + per - 1).coerceIn(0, n - 1))
	}

	private fun pageAtScreenCenter(): Int {
		if (n == 0 || pr.size != n * 4) return 0
		if (!paged) return pageAtY(offY + visH() * 0.35f)
		val slot = Math.floor(((offX + visW() / 2f) / width).toDouble()).toInt()
		return (slot * (if (layoutMode == Store.TWO) 2 else 1)).coerceIn(0, n - 1)
	}

	private fun reportPage() {
		if (n == 0 || pr.size != n * 4) return
		val p = pageAtScreenCenter()
		if (p != currentPage) {
			currentPage = p
			listener?.onPageChanged(p)
		}
	}

	val page: Int get() = maxOf(0, if (currentPage < 0 && pendingPage >= 0) pendingPage else currentPage)

	val pageFraction: Float
		get() {
			if (n == 0 || pr.size != n * 4 || paged) return if (paged) 0f else pendingFrac
			val p = pageAtY(offY)
			val h = pr[p * 4 + 3] - pr[p * 4 + 1]
			return if (h > 0f) ((offY - pr[p * 4 + 1]) / h).coerceIn(0f, 1f) else 0f
		}

	/** Number of pages shown together (2 in the Two pages layout). */
	val pagesPerScreen: Int get() = if (layoutMode == Store.TWO) 2 else 1

	fun goToPage(p: Int, frac: Float = 0f) {
		if (n == 0) return
		scroller.forceFinished(true)
		if (pr.size != n * 4 || width == 0) { pendingPage = p; pendingFrac = frac; return }
		val i = p.coerceIn(0, n - 1)
		if (paged) { zoom = 1f; offX = slotOf(i) * width.toFloat(); offY = 0f }
		else offY = pr[i * 4 + 1] + frac * (pr[i * 4 + 3] - pr[i * 4 + 1]) - (if (frac == 0f && i > 0) gap else 0f)
		clamp()
		moved()
	}

	/** Next or previous screen (keyboard, tap zones in the paged layouts). */
	fun pageBy(dir: Int) {
		scroller.forceFinished(true)
		if (paged && zoom < 1.02f) { goToSlot(currentSlot() + dir); return }
		val dy = (visH() * 0.9f * zoom).toInt() * dir
		scroller.startScroll((offX * zoom).toInt(), (offY * zoom).toInt(), 0, dy, 260)
		postInvalidateOnAnimation()
	}

	private fun currentSlot() = Math.round(offX / width).coerceAtLeast(0)

	private fun goToSlot(k: Int) {
		val slots = if (layoutMode == Store.TWO) (n + 1) / 2 else n
		val t = k.coerceIn(0, maxOf(0, slots - 1))
		val target = t * width
		scroller.forceFinished(true)
		scroller.startScroll((offX * zoom).toInt(), (offY * zoom).toInt(), ((target - offX) * zoom).toInt(), 0, 240)
		postInvalidateOnAnimation()
	}

	fun showHit(p: Int, quads: List<FloatArray>) {
		hitPage = p
		hitQuads = quads
		val q = quads.firstOrNull()
		if (engine == null || pr.size != n * 4 || p !in 0 until n || q == null) { goToPage(p); return }
		if (paged) { goToPage(p); return }
		val y = baseY(p, q[1])
		offY = y - visH() * 0.3f
		if (zoom > 1f) offX = baseX(p, q[0]) - visW() * 0.2f
		clamp()
		moved()
	}

	fun clearHits() { hitPage = -1; hitQuads = emptyList(); invalidate() }

	private fun moved() {
		settled = false
		removeCallbacks(settle)
		postDelayed(settle, 140)
		reportPage()
		invalidate()
		schedule()
		if (selection != null || selectedAnnot != null) listener?.onSelectionChanged()
	}

	/* ---------- coordinates ---------- */

	private fun baseX(p: Int, x: Float) = pr[p * 4] + (x - cr[p * 4]) * ps[p]
	private fun baseY(p: Int, y: Float) = pr[p * 4 + 1] + (y - cr[p * 4 + 1]) * ps[p]
	private fun sx(bx: Float) = (bx - offX) * zoom
	private fun sy(by: Float) = (by - offY) * zoom
	private fun psx(p: Int, x: Float) = sx(baseX(p, x))
	private fun psy(p: Int, y: Float) = sy(baseY(p, y))

	/** Screen pixels per page point on page [p]. */
	private fun scaleOf(p: Int) = ps[p] * zoom

	/** The whole page (including cropped margins) on the base plane. */
	private fun wholeBase(p: Int, e: PdfEngine): RectF {
		val l = baseX(p, e.originX[p]); val t = baseY(p, e.originY[p])
		return RectF(l, t, l + e.widths[p] * ps[p], t + e.heights[p] * ps[p])
	}

	/** Screen → page index and page point (x, y), the nearest visible page. */
	private fun toPage(x: Float, y: Float): Triple<Int, Float, Float>? {
		if (engine == null || pr.size != n * 4 || n == 0) return null
		val bx = offX + x / zoom
		val by = offY + y / zoom
		val (a, b) = visibleRange()
		var best = a
		var bestD = Float.MAX_VALUE
		for (i in a..b) {
			val dx = if (bx < pr[i * 4]) pr[i * 4] - bx else if (bx > pr[i * 4 + 2]) bx - pr[i * 4 + 2] else 0f
			val dy = if (by < pr[i * 4 + 1]) pr[i * 4 + 1] - by else if (by > pr[i * 4 + 3]) by - pr[i * 4 + 3] else 0f
			val d = dx + dy
			if (d < bestD) { bestD = d; best = i }
		}
		return Triple(best, cr[best * 4] + (bx - pr[best * 4]) / ps[best], cr[best * 4 + 1] + (by - pr[best * 4 + 1]) / ps[best])
	}

	private fun onPageArea(x: Float, y: Float): Boolean {
		val bx = offX + x / zoom
		val by = offY + y / zoom
		val (a, b) = visibleRange()
		for (i in a..b) if (bx >= pr[i * 4] && bx <= pr[i * 4 + 2] && by >= pr[i * 4 + 1] && by <= pr[i * 4 + 3]) return true
		return false
	}

	/* ---------- asking the engine for pictures ---------- */

	private var schedulePosted = false

	private fun schedule() {
		if (schedulePosted) return
		schedulePosted = true
		postOnAnimation { schedulePosted = false; request() }
	}

	/** A panel thumbnail can reuse compatible pixels without sharing ownership with the recycling LRU. */
	fun copyPreview(page: Int, targetWidth: Int): Bitmap? {
		val source = (if (page !in staleT) thumbs.get(page) else null)
			?.takeIf { it.width >= targetWidth }
			?: (if (page !in staleF) fulls.get(page) else null)?.takeIf { it.width >= targetWidth }
			?: warmed.get(page)?.takeIf { it.width >= targetWidth }
			?: return null
		return try {
			val h = maxOf(1, Math.round(source.height.toFloat() * targetWidth / source.width))
			if (source.width == targetWidth) source.copy(Bitmap.Config.ARGB_8888, false)
			else Bitmap.createScaledBitmap(source, targetWidth, h, true)
		} catch (_: Throwable) { null }
	}

	/** Width in pixels of page i's whole picture at zoom 1. */
	private fun fullW(i: Int, e: PdfEngine) = maxOf(1, Math.round(e.widths[i] * ps[i]))

	private fun request() {
		val e = engine ?: return
		if (e.closed || n == 0 || width == 0 || pr.size != n * 4) return
		val (a, b) = visibleRange()
		val fast = fastMode || (!scroller.isFinished && !paged && Math.abs(scroller.currVelocity) > Ui.dpf(context, 2500f))

		val it = jobs.entries.iterator()
		while (it.hasNext()) {
			val en = it.next()
			val pg = en.value.page
			val keep = when (en.key[0]) {
				'w' -> warmEnabled && !fast
				't' -> pg in (a - 2)..(b + 2)
				'f' -> pg in (a - 2)..(b + 2) && !fast
				else -> pg in a..b && zoom > 1.05f && settled
			}
			if (!keep) { if (en.key.startsWith("w") && pg in warmSeen.indices) warmSeen[pg] = false; en.value.cancel(); it.remove() }
		}

		val thumbW = maxOf(160, width / 4)
		for (i in a..b) ask("t", i, thumbW, PdfEngine.P_VISIBLE)
		if (!fast) {
			for (i in a..b) ask("f", i, fullW(i, e), PdfEngine.P_VISIBLE_SHARP)
			val per = pagesPerScreen
			for (i in (b + 1)..(b + per)) if (i < n) { ask("t", i, thumbW, PdfEngine.P_PREFETCH); ask("f", i, fullW(i, e), PdfEngine.P_PREFETCH_SHARP) }
			for (i in (a - per) until a) if (i >= 0) ask("t", i, thumbW, PdfEngine.P_PREFETCH)
			if (tool == Tool.HIGHLIGHTER || tool == Tool.SELECT) for (i in a..b) needText(i)
			for (i in a..b) {
				if (linkAsked.add(i)) e.links(i) { ls -> if (engine === e) links[i] = ls }
				if (e.isPdf && annotAsked.add(i)) {
					e.annots(i) { ls -> if (engine === e) { annots[i] = ls; invalidate() } }
					e.widgets(i) { ws -> if (engine === e) widgets[i] = ws }
				}
			}
		}
		thumbs.keepOnly(a - 12, b + 12)
		fulls.keepOnly(a - 2, b + 2)
		val keepText = { k: Int -> k in (a - 2)..(b + 2) || k == selection?.page || k == selectedAnnot?.first }
		texts.keys.retainAll(keepText)
		textAsked.retainAll(keepText)

		if (zoom > 1.05f && settled && !fast) {
			val view = RectF(offX, offY, offX + visW(), offY + visH())
			val mx = visW() * 0.15f
			val my = visH() * 0.15f
			for (i in a..b) {
				val shown = RectF(pr[i * 4], pr[i * 4 + 1], pr[i * 4 + 2], pr[i * 4 + 3])
				val need = RectF(view)
				if (!need.intersect(shown)) continue
				val have = patches[i]
				if (have != null && i !in staleP && Math.abs(have.zoom - zoom) < 0.001f && have.base.contains(need)) continue
				if (jobs.containsKey("p$i")) continue
				val want = RectF(view.left - mx, view.top - my, view.right + mx, view.bottom + my)
				if (!want.intersect(shown)) continue
				val whole = wholeBase(i, e)
				val fw = Math.round(e.widths[i] * ps[i] * zoom)
				val px = Rect(
					Math.floor(((want.left - whole.left) * zoom).toDouble()).toInt(),
					Math.floor(((want.top - whole.top) * zoom).toDouble()).toInt(),
					Math.ceil(((want.right - whole.left) * zoom).toDouble()).toInt(),
					Math.ceil(((want.bottom - whole.top) * zoom).toDouble()).toInt()
				)
				val z = zoom
				val base = RectF(whole.left + px.left / z, whole.top + px.top / z, whole.left + px.right / z, whole.top + px.bottom / z)
				val key = "p$i"
				val job = e.RenderJob(i, fw, px, PdfEngine.P_VISIBLE) { j, bm ->
					if (jobs[key] === j) jobs.remove(key)
					if (bm == null) return@RenderJob
					if (engine !== e || Math.abs(zoom - z) > 0.001f) { bm.recycle(); return@RenderJob }
					patches.remove(i)?.bm?.recycle()
					patches[i] = Patch(bm, z, base)
					staleP.remove(i)
					invalidate()
				}
				jobs[key] = job
				e.post(job)
			}
		}
		if (!fast && firstShown) warmNext(e, a)
		if (zoom <= 1.05f && patches.isNotEmpty()) dropPatches()
		val gone = patches.keys.filter { it !in a..b }
		for (k in gone) patches.remove(k)?.bm?.recycle()
	}

	/** One tiny background preview at a time. Visible jobs always outrank it. */
	private fun warmNext(e: PdfEngine, a: Int) {
		if (!warmEnabled || !isShown || warmSeen.size != n || jobs.keys.any { it.startsWith("w") }) return
		val batch = Store.initialRenderBatch(context)
		val start = a.coerceIn(0, n - 1)
		val priorityEnd = minOf(n, start + batch)
		var page = (start until priorityEnd).firstOrNull { !warmSeen[it] } ?: -1
		if (page < 0) {
			var scanned = 0
			while (scanned < n) {
				val i = warmCursor
				warmCursor = (warmCursor + 1) % n
				scanned++
				if (!warmSeen[i]) { page = i; break }
			}
		}
		if (page < 0) return
		val i = page
		val priority = if (i in start until priorityEnd) PdfEngine.P_PREFETCH_SHARP + 1 else PdfEngine.P_BACKGROUND + 1
		warmSeen[i] = true
		if (thumbs.get(i) != null || fulls.get(i) != null || jobs.containsKey("t$i") || jobs.containsKey("f$i")) { schedule(); return }
		val key = "w$i"
		val job = e.RenderJob(i, 96, null, priority) { j, bm ->
			if (jobs[key] !== j || engine !== e) { bm?.recycle(); return@RenderJob }
			jobs.remove(key)
			if (bm != null) { warmed.put(i, bm); if (e.noteSize(j)) relayout(); invalidate() }
			schedule()
		}
		jobs[key] = job
		e.post(job)
	}

	private fun ask(kind: String, i: Int, w: Int, prio: Int) {
		val e = engine ?: return
		val key = kind + i
		if (jobs.containsKey(key)) return
		if (kind == "t" && thumbs.get(i) != null && i !in staleT) return
		if (kind == "f" && fulls.get(i)?.width == w && i !in staleF) return
		if (jobs.remove("w$i")?.let { it.cancel(); true } == true && i in warmSeen.indices) warmSeen[i] = false
		val job = e.RenderJob(i, w, null, prio) { j, bm ->
			if (jobs[key] !== j || engine !== e) { bm?.recycle(); return@RenderJob }
			jobs.remove(key)
			if (bm == null) return@RenderJob
			var re = e.noteSize(j)
			if (kind == "t") {
				if (crop && (cropSelection?.contains(i) != false) && !e.crops.containsKey(i)) { e.crops[i] = findMargins(bm); re = true }
				thumbs.put(i, bm)
				staleT.remove(i)
			} else {
				if (bm.width != fullW(i, e)) { bm.recycle(); if (re) relayout(); return@RenderJob }
				fulls.put(i, bm)
				staleF.remove(i)
				if (i == ghostPage && ghostArmed) clearGhost()
				if (previewArmed && editPreview?.first == i) { removeCallbacks(previewTimeout); previewArmed = false; previewText = false; editPreview = null }
				}
			val (first, last) = visibleRange()
			if (!firstShown && i in first..last) { firstShown = true; listener?.onFirstPageShown(); schedule() }
			if (re) relayout()
			invalidate()
		}
		jobs[key] = job
		e.post(job)
	}

	/** The box around a page's content (as fractions of the page), from its small preview picture. */
	private fun findMargins(bm: Bitmap): RectF {
		val w = bm.width
		val h = bm.height
		val px = IntArray(w * h)
		bm.getPixels(px, 0, w, 0, 0, w, h)
		fun ink(c: Int): Boolean = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10 < 225
		val minCount = 2
		var top = 0
		while (top < h && (0 until w).count { ink(px[top * w + it]) } < minCount) top++
		var bottom = h - 1
		while (bottom > top && (0 until w).count { ink(px[bottom * w + it]) } < minCount) bottom--
		var left = 0
		while (left < w && (top..bottom).count { ink(px[it * w + left]) } < minCount) left++
		var right = w - 1
		while (right > left && (top..bottom).count { ink(px[it * w + right]) } < minCount) right--
		if (top >= bottom || left >= right) return RectF(0f, 0f, 1f, 1f)
		val m = 0.02f
		val r = RectF(
			maxOf(0f, left.toFloat() / w - m), maxOf(0f, top.toFloat() / h - m),
			minOf(1f, (right + 1).toFloat() / w + m), minOf(1f, (bottom + 1).toFloat() / h + m)
		)
		// Never crop to a sliver.
		if (r.width() < 0.4f || r.height() < 0.4f) return RectF(0f, 0f, 1f, 1f)
		return r
	}

	private fun dropPatches() {
		for (p in patches.values) p.bm.recycle()
		patches.clear()
	}

	/* ---------- drawing ---------- */

	private val dst = RectF()
	private val path = Path()

	override fun onDraw(canvas: Canvas) {
		canvas.drawColor(groundColor)
		val e = engine ?: return
		if (n == 0 || pr.size != n * 4) return
		val (a, b) = visibleRange()
		for (i in a..b) {
			dst.set(sx(pr[i * 4]), sy(pr[i * 4 + 1]), sx(pr[i * 4 + 2]), sy(pr[i * 4 + 3]))
			if (dst.right < 0 || dst.left > width || dst.bottom < 0 || dst.top > height) continue
			canvas.drawRect(dst, paperPaint)
			canvas.save()
			canvas.clipRect(dst)
			val whole = wholeBase(i, e)
			val bm = fulls.get(i) ?: thumbs.get(i) ?: warmed.get(i)
			if (bm != null && !bm.isRecycled) {
				dst.set(sx(whole.left), sy(whole.top), sx(whole.right), sy(whole.bottom))
				canvas.drawBitmap(bm, null, dst, bmPaint)
			}
			val p = patches[i]
			if (p != null && Math.abs(p.zoom - zoom) < 0.001f && !p.bm.isRecycled) {
				dst.set(sx(p.base.left), sy(p.base.top), sx(p.base.right), sy(p.base.bottom))
				canvas.drawBitmap(p.bm, null, dst, bmPaint)
			}
			if (!hideOverlays) {
				if (i == hitPage) for (q in hitQuads) drawQuad(canvas, i, q, hitPaint)
				// A small dot at the end of highlights that have a note.
				annots[i]?.let { ls ->
					for (an in ls) if (an.isMarkup && an.contents.isNotBlank() && an.quads.isNotEmpty()) drawNoteDot(canvas, i, an)
				}
			}
			canvas.restore()
		}
		if (hideOverlays) return
		onFrame?.let { f -> post { f() } }
		if (ghostPage in a..b) drawGhost(canvas)
		editPreview?.let { (p, o) ->
			if (p in a..b) {
				canvas.save()
				val k = scaleOf(p)
				canvas.translate((pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom, (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom)
				canvas.scale(k, k)
				Art.draw(canvas, o, null, previewText)
				canvas.restore()
			}
		}
		drawSelection(canvas, a, b)
		drawArrowOverlay(canvas, a, b)
		drawToolFeedback(canvas)
		drawMarks(canvas, a, b)
	}

	private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

	/** Where the mark of a place taken into a notebook is drawn (screen): just left of its top-left corner. */
	private fun markPoint(p: Int, r: RectF) = Pair(psx(p, r.left) - Ui.dpf(context, 7f), psy(p, r.top) - Ui.dpf(context, 3f))

	private fun drawMarks(canvas: Canvas, a: Int, b: Int) {
		if (marks.isEmpty()) return
		cornerPaint.color = (Ui.ACCENT and 0x00FFFFFF) or 0x8C000000.toInt()
		cornerPaint.strokeWidth = Ui.dpf(context, 1.6f)
		val l = Ui.dpf(context, 7f)
		for ((p, r) in marks) {
			if (p !in a..b) continue
			val (x, y) = markPoint(p, r)
			canvas.drawLine(x, y, x + l, y, cornerPaint)
			canvas.drawLine(x, y, x, y + l, cornerPaint)
			dotPaint.color = cornerPaint.color
			canvas.drawCircle(x + l * 0.55f, y + l * 0.55f, Ui.dpf(context, 1.5f), dotPaint)
		}
	}

	private fun drawNoteDot(canvas: Canvas, p: Int, an: PdfEngine.Annot) {
		val q = an.quads.last()
		val x = psx(p, maxOf(q[2], q[6])) + Ui.dpf(context, 5f)
		val y = (psy(p, q[3]) + psy(p, q[7])) / 2f
		val r = Ui.dpf(context, 4f)
		canvas.drawCircle(x, y, r + Ui.dpf(context, 1.5f), ringPaint)
		dotPaint.color = darker(an.color)
		canvas.drawCircle(x, y, r, dotPaint)
	}

	private fun darker(c: Int) = Color.rgb((Color.red(c) * 0.8f).toInt(), (Color.green(c) * 0.8f).toInt(), (Color.blue(c) * 0.8f).toInt())

	/** Arrows of notes and highlights (text boxes carry theirs in their saved look): line, bend, head last. */
	private fun drawArrowOverlay(canvas: Canvas, a: Int, b: Int) {
		val sa = selectedAnnot
		for (p in a..b) {
			val ls = annots[p] ?: continue
			for (an in ls) {
				if (an.hidden || an.obj != null) continue
				val sel = sa != null && sa.first == p && sa.second.id == an.id
				val ar = (if (sel) editArrow ?: an.arrow else an.arrow) ?: continue
				// While the note itself is dragged, its arrow travels live: host + elbow shift with the
				// finger, the target only when unanchored (an anchored tip stays pinned to its text).
				var effAr = ar; var effHost = hostRectOf(an)
				if (sel && dragging == 6) {
					val s = scaleOf(p); val dxp = moveDx / s; val dyp = moveDy / s
					effHost = RectF(effHost).apply { offset(dxp, dyp) }
					effAr = ar.copy().apply {
						if (!ex.isNaN()) { ex += dxp; ey += dyp }
						if (!anchored) { tx += dxp; ty += dyp }
					}
				}
				val pts = arrowPts(an, effAr, effHost)
				if (pts.size < 2) continue
				path.reset()
				path.moveTo(psx(p, pts[0][0]), psy(p, pts[0][1]))
				for (k in 1 until pts.size) path.lineTo(psx(p, pts[k][0]), psy(p, pts[k][1]))
				arrowPaint.color = an.color or 0xFF000000.toInt()
				canvas.drawPath(path, arrowPaint)
				// Arrowhead at the target, along the last stretch.
				val e = pts[pts.size - 2]; val t = pts[pts.size - 1]
				val x1 = psx(p, e[0]); val y1 = psy(p, e[1]); val x2 = psx(p, t[0]); val y2 = psy(p, t[1])
				val ang = Math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
				val len = Ui.dpf(context, 10f); val half = 0.46
				val head = Path()
				head.moveTo(x2, y2)
				head.lineTo((x2 - len * Math.cos(ang + half)).toFloat(), (y2 - len * Math.sin(ang + half)).toFloat())
				head.lineTo((x2 - len * Math.cos(ang - half)).toFloat(), (y2 - len * Math.sin(ang - half)).toFloat())
				head.close()
				headPaint.color = arrowPaint.color
				canvas.drawPath(head, headPaint)
			}
		}
	}

	private fun drawSelection(canvas: Canvas, a: Int, b: Int) {
		val sel = selection
		val tp = sel?.let { texts[it.page] }
		if (sel != null && tp != null && sel.page in a..b) {
			val paint = if (dragging == 3) toolPaint.apply { color = (toolColour and 0x00FFFFFF) or 0x66000000 } else selPaint
			for (q in tp.lineQuads(minOf(sel.a, sel.b), maxOf(sel.a, sel.b))) drawQuad(canvas, sel.page, q, paint)
			if (dragging != 3) {
				val s = minOf(sel.a, sel.b)
				val t = maxOf(sel.a, sel.b)
				drawHandle(canvas, psx(sel.page, tp.quads[s * 8 + 4]), psy(sel.page, tp.quads[s * 8 + 5]), true)
				drawHandle(canvas, psx(sel.page, tp.quads[t * 8 + 6]), psy(sel.page, tp.quads[t * 8 + 7]), false)
			}
		}
		val sa = selectedAnnot
		if (sa != null && sa.first in a..b) {
			val p = sa.first
			val o = editObj ?: sa.second.obj
			// Live: the object itself follows the finger (dragged picture), or is drawn anew while changed.
			if (dragging == 6 || dragging in 8..9 || dragging == 11) {
				// Bridge only: the draw filter removes the old appearance from the page rendering,
				// and arrow drags (15/16) get no cover at all so the page text stays fully visible.
				coverPaint.color = 0xB0FFFFFF.toInt()
				canvas.drawRect(hostCoverScreenRect(p, sa.second), coverPaint)
			}
			if (dragging == 6) {
				val live = editObj
				if (live != null) {
					// Text box with arrow: drawn live (like modes 15/16) — a screen-crop shot over the
					// box+arrow span would carry a rectangle of the PDF page along with the finger.
					canvas.save()
					val k = scaleOf(p)
					canvas.translate((pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom, (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom)
					canvas.scale(k, k)
					Art.draw(canvas, movedCopy(live, moveDx / scaleOf(p), moveDy / scaleOf(p)))
					canvas.restore()
				} else {
					val shot = dragShot
					if (shot != null) { val r = RectF(dragShotRect); r.offset(moveDx, moveDy); canvas.drawBitmap(shot, null, r, null) }
				}
			} else if (dragging == 9 && o != null) {
				val shot = dragShot
				if (shot != null) canvas.drawBitmap(shot, null, RectF(psx(p, o.box.left), psy(p, o.box.top), psx(p, o.box.right), psy(p, o.box.bottom)), null)
			} else if (dragging == 11) {
				val shot = dragShot
				if (shot != null) canvas.drawBitmap(shot, null, RectF(psx(p, resizeTo.left), psy(p, resizeTo.top), psx(p, resizeTo.right), psy(p, resizeTo.bottom)), null)
			} else if (o != null && dragging == 8) {
				canvas.save()
				val k = scaleOf(p)
				canvas.translate((pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom, (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom)
				canvas.scale(k, k)
				Art.draw(canvas, o)
				canvas.restore()
			} else if (o != null && (dragging == 15 || dragging == 16)) {
				// Live arrow preview on the text box while its elbow/target is dragged.
				val ea = editArrow
				val oo = if (ea == null) o else o.copy().apply {
					arrowMode = ea.mode; tipX = ea.tx; tipY = ea.ty; elbowX = ea.ex; elbowY = ea.ey; arrowAnchored = ea.anchored
				}
				canvas.save()
				val k = scaleOf(p)
				canvas.translate((pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom, (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom)
				canvas.scale(k, k)
				Art.draw(canvas, oo)
				canvas.restore()
			}
			val r = if (o != null) RectF(psx(p, o.box.left), psy(p, o.box.top), psx(p, o.box.right), psy(p, o.box.bottom))
				else if (dragging == 11) RectF(psx(p, resizeTo.left), psy(p, resizeTo.top), psx(p, resizeTo.right), psy(p, resizeTo.bottom))
				else annotScreenRect(p, sa.second)
			if (dragging == 6) r.offset(moveDx, moveDy)
			r.inset(-Ui.dpf(context, 3f), -Ui.dpf(context, 3f))
			canvas.drawRoundRect(r, Ui.dpf(context, 4f), Ui.dpf(context, 4f), framePaint)
			if (o == null && sa.second.resizable && dragging != 6) {
				canvas.drawCircle(r.right, r.bottom, Ui.dpf(context, 8f), ringPaint)
				canvas.drawCircle(r.right, r.bottom, Ui.dpf(context, 6f), handlePaint)
			}
			if (o != null && !o.locked && dragging != 6) {
				val box = RectF(psx(p, o.box.left), psy(p, o.box.top), psx(p, o.box.right), psy(p, o.box.bottom))
				if (o.isText) canvas.drawCircle(box.right, box.centerY(), Ui.dpf(context, 6f), handlePaint)
				if (o.kind == Obj.PICTURE || o.kind == Obj.STAMP) { canvas.drawCircle(box.right, box.bottom, Ui.dpf(context, 8f), ringPaint); canvas.drawCircle(box.right, box.bottom, Ui.dpf(context, 6f), handlePaint) }
			}
			// Arrow handles: elbow square first, then the target dot.
			val ar = editArrow ?: arrowOf(sa.second)
			if (ar != null && dragging != 6) {
				val host = hostRectOf(sa.second)
				val t = Art.pushOutside(host, ar.tx, ar.ty, 10f)
				val e = if (ar.mode == 0 || ar.ex.isNaN()) {
					val s = Art.edgePoint(host, t[0], t[1]); floatArrayOf((s[0] + t[0]) / 2f, (s[1] + t[1]) / 2f)
				} else Art.pushOutside(host, ar.ex, ar.ey, 22f)
				val tr = Ui.dpf(context, 6f)
				canvas.drawCircle(psx(p, t[0]), psy(p, t[1]), tr + Ui.dpf(context, 2f), ringPaint)
				canvas.drawCircle(psx(p, t[0]), psy(p, t[1]), tr, handlePaint)
				val er = Ui.dpf(context, 6f); val exx = psx(p, e[0]); val eyy = psy(p, e[1])
				canvas.drawRect(RectF(exx - er, eyy - er, exx + er, eyy + er), ringPaint)
				val ir = er * 0.55f
				canvas.drawRect(RectF(exx - ir, eyy - ir, exx + ir, eyy + ir), handlePaint)
			}
		}
	}

	private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		style = Paint.Style.STROKE; strokeWidth = Ui.dpf(ctx, 1.8f)
		strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
	}
	private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		style = Paint.Style.STROKE; strokeWidth = Ui.dpf(ctx, 1.5f); color = Ui.ACCENT
		pathEffect = android.graphics.DashPathEffect(floatArrayOf(Ui.dpf(ctx, 5f), Ui.dpf(ctx, 4f)), 0f)
	}

	private fun drawToolFeedback(canvas: Canvas) {
		if (dragging == 12 && strokePage >= 0) {
			val x0 = psx(strokePage, shape0x); val y0 = psy(strokePage, shape0y)
			val x1 = psx(strokePage, shape1x); val y1 = psy(strokePage, shape1y)
			dotPaint.color = Ui.ACCENT
			canvas.drawCircle(x0, y0, Ui.dpf(context, 4f), dotPaint)
			val bw = Ui.dpf(context, 90f); val bh = Ui.dpf(context, 30f)
			canvas.drawRoundRect(RectF(x1 - bw / 2f, y1 - bh / 2f, x1 + bw / 2f, y1 + bh / 2f), Ui.dpf(context, 4f), Ui.dpf(context, 4f), dashPaint)
		}
		if (dragging == 10 && strokePage >= 0) {
			inkPaint.color = toolColour
			inkPaint.strokeWidth = maxOf(1f, penWidth * scaleOf(strokePage))
			val x0 = psx(strokePage, shape0x); val y0 = psy(strokePage, shape0y)
			val x1 = psx(strokePage, shape1x); val y1 = psy(strokePage, shape1y)
			when (shapeKind) {
				0 -> canvas.drawRect(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1), inkPaint)
				1 -> canvas.drawOval(RectF(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)), inkPaint)
				else -> {
					canvas.drawLine(x0, y0, x1, y1, inkPaint)
					if (shapeKind == 3) {
						val ang = Math.atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())
						val len = Ui.dpf(context, 12f)
						for (d in doubleArrayOf(2.6, -2.6)) canvas.drawLine(x1, y1, x1 - (len * Math.cos(ang + d * 0.18)).toFloat() * 1f, y1 - (len * Math.sin(ang + d * 0.18)).toFloat(), inkPaint)
					}
				}
			}
		}
		if (dragging == 4 && stroke.isNotEmpty() && strokePage >= 0) {
			// Freehand highlighter draws at 0.35 × the picked colour's alpha
			// (matching addInk); pen/shape previews use the colour as picked.
			inkPaint.color = if (tool == Tool.HPEN) {
				val a = Color.alpha(toolColour)
				val base = if (a == 0) 255 else a
				(toolColour and 0x00FFFFFF) or (((base * 0.35f).toInt().coerceIn(0, 255)) shl 24)
			} else toolColour
			inkPaint.strokeWidth = maxOf(1f, penWidth * scaleOf(strokePage) * if (tool == Tool.HPEN) 1f else liveScaleSmooth)
			// Incremental preview: the path built so far, plus the tail segment
			// straight to the tip — ink is always under the pen, never smoothed behind it.
			ensureLivePath()
			canvas.drawPath(livePath, inkPaint)
			canvas.drawLine(liveMidX, liveMidY, liveTipX, liveTipY, inkPaint)
		}
		if (dragging == 5) {
			canvas.drawCircle(eraseX, eraseY, Ui.dpf(context, 14f), eraserPaint)
			val ls = annots[erasePage]
			if (eraserPartial && erasePath.size >= 2) {
				path.reset()
				path.moveTo(psx(erasePage, erasePath[0]), psy(erasePage, erasePath[1]))
				var k = 2
				while (k + 1 < erasePath.size) { path.lineTo(psx(erasePage, erasePath[k]), psy(erasePage, erasePath[k + 1])); k += 2 }
				canvas.drawPath(path, eraseTrail)
			}
			if (ls != null && erasePage >= 0 && !eraserPartial) for (an in ls) if (an.id in erasing) {
				val r = annotScreenRect(erasePage, an)
				canvas.drawRect(r, eraserPaint)
			}
		}
		// Hover cursor: eraser ring while the barrel is held (or the eraser tool
		// is active), otherwise a dot the size of the pen nib.
		if (hoverEraserShown) canvas.drawCircle(hoverX, hoverY, Ui.dpf(context, 14f), eraserPaint)
		else if (hoverCursorShown) {
			val r = if (hoverPage >= 0 && pr.size == n * 4) maxOf(1f, penWidth * scaleOf(hoverPage) * liveScaleSmooth / 2f) else Ui.dpf(context, 2f)
			dotPaint.color = toolColour
			canvas.drawCircle(hoverX, hoverY, r, dotPaint)
		}
	}

	private fun drawQuad(canvas: Canvas, p: Int, q: FloatArray, paint: Paint) {
		path.reset()
		path.moveTo(psx(p, q[0]), psy(p, q[1]))
		path.lineTo(psx(p, q[2]), psy(p, q[3]))
		path.lineTo(psx(p, q[6]), psy(p, q[7]))
		path.lineTo(psx(p, q[4]), psy(p, q[5]))
		path.close()
		canvas.drawPath(path, paint)
	}

	private fun drawHandle(canvas: Canvas, x: Float, y: Float, start: Boolean) {
		val r = handleR
		val cx = if (start) x - r else x + r
		val cy = y + r
		canvas.drawCircle(cx, cy, r, handlePaint)
		if (start) canvas.drawRect(cx, y, x, cy, handlePaint) else canvas.drawRect(x, y, cx, cy, handlePaint)
	}

	private fun handleCenter(start: Boolean): Pair<Float, Float>? {
		val sel = selection ?: return null
		val tp = texts[sel.page] ?: return null
		val i = if (start) minOf(sel.a, sel.b) else maxOf(sel.a, sel.b)
		val x = if (start) psx(sel.page, tp.quads[i * 8 + 4]) - handleR else psx(sel.page, tp.quads[i * 8 + 6]) + handleR
		val y = psy(sel.page, tp.quads[i * 8 + (if (start) 5 else 7)]) + handleR
		return Pair(x, y)
	}

	private fun annotScreenRect(p: Int, an: PdfEngine.Annot, whole: Boolean = false): RectF {
		val o = an.obj
		if (o != null && !whole) return RectF(psx(p, o.box.left), psy(p, o.box.top), psx(p, o.box.right), psy(p, o.box.bottom))
		if (an.quads.isNotEmpty()) {
			val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
			for (q in an.quads) for (k in 0 until 4) r.union(psx(p, q[k * 2]), psy(p, q[k * 2 + 1]))
			return r
		}
		return RectF(psx(p, an.rect.left), psy(p, an.rect.top), psx(p, an.rect.right), psy(p, an.rect.bottom))
	}

	private fun clearGhost() {
		ghostShot?.recycle()
		ghostShot = null
		ghostObj = null
		ghostPage = -1
		ghostArmed = false
		removeCallbacks(ghostTimeout)
	}

	/** Screen rectangle → page points on page [p]. */
	private fun toPts(p: Int, r: RectF): RectF {
		val k = scaleOf(p)
		val ox = (pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom
		val oy = (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom
		return RectF((r.left - ox) / k, (r.top - oy) / k, (r.right - ox) / k, (r.bottom - oy) / k)
	}

	private fun startGhost(p: Int, cover: RectF, dest: RectF, shot: Bitmap?, o: Obj?) {
		clearGhost()
		ghostPage = p; ghostCover = cover; ghostDest = dest; ghostShot = shot; ghostObj = o
		postDelayed(ghostTimeout, 900)
	}

	private fun drawGhost(canvas: Canvas) {
		val p = ghostPage
		if (p < 0 || p >= n) return
		coverPaint.color = (paperPaint.color and 0x00FFFFFF) or 0xD8000000.toInt()
		canvas.drawRect(psx(p, ghostCover.left), psy(p, ghostCover.top), psx(p, ghostCover.right), psy(p, ghostCover.bottom), coverPaint)
		val shot = ghostShot
		val o = ghostObj
		if (shot != null) canvas.drawBitmap(shot, null, RectF(psx(p, ghostDest.left), psy(p, ghostDest.top), psx(p, ghostDest.right), psy(p, ghostDest.bottom)), bmPaint)
		else if (o != null) {
			canvas.save()
			val k = scaleOf(p)
			canvas.translate((pr[p * 4] - cr[p * 4] * ps[p] - offX) * zoom, (pr[p * 4 + 1] - cr[p * 4 + 1] * ps[p] - offY) * zoom)
			canvas.scale(k, k)
			Art.draw(canvas, o)
			canvas.restore()
		}
	}

	/** Cuts what the screen shows inside [r] (without selection marks), for dragging an object live. */
	private fun shot(r: RectF): Bitmap? {
		val w = r.width().toInt(); val h = r.height().toInt()
		if (w <= 0 || h <= 0 || w > width * 2 || h > height * 2) return null
		return try {
			val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
			val c = Canvas(bm)
			c.translate(-r.left, -r.top)
			hideOverlays = true
			try { draw(c) } finally { hideOverlays = false }
			bm
		} catch (_: OutOfMemoryError) { null }
	}

	/** The screen as a picture, without selection marks (Screenshot, Capture). */
	fun snapshot(): Bitmap? {
		if (width == 0 || height == 0) return null
		val bm = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) } catch (_: OutOfMemoryError) { return null }
		hideOverlays = true
		try { draw(Canvas(bm)) } finally { hideOverlays = false }
		return bm
	}

	/* ---------- selection: what the reader screen asks for ---------- */

	fun selectionRect(): RectF? {
		if (pr.size != n * 4) return null
		val sel = selection
		if (sel != null) {
			val tp = texts[sel.page] ?: return null
			val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
			for (q in tp.lineQuads(minOf(sel.a, sel.b), maxOf(sel.a, sel.b))) for (k in 0 until 4) r.union(psx(sel.page, q[k * 2]), psy(sel.page, q[k * 2 + 1]))
			return if (r.left > r.right) null else r.apply { offset(screenDx, screenDy) }
		}
		val sa = selectedAnnot ?: return null
		if (sa.first >= n) return null
		val r = annotScreenRect(sa.first, sa.second)
		// Include the arrow (the one being dragged, if any) so the popover anchors outside the whole arrow.
		val ar = (if (dragging == 15 || dragging == 16) editArrow else null) ?: arrowOf(sa.second)
		if (ar != null) arrowScreenRect(sa.first, sa.second, ar)?.let { r.union(it) }
		return r.apply { offset(screenDx, screenDy) }
	}

	fun selectionText(): String {
		val sel = selection ?: return ""
		return texts[sel.page]?.text(minOf(sel.a, sel.b), maxOf(sel.a, sel.b)) ?: ""
	}

	fun selectionQuads(): List<FloatArray> {
		val sel = selection ?: return emptyList()
		return texts[sel.page]?.lineQuads(minOf(sel.a, sel.b), maxOf(sel.a, sel.b)) ?: emptyList()
	}

	fun annotText(): String {
		val sa = selectedAnnot ?: return ""
		if (!sa.second.isMarkup) return sa.second.text
		val tp = texts[sa.first] ?: return ""
		var a = -1
		var last = -1
		for (i in 0 until tp.size) {
			val x = tp.cx(i); val y = tp.cy(i)
			if (sa.second.quads.any { inQuad(it, x, y) }) { if (a < 0) a = i; last = i }
		}
		return if (a >= 0) tp.text(a, last) else ""
	}

	fun clearSelection() {
		if (selection == null && selectedAnnot == null) return
		selection = null
		selectedAnnot = null
		editObj = null
		clearMagnifier()
		invalidate()
		listener?.onSelectionChanged()
	}

	private fun inQuad(q: FloatArray, x: Float, y: Float): Boolean {
		val l = minOf(q[0], q[4]); val r = maxOf(q[2], q[6])
		val t = minOf(q[1], q[3]); val b = maxOf(q[5], q[7])
		return x in l..r && y in t..b
	}

	private fun charAt(tp: PdfEngine.TextPage, x: Float, y: Float, maxDist: Float): Int {
		var best = -1
		var bestD = Float.MAX_VALUE
		for (i in 0 until tp.size) {
			val o = i * 8
			val l = minOf(tp.quads[o], tp.quads[o + 4]); val r = maxOf(tp.quads[o + 2], tp.quads[o + 6])
			val t = minOf(tp.quads[o + 1], tp.quads[o + 3]); val b = maxOf(tp.quads[o + 5], tp.quads[o + 7])
			val dx = if (x < l) l - x else if (x > r) x - r else 0f
			val dy = if (y < t) t - y else if (y > b) y - b else 0f
			val d = dx + dy * 2.5f
			if (d < bestD) { bestD = d; best = i; if (d == 0f) break }
		}
		return if (bestD <= maxDist) best else -1
	}

	private fun isWordChar(cp: Int): Boolean {
		if (Character.isLetterOrDigit(cp)) return true
		val t = Character.getType(cp)
		return t == Character.NON_SPACING_MARK.toInt() || t == Character.COMBINING_SPACING_MARK.toInt() ||
			t == Character.ENCLOSING_MARK.toInt() || cp == 0x200C || cp == 0x200D || cp == '\''.code || cp == 0x2019
	}

	private fun selectWordAt(p: Int, x: Float, y: Float): Boolean {
		val tp = texts[p] ?: return false
		val i = charAt(tp, x, y, 14f)
		if (i < 0) return false
		var a = i
		var b = i
		if (isWordChar(tp.cps[i])) {
			while (a > 0 && tp.line[a - 1] == tp.line[i] && isWordChar(tp.cps[a - 1])) a--
			while (b < tp.size - 1 && tp.line[b + 1] == tp.line[i] && isWordChar(tp.cps[b + 1])) b++
		}
		selectedAnnot = null
		selection = Sel(p, a, b)
		invalidate()
		listener?.onSelectionChanged()
		return true
	}

	private fun needText(p: Int, then: (() -> Unit)? = null) {
		val e = engine ?: return
		if (texts.containsKey(p)) { then?.invoke(); return }
		if (!textAsked.add(p) && then == null) return
		e.textPage(p) { tp -> if (engine === e && tp != null) { texts[p] = tp; then?.invoke(); invalidate() } }
	}

	private fun dragTo(x: Float, y: Float, magnify: Boolean) {
		val sel = selection ?: return
		val tp = texts[sel.page] ?: return
		val pt = toPage(x, y) ?: return
		val i = when {
			pt.first > sel.page -> tp.size - 1
			pt.first < sel.page -> 0
			else -> charAt(tp, pt.second, pt.third, Float.MAX_VALUE)
		}
		if (i < 0) return
		selection = Sel(sel.page, dragAnchor, i)
		if (magnify) showMagnifier(x, y)
		invalidate()
		listener?.onSelectionChanged()
	}

	private fun showMagnifier(x: Float, y: Float) {
		if (Build.VERSION.SDK_INT < 28) return
		try {
			val m = magnifier ?: (if (Build.VERSION.SDK_INT >= 29) Magnifier.Builder(this)
				.setSize(minOf(width, Ui.dp(context, 260f)).coerceAtLeast(1), Ui.dp(context, 112f))
				.setInitialZoom(2.1f).build() else Magnifier(this)).also { magnifier = it }
			val sel = selection
			val tp = sel?.let { texts[it.page] }
			val i = sel?.b ?: -1
			var sourceX = x
			var sourceY = y
			if (sel != null && tp != null && i in 0 until tp.size) {
				val o = i * 8
				sourceX = psx(sel.page, tp.cx(i))
				val top = minOf(tp.quads[o + 1], tp.quads[o + 3])
				val bottom = maxOf(tp.quads[o + 5], tp.quads[o + 7])
				sourceY = psy(sel.page, top + (bottom - top) * 0.35f)
			}
			sourceX = sourceX.coerceIn(0f, maxOf(0f, width - 1f)); sourceY = sourceY.coerceIn(0f, maxOf(0f, height - 1f))
			if (Build.VERSION.SDK_INT >= 29) m.show(sourceX, sourceY, x, maxOf(Ui.dpf(context, 48f), y - Ui.dpf(context, 72f)))
			else m.show(sourceX, sourceY)
		} catch (_: Throwable) { }
	}

	/** Dismisses the magnifier; the class only exists on API 28+, where showMagnifier creates it. */
	private fun clearMagnifier() {
		if (Build.VERSION.SDK_INT >= 28) magnifier?.dismiss()
	}

	/** [o] shifted by a drag delta (page points): box + elbow always, tip unless pinned — mirrors PdfEngine.moveAnnot, so the live preview is what will be saved. */
	private fun movedCopy(o: Obj, dx: Float, dy: Float) = o.copy().apply {
		box.offset(dx, dy)
		if (!elbowX.isNaN()) { elbowX += dx; elbowY += dy }
		if (hasTip && !arrowAnchored) { tipX += dx; tipY += dy }
	}

	/** The arrow of an annotation, whichever host carries it (text boxes keep theirs in the object). */
	private fun arrowOf(an: PdfEngine.Annot): PdfEngine.ArrowVal? {
		val o = an.obj
		if (o != null) return if (o.hasArrow) PdfEngine.ArrowVal(o.arrowMode, o.tipX, o.tipY, o.elbowX, o.elbowY, o.arrowAnchored) else null
		return an.arrow
	}

	/** The rectangle the arrow starts from: the box, else the highlighted words, else the note icon. */
	private fun hostRectOf(an: PdfEngine.Annot): RectF {
		an.obj?.let { return RectF(it.box) }
		if (an.quads.isNotEmpty()) {
			val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
			for (q in an.quads) for (k in 0 until 4) r.union(q[k * 2], q[k * 2 + 1])
			if (r.left <= r.right) return r
		}
		return RectF(an.rect)
	}

	/** The arrow as page points (curves sampled): perimeter start, elbow bend, target with the head. */
	private fun arrowPts(an: PdfEngine.Annot, ar: PdfEngine.ArrowVal, host: RectF = hostRectOf(an)): List<FloatArray> {
		val t = Art.pushOutside(host, ar.tx, ar.ty, 10f)
		val e = if (ar.mode == 0 || ar.ex.isNaN()) {
			val s = Art.edgePoint(host, t[0], t[1]); floatArrayOf((s[0] + t[0]) / 2f, (s[1] + t[1]) / 2f)
		} else Art.pushOutside(host, ar.ex, ar.ey, 22f)
		val s = Art.edgePoint(host, if (ar.mode == 0) t[0] else e[0], if (ar.mode == 0) t[1] else e[1])
		if (ar.mode == 0) return listOf(s, t)
		if (ar.mode == 1) return listOf(s, e, t)
		val pts = ArrayList<FloatArray>()
		for (i in 0..12) {
			val u = i / 12f; val v = 1f - u
			pts.add(floatArrayOf(v * v * s[0] + 2 * v * u * e[0] + u * u * t[0], v * v * s[1] + 2 * v * u * e[1] + u * u * t[1]))
		}
		return pts
	}

	/** Screen rect of an arrow plus its host: popovers anchor outside it, drag covers/shots include it. */
	private fun arrowScreenRect(p: Int, an: PdfEngine.Annot, ar: PdfEngine.ArrowVal): RectF? {
		val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
		for (pt in arrowPts(an, ar)) r.union(psx(p, pt[0]), psy(p, pt[1]))
		val h = hostRectOf(an)
		r.union(psx(p, h.left), psy(p, h.top)); r.union(psx(p, h.right), psy(p, h.bottom))
		return if (r.left <= r.right) r else null
	}

	/** The whole screen rect to cover or cut out for an annotation, arrow included (no static shadow left behind). */
	private fun coverScreenRect(p: Int, an: PdfEngine.Annot): RectF {
		val r = annotScreenRect(p, an, true)
		arrowOf(an)?.let { ar -> arrowScreenRect(p, an, ar)?.let { r.union(it) } }
		r.inset(-Ui.dpf(context, 6f), -Ui.dpf(context, 6f))
		return r
	}

	/** Cover rect over the annotation itself only (not its arrow): the draw filter hides it during drags,
	 *  so this only bridges the first frames and must never white-out the page text around the arrow. */
	private fun hostCoverScreenRect(p: Int, an: PdfEngine.Annot): RectF {
		val r = annotScreenRect(p, an, true)
		r.inset(-Ui.dpf(context, 6f), -Ui.dpf(context, 6f))
		return r
	}

	/** The note under page point (x, y): sticky notes first, then highlights, then pen strokes. */
	private fun annotAt(p: Int, x: Float, y: Float): PdfEngine.Annot? {
		val ls = annots[p] ?: return null
		val slop = Ui.dpf(context, 8f) / scaleOf(p)
		for (an in ls.asReversed()) {
			if (an.hidden) continue
			val o = an.obj
			if (o != null) {
				val b = RectF(o.box)
				b.inset(-slop, -slop)
				if (b.contains(x, y)) return an
			} else if (an.isNote || an.isAttachment) {
				val b = RectF(an.rect); b.inset(-slop, -slop)
				if (b.contains(x, y)) return an
			}
		}
		for (an in ls.asReversed()) {
			if (an.hidden || !an.isMarkup) continue
			if (an.quads.any { q -> x in (minOf(q[0], q[4]) - slop)..(maxOf(q[2], q[6]) + slop) && y in (minOf(q[1], q[3]) - slop)..(maxOf(q[5], q[7]) + slop) }) return an
		}
		// An arrow's line selects its owner (the elbow handle itself is grabbed in startOwnDrag).
		for (an in ls.asReversed()) {
			if (an.hidden) continue
			val ar = arrowOf(an) ?: continue
			val pts = arrowPts(an, ar)
			for (k in 0 until pts.size - 1) if (segDist(x, y, pts[k][0], pts[k][1], pts[k + 1][0], pts[k + 1][1]) <= slop * 1.5f) return an
		}
		for (an in ls.asReversed()) {
			if (an.isInk && nearInk(an, x, y, slop * 1.5f)) return an
			val l = an.line
			if (l != null && segDist(x, y, l[0], l[1], l[2], l[3]) <= slop * 1.5f) return an
			if (an.type == com.artifex.mupdf.fitz.PDFAnnotation.TYPE_SQUARE || an.type == com.artifex.mupdf.fitz.PDFAnnotation.TYPE_CIRCLE) {
				val outer = RectF(an.rect); outer.inset(-slop, -slop)
				val inner = RectF(an.rect); inner.inset(slop * 2, slop * 2)
				if (outer.contains(x, y) && !inner.contains(x, y)) return an
			}
		}
		return null
	}

	private fun widgetAt(p: Int, x: Float, y: Float): PdfEngine.Widget? =
		widgets[p]?.firstOrNull { !it.readOnly && it.rect.contains(x, y) && it.type != com.artifex.mupdf.fitz.PDFWidget.TYPE_SIGNATURE && it.type != com.artifex.mupdf.fitz.PDFWidget.TYPE_BUTTON }

	private fun nearInk(an: PdfEngine.Annot, x: Float, y: Float, d: Float): Boolean {
		for (s in an.ink) {
			var k = 0
			while (k + 3 < s.size) {
				if (segDist(x, y, s[k], s[k + 1], s[k + 2], s[k + 3]) <= d) return true
				k += 2
			}
			if (s.size == 2 && Math.hypot((x - s[0]).toDouble(), (y - s[1]).toDouble()) <= d) return true
		}
		return false
	}

	private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
		val dx = bx - ax; val dy = by - ay
		val l2 = dx * dx + dy * dy
		val t = if (l2 == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0f, 1f)
		val cx = ax + t * dx; val cy = ay + t * dy
		return Math.hypot((px - cx).toDouble(), (py - cy).toDouble()).toFloat()
	}

	private fun selectAnnot(p: Int, an: PdfEngine.Annot) {
		selection = null
		editObj = null
		editArrow = null
		selectedAnnot = Pair(p, an)
		if (an.isMarkup) needText(p)
		invalidate()
		listener?.onSelectionChanged()
	}

	/* ---------- touch ---------- */

	private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
		override fun onDown(e: MotionEvent): Boolean {
			scroller.forceFinished(true)
			flung = false
			return true
		}

		override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
			// A single finger belongs to the active annotation. Once a second finger arrives,
			// the same sequence becomes navigation (pan/zoom) and is allowed through.
			// A rejected palm pointer never navigates.
			if (scaling || rejectedPointers.isNotEmpty() || (annotationGesture && !multiTouch)) return true
			var sx = dx; var sy = dy
			// With a tool active, a one-finger scroll keeps to its main direction so the page does not drift sideways.
			if (tool != Tool.NONE && !multiTouch && e1 != null) {
				if (axisLock == 0) {
					val tx = Math.abs(e2.x - e1.x); val ty = Math.abs(e2.y - e1.y)
					if (maxOf(tx, ty) > Ui.dpf(context, 8f)) axisLock = if (tx > ty * 1.5f) 1 else 2
				}
				if (axisLock == 1) sy = 0f else if (axisLock == 2) sx = 0f
			}
			offX += sx / zoom
			offY += sy / zoom
			clamp()
			moved()
			listener?.onUserScroll()
			return true
		}

		override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
			if (scaling || rejectedPointers.isNotEmpty() || (annotationGesture && !multiTouch)) return true
			if (paged && zoom < 1.02f) {
				flung = true
				val k = Math.floor((offX / width).toDouble()).toInt()
				goToSlot(if (vx < 0) k + 1 else k)
				return true
			}
			val maxX = maxOf(0f, (contentW - visW()) * zoom).toInt()
			val maxY = maxOf(0f, (contentH - visH()) * zoom).toInt()
			scroller.fling((offX * zoom).toInt(), (offY * zoom).toInt(), -vx.toInt(), -vy.toInt(), 0, maxX, 0, maxY)
			postInvalidateOnAnimation()
			return true
		}

		override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
			if (suppressGestureTap || rejectedPointers.isNotEmpty()) return true
			val pt = toPage(e.x, e.y)
			if (marks.isNotEmpty() && onMarkTap != null) {
				val (a, b) = visibleRange()
				val near = Ui.dpf(context, 16f)
				for ((k, m) in marks.withIndex()) {
					if (m.first !in a..b) continue
					val (x, y) = markPoint(m.first, m.second)
					if (Math.hypot((e.x - x).toDouble(), (e.y - y).toDouble()) < near) { onMarkTap?.invoke(k); return true }
				}
			}
			if (pt != null && onBackChip != null) {
				val an = annotAt(pt.first, pt.second, pt.third)
				val cr0 = an?.obj?.let { Art.chipRect(it) }
				if (an != null && cr0 != null && RectF(cr0).apply { inset(-3f, -3f) }.contains(pt.second, pt.third)) { onBackChip?.invoke(pt.first, an); return true }
			}
			if (tool == Tool.NOTE && pt != null && onPageArea(e.x, e.y)) {
				listener?.onPlaceNote(pt.first, pt.second, pt.third)
				return true
			}
			if (selection != null || selectedAnnot != null) {
				val an = pt?.let { annotAt(it.first, it.second, it.third) }
				val sel = selectedAnnot
				// Tapping the box of the selected text box opens it for writing.
				// Notebook exception: no tap-opening at all — the selection bar's Edit/View buttons open things.
				if (!notebookSelectFirstTap && an != null && sel != null && pt != null && sel.first == pt.first && sel.second.id == an.id && an.obj?.isText == true && an.obj.box.contains(pt.second, pt.third)) {
					listener?.onEditSelected(); return true
				}
				if (an != null && pt != null) selectAnnot(pt.first, an) else { clearSelection(); if (!notebookSelectFirstTap && pt != null && !readOnly && tool == Tool.NONE && annots.containsKey(pt.first) && onPageArea(e.x, e.y)) onBlankTap?.invoke(pt.first, pt.second, pt.third) }
				return true
			}
			if (pt != null && !readOnly) {
				val w = widgetAt(pt.first, pt.second, pt.third)
				if (w != null) { listener?.onWidget(pt.first, w); return true }
				val an = annotAt(pt.first, pt.second, pt.third)
				if (an != null && an.isPicture) {
					// Notebook: select first; a second tap (selection branch above) opens it.
					if (notebookSelectFirstTap) selectAnnot(pt.first, an) else listener?.onOpenPicture(pt.first, an)
					return true
				}
				if (an != null) { selectAnnot(pt.first, an); return true }
			}
			val l = linkAt(e.x, e.y)
			if (l != null && !readOnly) { listener?.onLink(l); return true }
			if (!notebookSelectFirstTap && !readOnly && tool == Tool.NONE && pt != null && annots.containsKey(pt.first) && onPageArea(e.x, e.y) && onBlankTap?.invoke(pt.first, pt.second, pt.third) == true) return true
			// Paged layouts: tap the left or right edge to turn the page.
			if (paged && zoom < 1.02f && tool == Tool.NONE) {
				if (e.x < width * 0.22f) { pageBy(-1); return true }
				if (e.x > width * 0.78f) { pageBy(1); return true }
			}
			listener?.onTap()
			return true
		}

		override fun onDoubleTap(e: MotionEvent): Boolean {
			if (rejectedPointers.isNotEmpty()) return true
			// Notebook: double-tap a blank area starts typing (instead of zooming);
			// when direct typing is off the callback declines and zoom proceeds as before.
			if (notebookSelectFirstTap && !readOnly && tool == Tool.NONE) {
				val pt = toPage(e.x, e.y)
				if (pt != null && annotAt(pt.first, pt.second, pt.third) == null && annots.containsKey(pt.first) && onPageArea(e.x, e.y) && onBlankTap?.invoke(pt.first, pt.second, pt.third) == true) return true
			}
			if (selection != null || tool != Tool.NONE) return true
			animateZoom(if (zoom > 1.2f) 1f else 2.2f, e.x, e.y)
			return true
		}

		override fun onLongPress(e: MotionEvent) {
			if (annotationGesture || rejectedPointers.isNotEmpty() || readOnly || scaling || multiTouch || tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.SHAPE || tool == Tool.ERASER || tool == Tool.PLACE) return
			val pt = toPage(e.x, e.y) ?: return
			val (p, x, y) = pt
			val an = annotAt(p, x, y)
			if (an != null) { selectAnnot(p, an); return }
			val sx = e.x
			val sy = e.y
			longPressDrag = true
			needText(p) {
				if (selectWordAt(p, x, y)) {
					performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
					dragAnchor = selection?.a ?: -1
					if (longPressDrag) showMagnifier(sx, sy)
				} else if (onPageArea(sx, sy)) {
					longPressDrag = false
					performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
					listener?.onLongPressEmpty(p, x, y)
				}
			}
		}
	})

	private val scales = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
		override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
			// A palm landing while the stylus writes must not start a pinch
			// (intentional two-finger pinches cancel the drag first, so they pass).
			if (rejectedPointers.isNotEmpty() || (dragging != 0 && isStylusTool(downToolType))) return false
			scaling = true
			lastFocusX = d.focusX; lastFocusY = d.focusY
			zoomAnim?.cancel()
			return true
		}

		override fun onScale(d: ScaleGestureDetector): Boolean {
			// Pan with the fingers too, so a two-finger drag that spreads slightly still scrolls.
			offX -= (d.focusX - lastFocusX) / zoom
			offY -= (d.focusY - lastFocusY) / zoom
			lastFocusX = d.focusX; lastFocusY = d.focusY
			zoomAround(zoom * d.scaleFactor, d.focusX, d.focusY)
			return true
		}

		override fun onScaleEnd(d: ScaleGestureDetector) {
			scaling = false
		}
	})

	private fun zoomAround(z: Float, fx: Float, fy: Float) {
		val nz = z.coerceIn(1f, 6f)
		val bx = offX + fx / zoom
		val by = offY + fy / zoom
		zoom = nz
		offX = bx - fx / zoom
		offY = by - fy / zoom
		clamp()
		moved()
	}

	private fun animateZoom(target: Float, fx: Float, fy: Float) {
		zoomAnim?.cancel()
		val from = zoom
		zoomAnim = ValueAnimator.ofFloat(0f, 1f).apply {
			duration = 220
			addUpdateListener { v -> zoomAround(from + (target - from) * (v.animatedValue as Float), fx, fy) }
			start()
		}
	}

	private fun linkAt(x: Float, y: Float): PdfEngine.PLink? {
		val pt = toPage(x, y) ?: return null
		val ls = links[pt.first] ?: return null
		val slop = Ui.dpf(context, 4f) / scaleOf(pt.first)
		return ls.firstOrNull { RectF(it.bounds).apply { inset(-slop, -slop) }.contains(pt.second, pt.third) }
	}

	/** Starts a drag that belongs to us (handles, tools, moving a note), or returns false. */
	private fun startOwnDrag(ev: MotionEvent): Boolean {
		val grab = Ui.dpf(context, 26f)
		// Selection handles.
		val sel = selection
		val hs0 = handleCenter(true)
		val he0 = handleCenter(false)
		if (sel != null && hs0 != null && he0 != null) {
			val ds = Math.hypot((ev.x - hs0.first).toDouble(), (ev.y - hs0.second).toDouble())
			val de = Math.hypot((ev.x - he0.first).toDouble(), (ev.y - he0.second).toDouble())
			if (minOf(ds, de) < grab) {
				dragging = if (ds < de) 1 else 2
				dragAnchor = if (dragging == 1) maxOf(sel.a, sel.b) else minOf(sel.a, sel.b)
				return true
			}
		}
		// A selected object's handles (width, picture corner), or dragging a selected object.
		val sa = selectedAnnot
		if (sa != null) {
			val p = sa.first
			// Arrow handles first to touch: elbow (15) before target (16), before anything else.
			val ar0 = arrowOf(sa.second)
			if (ar0 != null) {
				val host = hostRectOf(sa.second)
				val t = Art.pushOutside(host, ar0.tx, ar0.ty, 10f)
				val e = if (ar0.mode == 0 || ar0.ex.isNaN()) {
					val s = Art.edgePoint(host, t[0], t[1]); floatArrayOf((s[0] + t[0]) / 2f, (s[1] + t[1]) / 2f)
				} else Art.pushOutside(host, ar0.ex, ar0.ey, 22f)
				if (Math.hypot((ev.x - psx(p, e[0])).toDouble(), (ev.y - psy(p, e[1])).toDouble()) < grab) {
					dragging = 15; editArrow = ar0.copy(); beginDragFilter(sa.second.id); return true
				}
				if (Math.hypot((ev.x - psx(p, t[0])).toDouble(), (ev.y - psy(p, t[1])).toDouble()) < grab) {
					dragging = 16; editArrow = ar0.copy(); beginDragFilter(sa.second.id); return true
				}
			}
			val o = sa.second.obj
			if (o != null && !o.locked) {
				if (o.isText && Math.hypot((ev.x - psx(p, o.box.right)).toDouble(), (ev.y - psy(p, (o.box.top + o.box.bottom) / 2f)).toDouble()) < grab) {
					dragging = 8; editObj = o.copy(); beginDragFilter(sa.second.id); return true
				}
				if ((o.kind == Obj.PICTURE || o.kind == Obj.STAMP) && Math.hypot((ev.x - psx(p, o.box.right)).toDouble(), (ev.y - psy(p, o.box.bottom)).toDouble()) < grab) {
					dragging = 9; editObj = o.copy(); beginDragFilter(sa.second.id)
					dragShot?.recycle(); dragShot = shot(annotScreenRect(p, sa.second))
					return true
				}
			}
			if (o == null && sa.second.resizable) {
				val r = annotScreenRect(p, sa.second)
				if (Math.hypot((ev.x - r.right).toDouble(), (ev.y - r.bottom).toDouble()) < grab) {
					dragging = 11; beginDragFilter(sa.second.id)
					resizeFrom = RectF(sa.second.rect)
					resizeTo = RectF(sa.second.rect)
					dragShot?.recycle(); dragShot = shot(r)
					return true
				}
			}
			if (sa.second.movable) {
				val r = annotScreenRect(p, sa.second)
				r.inset(-Ui.dpf(context, 6f), -Ui.dpf(context, 6f))
				if (r.contains(ev.x, ev.y)) {
					dragging = 6; moveDx = 0f; moveDy = 0f
					beginDragFilter(sa.second.id)
					toPage(ev.x, ev.y)?.let { gp -> val ref = hostRectOf(sa.second); grabOffX = gp.second - ref.left; grabOffY = gp.third - ref.top }
					// Cut the object out of the screen so it can follow the finger — except arrow hosts:
					// a text box with arrow is drawn live from this snapshot (its shot would span
					// box+arrow and carry the PDF behind it), and a note's shot is host-only (its
					// arrow is drawn live by drawArrowOverlay).
					editObj = if (o != null && o.hasArrow) o.copy() else null
					if (editObj == null) {
						val whole = if (o == null && arrowOf(sa.second) != null) hostCoverScreenRect(p, sa.second) else coverScreenRect(p, sa.second)
						dragShotRect = whole
						dragShot?.recycle(); dragShot = shot(whole)
					} else {
						dragShot?.recycle(); dragShot = null
					}
					return true
				}
			}
		}
		val pt = toPage(ev.x, ev.y) ?: return false
		if (fingerNav) return false
		when (tool) {
			Tool.HIGHLIGHTER, Tool.SELECT -> {
				val tp = texts[pt.first]
				if (tp == null) { needText(pt.first); return false }
				val i = charAt(tp, pt.second, if (tool == Tool.SELECT) pt.third - 4f else pt.third, if (tool == Tool.SELECT) 22f else 12f)
				if (i < 0) return false
				if (tool == Tool.HIGHLIGHTER && ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
					// Finger down with the highlighter on: wait for direction — horizontal highlights
					// (even across lines), vertical scrolls the page instead (ownMove 17 decides).
					hlPendPage = pt.first; hlPendChar = i
					dragging = 17
					return true
				}
				selectedAnnot = null
				selection = Sel(pt.first, i, i)
				dragAnchor = i
				dragging = 3
				return true
			}
			Tool.PEN, Tool.HPEN -> {
				if (!onPageArea(ev.x, ev.y)) return false
				if (selectedAnnot != null) { selectedAnnot = null; listener?.onSelectionChanged() }
				// Wrong-end pen, or barrel held as the tip lands: erase until the
				// button is released (the mid-stroke switch is in ACTION_MOVE).
				if (ev.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || stylusButtonDown(ev)) {
					buttonErasing = ev.getToolType(0) != MotionEvent.TOOL_TYPE_ERASER
					beginEraseAt(ev.x, ev.y, pt.first)
					return true
				}
				stroke = arrayListOf(pt.second, pt.third)
				strokePage = pt.first
				strokeByFinger = ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
				beginLiveStroke(ev.x, ev.y)
				dragging = 4
				return true
			}
			Tool.SHAPE -> {
				if (!onPageArea(ev.x, ev.y)) return false
				if (selectedAnnot != null) { selectedAnnot = null; listener?.onSelectionChanged() }
				strokePage = pt.first
				shape0x = pt.second; shape0y = pt.third; shape1x = pt.second; shape1y = pt.third
				dragging = 10
				return true
			}
			Tool.PLACE -> {
				if (!onPageArea(ev.x, ev.y)) return false
				strokePage = pt.first
				shape0x = pt.second; shape0y = pt.third; shape1x = pt.second; shape1y = pt.third
				dragging = 12
				return true
			}
			Tool.ERASER -> {
				buttonErasing = false
				beginEraseAt(ev.x, ev.y, pt.first)
				return true
			}
			else -> return false
		}
	}

	private fun eraseAt(x: Float, y: Float) {
		eraseX = x; eraseY = y
		val pt = toPage(x, y) ?: return
		if (pt.first != erasePage) return
		if (eraserPartial) { erasePath.add(pt.second); erasePath.add(pt.third); return }
		val ls = annots[erasePage] ?: return
		val slop = Ui.dpf(context, 14f) / scaleOf(erasePage)
		for (an in ls) if (an.isInk && nearInk(an, pt.second, pt.third, slop)) erasing.add(an.id)
	}

	/** Barrel (or second stylus button) held in this event. */
	private fun stylusButtonDown(ev: MotionEvent): Boolean =
		ev.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0

	/** Starts an erase drag at a screen point on [page]. */
	private fun beginEraseAt(x: Float, y: Float, page: Int) {
		erasing.clear()
		erasePath.clear()
		erasePage = page
		dragging = 5
		eraseAt(x, y)
	}

	/** Saves the live pen segment and clears it. Also used mid-gesture when the
	 *  barrel button switches pen to eraser, so [ownUp] just calls this too. */
	private fun finishStrokeSegment() {
		// Land the saved stroke under the tip: the last sample may sit closer
		// than the acceptance spacing to the last accepted point. (Only for a
		// real stroke — a tap must stay a single point for the select path.)
		if (stroke.size >= 4 && strokePage >= 0 && pr.size == n * 4) {
			val (tx, ty) = strokePagePoint(liveTipX, liveTipY, strokePage)
			val s = scaleOf(strokePage)
			val last = stroke.size
			if (Math.hypot(((tx - stroke[last - 2]) * s).toDouble(), ((ty - stroke[last - 1]) * s).toDouble()) >= 0.5f) {
				stroke.add(tx); stroke.add(ty)
			}
		}
		// A tap (no drag) on something already there selects it, so it can be moved, resized or deleted.
		val hit = if (stroke.size == 2) toPage(downX, downY)?.let { pt -> annotAt(pt.first, pt.second, pt.third)?.let { Pair(pt.first, it) } } else null
		if (hit != null) { selectAnnot(hit.first, hit.second); stroke = ArrayList() }
		else if (stroke.size >= 2 && strokePage >= 0) {
			val f = if (stroke.size == 2) floatArrayOf(stroke[0], stroke[1], stroke[0] + 0.5f, stroke[1] + 0.5f) else stroke.toFloatArray()
			listener?.onStroke(strokePage, f, tool == Tool.HPEN, strokeByFinger, if (tool == Tool.HPEN) 1f else liveScaleSmooth)
		}
		stroke = ArrayList()
		endLiveStroke()
		strokeByFinger = false
	}

	/** Saves the live erase segment and clears it (see [finishStrokeSegment]). */
	private fun finishEraseSegment() {
		if (eraserPartial) { if (erasePath.size >= 2 && erasePage >= 0) listener?.onErasePartial(erasePage, erasePath.toFloatArray(), Ui.dpf(context, 14f) / scaleOf(erasePage)) }
		else if (erasing.isNotEmpty()) listener?.onErase(erasePage, erasing.toList())
		erasePath.clear()
		erasing.clear()
		buttonErasing = false
	}

	/** Barrel pressed mid-stroke: save the pen segment, erase from here until release. */
	private fun switchPenToErase(x: Float, y: Float) {
		val p = strokePage
		if (p < 0) return
		finishStrokeSegment()
		beginEraseAt(x, y, p)
		buttonErasing = true
	}

	/** Barrel released mid-erase: save the erase segment, resume the pen from here. */
	private fun switchEraseToPen(x: Float, y: Float) {
		val p = erasePage
		if (p < 0 || pr.size != n * 4) return
		val (sx, sy) = strokePagePoint(x, y, p)
		finishEraseSegment()
		stroke = arrayListOf(sx, sy)
		strokePage = p
		strokeByFinger = false
		beginLiveStroke(x, y)
		dragging = 4
	}

	/** Every sample of pointer [pointerIndex] in [ev] in order: the batched history
	 *  first, then the current point. A stylus at 120–240 Hz delivers several
	 *  samples per MOVE; using only the latest one (the old behaviour) drops most
	 *  of them and strokes look angular. The index matters when a rejected palm
	 *  is also down: pointer 0 may be the palm, not the pen. */
	private fun forEachSample(ev: MotionEvent, pointerIndex: Int = 0, f: (Float, Float, Float, Float) -> Unit) {
		if (pointerIndex !in 0 until ev.pointerCount) return
		// MotionEvent historical getters take (pointerIndex, historyIndex): pointer first.
		for (i in 0 until ev.historySize) f(
			ev.getHistoricalX(pointerIndex, i), ev.getHistoricalY(pointerIndex, i),
			ev.getHistoricalAxisValue(MotionEvent.AXIS_PRESSURE, pointerIndex, i),
			ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIndex, i)
		)
		f(
			ev.getX(pointerIndex), ev.getY(pointerIndex),
			ev.getAxisValue(MotionEvent.AXIS_PRESSURE, pointerIndex),
			ev.getAxisValue(MotionEvent.AXIS_TILT, pointerIndex)
		)
	}

	/** Index of the pointer that owns the current drag ([downPointerId]), or 0 if absent. */
	private fun activeIndex(ev: MotionEvent): Int {
		val i = ev.findPointerIndex(downPointerId)
		return if (i >= 0) i else 0
	}

	/** A single-pointer DOWN for pointer [idx] of [ev], so [startOwnDrag] (which
	 *  reads pointer 0) can adopt a stylus that landed second, over a resting palm.
	 *  Caller recycles the result. */
	private fun singlePointerDown(ev: MotionEvent, idx: Int): MotionEvent {
		val props = arrayOf(MotionEvent.PointerProperties().apply {
			id = ev.getPointerId(idx)
			toolType = ev.getToolType(idx)
		})
		val coords = arrayOf(MotionEvent.PointerCoords().apply {
			x = ev.getX(idx); y = ev.getY(idx)
			pressure = ev.getPressure(idx)
			size = ev.getSize(idx)
			touchMajor = ev.getTouchMajor(idx); touchMinor = ev.getTouchMinor(idx)
		})
		return MotionEvent.obtain(ev.downTime, ev.eventTime, MotionEvent.ACTION_DOWN, 1, props, coords, ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision, ev.deviceId, ev.edgeFlags, ev.source, 0)
	}

	/** Page point for a screen sample on page [p] (the ownMove transform, without a nearest-page search). */
	private fun strokePagePoint(x: Float, y: Float, p: Int): Pair<Float, Float> =
		Pair(cr[p * 4] + (offX + x / zoom - pr[p * 4]) / ps[p], cr[p * 4 + 1] + (offY + y / zoom - pr[p * 4 + 1]) / ps[p])

	/** Starts the live preview at a screen point (pen down). */
	private fun beginLiveStroke(x: Float, y: Float) {
		livePath.reset()
		livePath.moveTo(x, y)
		liveAccX = x; liveAccY = y
		liveMidX = x; liveMidY = y
		liveTipX = x; liveTipY = y
		liveOffX = offX; liveOffY = offY; liveZoom = zoom
		pressureSum = 0f; tiltSum = 0f; pressureCount = 0; liveScaleSmooth = 1f
	}

	/** Width factor from the running pressure/tilt means (stylus only; 1 otherwise):
	 *  harder press = wider, leaning tip = slightly wider, like a felt nib. */
	private fun liveWidthScale(): Float {
		if (!isStylusTool(downToolType) || pressureCount == 0) return 1f
		val mp = pressureSum / pressureCount
		val mt = tiltSum / pressureCount
		val ps = (0.6f + 0.9f * mp).coerceIn(0.65f, 1.5f)
		val ts = 1f + 0.3f * (mt / 45f).coerceIn(0f, 1f)
		return (ps * ts).coerceIn(0.6f, 1.6f)
	}

	private fun endLiveStroke() { livePath.reset() }

	/** Feeds one sample into the live stroke: extends [livePath] by a midpoint
	 *  quadratic when the sample is far enough from the last accepted one, and
	 *  always moves the tip, so the drawn tail stays under the pen. Samples off
	 *  the stroke's page are ignored, as before. */
	private fun appendStrokeSample(x: Float, y: Float, pressure: Float, tilt: Float) {
		val p = strokePage
		if (p < 0 || stroke.size < 2 || pr.size != n * 4) return
		val bx = offX + x / zoom
		val by = offY + y / zoom
		if (bx < pr[p * 4] || bx > pr[p * 4 + 2] || by < pr[p * 4 + 1] || by > pr[p * 4 + 3]) return
		liveTipX = x; liveTipY = y
		val (px, py) = strokePagePoint(x, y, p)
		val s = scaleOf(p)
		val last = stroke.size
		if (Math.hypot(((px - stroke[last - 2]) * s).toDouble(), ((py - stroke[last - 1]) * s).toDouble()) < 1.5f) return
		val mx = (liveAccX + x) / 2f
		val my = (liveAccY + y) / 2f
		livePath.quadTo(liveAccX, liveAccY, mx, my)
		liveMidX = mx; liveMidY = my
		liveAccX = x; liveAccY = y
		stroke.add(px); stroke.add(py)
		if (isStylusTool(downToolType)) {
			pressureSum += pressure; tiltSum += tilt; pressureCount++
			val target = liveWidthScale()
			liveScaleSmooth += (target - liveScaleSmooth) * 0.2f
		}
	}

	/** Rebuilds [livePath] from the accepted points if the view moved/zoomed mid-stroke
	 *  (it is built in screen coords; normally the geometry cannot change while writing). */
	private fun ensureLivePath() {
		if (liveOffX == offX && liveOffY == offY && liveZoom == zoom) return
		liveOffX = offX; liveOffY = offY; liveZoom = zoom
		livePath.reset()
		val p = strokePage
		if (p < 0 || stroke.size < 2) return
		var ax = psx(p, stroke[0]); var ay = psy(p, stroke[1])
		livePath.moveTo(ax, ay)
		liveMidX = ax; liveMidY = ay
		var k = 2
		while (k + 1 < stroke.size) {
			val sx = psx(p, stroke[k]); val sy = psy(p, stroke[k + 1])
			val mx = (ax + sx) / 2f; val my = (ay + sy) / 2f
			livePath.quadTo(ax, ay, mx, my)
			liveMidX = mx; liveMidY = my
			ax = sx; ay = sy
			k += 2
		}
		liveAccX = ax; liveAccY = ay
		liveTipX = ax; liveTipY = ay
	}

	private fun ownMove(ev: MotionEvent) {
		when (dragging) {
			1, 2 -> dragTo(ev.x, ev.y - handleR * 1.6f, true)
			3 -> dragTo(ev.x, ev.y, true)
			17 -> {
				// Highlighter finger drag: decide by dominant direction (same 1.5x rule as scroll axis-lock).
				val tx = Math.abs(ev.x - downX); val ty = Math.abs(ev.y - downY)
				val m = maxOf(tx, ty)
				if (m > Ui.dpf(context, 8f)) {
					val far = m > Ui.dpf(context, 48f)
					if (tx > ty * 1.5f || (far && tx >= ty)) {
						selectedAnnot = null
						selection = Sel(hlPendPage, hlPendChar, hlPendChar)
						dragAnchor = hlPendChar
						hlPendChar = -1
						dragging = 3
						dragTo(ev.x, ev.y, true)
						listener?.onSelectionChanged()
					} else if (ty > tx * 1.5f || far) {
						// Vertical: hand the gesture back to scrolling, no highlight starts.
						dragging = 0; hlPendChar = -1
						annotationGesture = false; suppressGestureTap = false
						parent?.requestDisallowInterceptTouchEvent(false)
					}
				}
			}
			4 -> {
				// Consume every batched sample; remember the old tail so its strip
				// (plus the new tail's) is all that gets redrawn below.
				val oldMidX = liveMidX; val oldMidY = liveMidY
				val oldTipX = liveTipX; val oldTipY = liveTipY
				forEachSample(ev, activeIndex(ev)) { x, y, p, t -> appendStrokeSample(x, y, p, t) }
				val pad = (if (strokePage >= 0) penWidth * scaleOf(strokePage) / 2f * (if (tool == Tool.HPEN) 1f else liveScaleSmooth) * 1.25f else 2f) + Ui.dpf(context, 4f)
				strokeDirty.set(
					minOf(minOf(oldMidX, oldTipX), minOf(liveMidX, liveTipX)) - pad,
					minOf(minOf(oldMidY, oldTipY), minOf(liveMidY, liveTipY)) - pad,
					maxOf(maxOf(oldMidX, oldTipX), maxOf(liveMidX, liveTipX)) + pad,
					maxOf(maxOf(oldMidY, oldTipY), maxOf(liveMidY, liveTipY)) + pad
				)
			}
			5 -> forEachSample(ev, activeIndex(ev)) { x, y, p, t -> eraseAt(x, y) }
			6 -> { moveDx = ev.x - downX; moveDy = ev.y - downY; listener?.onSelectionChanged() }
			15, 16 -> {
				val sa = selectedAnnot ?: return
				val ar = editArrow ?: return
				val pt = toPage(ev.x, ev.y) ?: return
				if (pt.first != sa.first) return
				val host = hostRectOf(sa.second)
				val pushed = Art.pushOutside(host, pt.second, pt.third, if (dragging == 15) 22f else 10f)
				if (dragging == 15) {
					ar.ex = pushed[0]; ar.ey = pushed[1]
					if (ar.mode == 0) ar.mode = 1 // pulling the elbow off a straight arrow bends it (elbow first)
				} else { ar.tx = pushed[0]; ar.ty = pushed[1] }
				listener?.onSelectionChanged() // keep the popover anchored outside the growing arrow
			}
			8 -> {
				val sa = selectedAnnot ?: return
				val o = editObj ?: return
				val px = cr[sa.first * 4] + (offX + ev.x / zoom - pr[sa.first * 4]) / ps[sa.first]
				o.box.right = maxOf(o.box.left + 30f, px)
				Art.fit(o)
			}
			9 -> {
				val sa = selectedAnnot ?: return
				val o = editObj ?: return
				val px = cr[sa.first * 4] + (offX + ev.x / zoom - pr[sa.first * 4]) / ps[sa.first]
				val asp = sa.second.obj?.let { it.box.height() / maxOf(1f, it.box.width()) } ?: 1f
				val w = maxOf(24f, px - o.box.left)
				o.box.right = o.box.left + w
				o.box.bottom = o.box.top + w * asp
			}
			10, 12 -> {
				val pt = toPage(ev.x, ev.y) ?: return
				if (pt.first == strokePage) { shape1x = pt.second; shape1y = pt.third }
			}
			11 -> {
				val sa = selectedAnnot ?: return
				val px = cr[sa.first * 4] + (offX + ev.x / zoom - pr[sa.first * 4]) / ps[sa.first]
				val py = cr[sa.first * 4 + 1] + (offY + ev.y / zoom - pr[sa.first * 4 + 1]) / ps[sa.first]
				val w = maxOf(8f, px - resizeFrom.left)
				val h = maxOf(8f, py - resizeFrom.top)
				if (sa.second.type == com.artifex.mupdf.fitz.PDFAnnotation.TYPE_LINE) { resizeTo.right = resizeFrom.left + w; resizeTo.bottom = resizeFrom.top + h }
				else {
					// Keep the proportions of strokes and shapes.
					val k = maxOf(w / maxOf(0.1f, resizeFrom.width()), h / maxOf(0.1f, resizeFrom.height()))
					resizeTo.right = resizeFrom.left + resizeFrom.width() * k
					resizeTo.bottom = resizeFrom.top + resizeFrom.height() * k
				}
			}
		}
		// Writing redraws only the tail strip (vsync-aligned); everything else keeps
		// the full invalidate it had before.
		if (dragging == 4 && width > 0 && stroke.isNotEmpty()) {
			val l = maxOf(0, strokeDirty.left.toInt())
			val t = maxOf(0, strokeDirty.top.toInt())
			val r = minOf(width, strokeDirty.right.toInt() + 1)
			val b = minOf(height, strokeDirty.bottom.toInt() + 1)
			if (r > l && b > t) postInvalidateOnAnimation(l, t, r, b) else invalidate()
		} else invalidate()
	}

	private fun ownUp() {
		val d = dragging
		dragging = 0
		clearMagnifier()
		when (d) {
			17 -> {
				// Never decided (a tap): select the annotation under the finger, else highlight the one letter.
				val hit = toPage(downX, downY)?.let { pt -> annotAt(pt.first, pt.second, pt.third)?.let { Pair(pt.first, it) } }
				if (hit != null) selectAnnot(hit.first, hit.second)
				else if (hlPendChar >= 0) {
					selection = Sel(hlPendPage, hlPendChar, hlPendChar)
					val q = selectionQuads()
					selection = null
					if (q.isNotEmpty()) listener?.onHighlighterDone(hlPendPage, q)
				}
				hlPendChar = -1
			}
			3 -> {
				val s = selection
				val q = selectionQuads()
				if (tool == Tool.SELECT) { invalidate(); listener?.onSelectionChanged(); return }
				selection = null
				// A tap (no drag) on a highlight selects it instead of marking one letter.
				val tapped = s != null && s.a == s.b && Math.hypot((lastUpX - downX).toDouble(), (lastUpY - downY).toDouble()) < Ui.dpf(context, 8f)
				val hit = if (tapped) toPage(downX, downY)?.let { pt -> annotAt(pt.first, pt.second, pt.third)?.let { Pair(pt.first, it) } } else null
				if (hit != null) selectAnnot(hit.first, hit.second)
				else if (s != null && q.isNotEmpty()) listener?.onHighlighterDone(s.page, q)
			}
			4 -> finishStrokeSegment()
			5 -> finishEraseSegment()
			10 -> {
				val big = Math.hypot(((shape1x - shape0x) * scaleOf(strokePage)).toDouble(), ((shape1y - shape0y) * scaleOf(strokePage)).toDouble()) > Ui.dpf(context, 8f)
				if (big) listener?.onShape(strokePage, shapeKind, shape0x, shape0y, shape1x, shape1y)
				else annotAt(strokePage, shape0x, shape0y)?.let { selectAnnot(strokePage, it) }
			}
			12 -> {
				val moved = Math.hypot(((shape1x - shape0x) * scaleOf(strokePage)).toDouble(), ((shape1y - shape0y) * scaleOf(strokePage)).toDouble()) > Ui.dpf(context, 16f)
				listener?.onPlace(strokePage, shape0x, shape0y, shape1x, shape1y, moved)
			}
			11 -> {
				val sa = selectedAnnot
				if (sa != null && (Math.abs(resizeTo.width() - resizeFrom.width()) > 0.5f || Math.abs(resizeTo.height() - resizeFrom.height()) > 0.5f)) {
					val cover = toPts(sa.first, hostCoverScreenRect(sa.first, sa.second))
					startGhost(sa.first, cover, RectF(resizeTo), dragShot, null)
					dragShot = null
					listener?.onResize(sa.first, sa.second.id, RectF(resizeFrom), RectF(resizeTo))
				}
			}
			6 -> {
				val sa = selectedAnnot
				val slop = Ui.dpf(context, 6f)
				if (sa != null && (Math.abs(moveDx) > slop || Math.abs(moveDy) > slop)) {
					val up = toPage(lastUpX, lastUpY)
					val area = up?.let { pageArea(it.first) }
					if (up != null && area != null && up.first != sa.first && up.second in area.left..area.right && up.third in area.top..area.bottom) {
						// Dropped on another visible page (continuous scroll): move it there, same grab offset.
						startGhost(sa.first, toPts(sa.first, hostCoverScreenRect(sa.first, sa.second)), RectF(), null, null)
						listener?.onMoveAnnotAcross(sa.first, sa.second.id, up.first, up.second - grabOffX, up.third - grabOffY)
					} else {
						val s = scaleOf(sa.first)
						val cover = toPts(sa.first, hostCoverScreenRect(sa.first, sa.second))
						val live = editObj
						if (live != null) {
							// Live-dragged text box with arrow: bridge with the drawn object itself
							// (mode 8 precedent), never the screen-crop bitmap.
							startGhost(sa.first, cover, RectF(), null, movedCopy(live, moveDx / s, moveDy / s))
						} else {
							val dest = RectF(dragShotRect); dest.offset(moveDx, moveDy)
							startGhost(sa.first, cover, toPts(sa.first, dest), dragShot, null)
							dragShot = null
						}
						listener?.onMoveAnnot(sa.first, sa.second.id, moveDx / s, moveDy / s)
					}
				}
				editObj = null
				moveDx = 0f; moveDy = 0f
			}
			15, 16 -> {
				// No ghost/cover here: the live preview already showed the arrow, and covering its
				// span would white-out the page text underneath.
				val sa = selectedAnnot
				val ar = editArrow
				if (sa != null && ar != null) listener?.onArrowChange(sa.first, sa.second.id, ar.copy())
			}
			8, 9 -> {
				val sa = selectedAnnot
				val o = editObj
				if (sa != null && o != null) {
					val cover = toPts(sa.first, hostCoverScreenRect(sa.first, sa.second))
					if (d == 9) { startGhost(sa.first, cover, RectF(o.box), dragShot, null); dragShot = null }
					else startGhost(sa.first, cover, RectF(), null, o.copy())
					listener?.onObjChange(sa.first, sa.second.id, o)
				}
			}
		}
		if (d == 6 || d == 9 || d == 11) { dragShot?.recycle(); dragShot = null }
		if (d == 15 || d == 16) editArrow = null
		endDragFilter()
		invalidate()
		listener?.onSelectionChanged()
	}

	override fun onTouchEvent(ev: MotionEvent): Boolean {
		when (ev.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				onTouchStart?.invoke()
				settled = false
				removeCallbacks(settle)
				longPressDrag = false
				multiTouch = false
				annotationGesture = false
				suppressGestureTap = false
				axisLock = 0
				hlPendChar = -1; hlPendPage = -1
				val tt = ev.getToolType(0)
				if (isStylusTool(tt)) Store.setStylusSeen(context, true)
				fingerNav = Store.stylusSeen(context) && tt == MotionEvent.TOOL_TYPE_FINGER &&
					(tool == Tool.HIGHLIGHTER || tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.SHAPE || tool == Tool.ERASER)
				downPointerId = ev.getPointerId(0)
				downToolType = tt
				rejectedPointers.clear()
				buttonHeld = stylusButtonDown(ev)
				buttonErasing = false
				hoverTapCandidate = false
				hoverEraserShown = false; hoverCursorShown = false
				downX = ev.x; downY = ev.y
				if (startOwnDrag(ev)) {
					annotationGesture = true
					suppressGestureTap = true
					parent?.requestDisallowInterceptTouchEvent(true)
					listener?.onSelectionChanged()
					invalidate()
				}
			}
			MotionEvent.ACTION_POINTER_DOWN -> {
				val idx = ev.actionIndex
				val pid = ev.getPointerId(idx)
				val tt = ev.getToolType(idx)
				if (isStylusTool(tt)) Store.setStylusSeen(context, true)
				when {
					// Stylus lands over finger(s) already down (a resting palm):
					// reject those pointers and adopt the stylus as the writer.
					isStylusTool(tt) && !isStylusTool(downToolType) &&
						(tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.ERASER) -> {
						if (dragging != 0) {
							if (dragging == 3) selection = null
							dragging = 0
							stroke.clear(); erasePath.clear(); erasing.clear()
							endLiveStroke()
							dragShot?.recycle(); dragShot = null; editObj = null; editArrow = null; hlPendChar = -1; endDragFilter()
						}
						for (i in 0 until ev.pointerCount) {
							val id = ev.getPointerId(i)
							if (id != pid) rejectedPointers.add(id)
						}
						downPointerId = pid
						downToolType = tt
						fingerNav = false
						downX = ev.getX(idx); downY = ev.getY(idx)
						val syn = singlePointerDown(ev, idx)
						val started: Boolean
						try { started = startOwnDrag(syn) } finally { syn.recycle() }
						if (started) {
							annotationGesture = true
							suppressGestureTap = true
							parent?.requestDisallowInterceptTouchEvent(true)
							listener?.onSelectionChanged()
							invalidate()
						}
					}
					// Palm lands while the stylus is down: ignore this pointer —
					// the stroke continues, and it never counts as multi-touch.
					tt == MotionEvent.TOOL_TYPE_FINGER && isStylusTool(downToolType) -> {
						rejectedPointers.add(pid)
					}
					else -> {
						multiTouch = true
						// A second finger cancels the current one-finger edit/annotation drag. The
						// detectors have received the original DOWN, so they can take over for pan/pinch.
						if (dragging != 0) {
							if (dragging == 3) selection = null
							dragging = 0
							stroke.clear(); erasePath.clear(); erasing.clear()
							endLiveStroke()
							dragShot?.recycle(); dragShot = null; editObj = null; editArrow = null; hlPendChar = -1; endDragFilter()
							invalidate()
						}
					}
				}
			}
			MotionEvent.ACTION_POINTER_UP -> {
				val idx = ev.actionIndex
				val pid = ev.getPointerId(idx)
				if (pid in rejectedPointers) {
					rejectedPointers.remove(pid)
				} else if (pid == downPointerId && dragging != 0) {
					// The writing pointer lifted while a rejected palm is still
					// down: finish the drag with this pointer's own samples.
					lastUpX = ev.getX(idx); lastUpY = ev.getY(idx)
					if (dragging == 4) forEachSample(ev, idx) { x, y, p, t -> appendStrokeSample(x, y, p, t) }
					else if (dragging == 5) forEachSample(ev, idx) { x, y, p, t -> eraseAt(x, y) }
					ownUp()
					annotationGesture = false
					suppressGestureTap = false
					parent?.requestDisallowInterceptTouchEvent(false)
					// The active pointer is gone (only rejected palm remains): forget
					// it, so a fresh stylus landing re-adopts instead of being ignored.
					downPointerId = -1
					downToolType = MotionEvent.TOOL_TYPE_UNKNOWN
					buttonHeld = false; buttonErasing = false
				}
				// Other pointers lifting: the detectors track them; flags reset on final UP.
			}
			MotionEvent.ACTION_MOVE -> {
				if (dragging != 0) {
					// Barrel pressed/released mid-stroke switches pen <-> eraser.
					if (isStylusTool(downToolType)) {
						val held = stylusButtonDown(ev)
						val idx = activeIndex(ev)
						if (dragging == 4 && held && !buttonHeld && (tool == Tool.PEN || tool == Tool.HPEN)) switchPenToErase(ev.getX(idx), ev.getY(idx))
						else if (dragging == 5 && buttonErasing && !held && buttonHeld) switchEraseToPen(ev.getX(idx), ev.getY(idx))
						buttonHeld = held
					}
					ownMove(ev)
				}
				else if (longPressDrag && selection != null && dragAnchor >= 0) dragTo(ev.x, ev.y, true)
			}
			MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
				lastUpX = ev.x; lastUpY = ev.y
				if (dragging != 0) {
					if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
						dragging = 0; stroke.clear(); erasePath.clear(); erasing.clear(); selection = null
						endLiveStroke()
						dragShot?.recycle(); dragShot = null; editObj = null; editArrow = null; hlPendChar = -1; endDragFilter(); clearMagnifier(); invalidate()
						listener?.onSelectionChanged()
					} else {
						// Samples batched into the up event itself belong to the stroke too.
						val idx = activeIndex(ev)
						if (dragging == 4) forEachSample(ev, idx) { x, y, p, t -> appendStrokeSample(x, y, p, t) }
						else if (dragging == 5) forEachSample(ev, idx) { x, y, p, t -> eraseAt(x, y) }
						ownUp()
					}
				}
				if (scroller.isFinished) { removeCallbacks(settle); postDelayed(settle, 140) }
				if (longPressDrag) {
					longPressDrag = false
					clearMagnifier()
					listener?.onSelectionChanged()
				}
			}
		}
		// Always feed the full pointer sequence to both detectors. Previously annotation DOWN/MOVE
		// events returned early, so a second finger arrived without a detector state to pan/zoom from.
		scales.onTouchEvent(ev)
		gestures.onTouchEvent(ev)
		if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
			annotationGesture = false
			multiTouch = false
			rejectedPointers.clear()
			downPointerId = -1
			downToolType = MotionEvent.TOOL_TYPE_UNKNOWN
			buttonHeld = false; buttonErasing = false; hoverTapCandidate = false
			parent?.requestDisallowInterceptTouchEvent(false)
		}
		// Paged layouts: settle on a whole screen after a slow drag.
		if ((ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) && paged && zoom < 1.02f && !flung && !scaling) {
			goToSlot(Math.round(offX / width))
		}
		return true
	}

	/** Stylus hovering (tip off the glass): with the barrel held, show the eraser
	 *  ring the tip will erase with; a tap of the button while hovering toggles
	 *  pen/eraser. Tip contact cancels the tap candidate (see ACTION_DOWN). */
	override fun onHoverEvent(ev: MotionEvent): Boolean {
		when (ev.actionMasked) {
			MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
				if (!isStylusTool(ev.getToolType(0))) return super.onHoverEvent(ev)
				val held = stylusButtonDown(ev)
				if (!held && hoverButtonHeld && hoverTapCandidate) {
					hoverTapCandidate = false
					listener?.onStylusButtonTap()
				} else if (held && !hoverButtonHeld) hoverTapCandidate = true
				else if (!held) hoverTapCandidate = false
				hoverButtonHeld = held
				val showEraser = held && (tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.ERASER)
				val showCursor = !showEraser && tool == Tool.ERASER
				val showDot = !showEraser && !showCursor && (tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.SHAPE)
				if (showEraser || showCursor || showDot || hoverEraserShown || hoverCursorShown) {
					val r = Ui.dpf(context, 14f) + 2f
					invalidate(
						maxOf(0, (minOf(hoverX, ev.x) - r).toInt()), maxOf(0, (minOf(hoverY, ev.y) - r).toInt()),
						minOf(width, (maxOf(hoverX, ev.x) + r).toInt() + 1), minOf(height, (maxOf(hoverY, ev.y) + r).toInt() + 1)
					)
				}
				hoverX = ev.x; hoverY = ev.y
				hoverPage = toPage(ev.x, ev.y)?.first ?: -1
				hoverEraserShown = showEraser || showCursor
				hoverCursorShown = showDot
				return true
			}
			MotionEvent.ACTION_HOVER_EXIT -> {
				if (hoverEraserShown || hoverCursorShown) {
					val r = Ui.dpf(context, 14f) + 2f
					invalidate(
						maxOf(0, (hoverX - r).toInt()), maxOf(0, (hoverY - r).toInt()),
						minOf(width, (hoverX + r).toInt() + 1), minOf(height, (hoverY + r).toInt() + 1)
					)
				}
				hoverEraserShown = false; hoverCursorShown = false; hoverPage = -1; hoverButtonHeld = false; hoverTapCandidate = false
				return isStylusTool(ev.getToolType(0))
			}
		}
		return super.onHoverEvent(ev)
	}

	/** The notes known for a page (for replies and pictures shown by the reader screen). */
	fun annotsOf(page: Int): List<PdfEngine.Annot> = annots[page] ?: emptyList()

	/** The middle of the screen as a page point (where new things go when there is no finger position). */
	fun centerPoint(): Triple<Int, Float, Float>? = toPage(width / 2f, height / 2f)

	/** Page points → screen pixels (this view). */
	fun toScreen(p: Int, r: RectF): RectF = RectF(psx(p, r.left) + screenDx, psy(p, r.top) + screenDy, psx(p, r.right) + screenDx, psy(p, r.bottom) + screenDy)

	/** A point on the reader screen → page index and page point. */
	fun pointAtScreen(x: Float, y: Float): Triple<Int, Float, Float>? = toPage(x - screenDx, y - screenDy)

	fun captureRegion(r: RectF): Pair<Int, RectF>? {
		val pt = toPage(r.centerX(), r.centerY()) ?: return null
		val result = toPts(pt.first, r)
		val area = pageArea(pt.first) ?: return null
		if (!result.intersect(area)) return null
		return Pair(pt.first, result)
	}

	/** Screen pixels per page point on page [p]. */
	fun screenScale(p: Int): Float = if (p in 0 until n && ps.size > p) scaleOf(p) else 1f

	/** The page's area in page points. */
	fun pageArea(p: Int): RectF? {
		val e = engine ?: return null
		if (p !in 0 until e.pageCount) return null
		return RectF(e.originX[p], e.originY[p], e.originX[p] + e.widths[p], e.originY[p] + e.heights[p])
	}

	/** The portion of page [p] currently on screen, in page points (intersected with [pageArea]).
	 * Inverts page [p]'s own screen transform directly (not toPage's nearest-page search —
	 * at reading zoom the screen corners often sit on neighbouring pages in scroll mode).
	 * Falls back to the whole page area when the page is off-screen or geometry is unavailable. */
	fun visiblePageRect(p: Int): RectF? {
		val area = pageArea(p) ?: return null
		if (p !in 0 until n || pr.size != n * 4 || ps[p] == 0f || zoom == 0f) return area
		val scr = toScreen(p, area)
		if (!scr.intersect(RectF(0f, 0f, width.toFloat(), height.toFloat())) || scr.isEmpty) return area
		fun px(vx: Float) = cr[p * 4] + ((offX + (vx - screenDx) / zoom) - pr[p * 4]) / ps[p]
		fun py(vy: Float) = cr[p * 4 + 1] + ((offY + (vy - screenDy) / zoom) - pr[p * 4 + 1]) / ps[p]
		val r = RectF(minOf(px(scr.left), px(scr.right)), minOf(py(scr.top), py(scr.bottom)), maxOf(px(scr.left), px(scr.right)), maxOf(py(scr.top), py(scr.bottom)))
		return if (r.intersect(area) && !r.isEmpty) r else area
	}

	/** The text lines of page [p] (page points), once its text is known. */
	fun linesOf(p: Int, then: (List<RectF>) -> Unit) {
		val e = engine ?: return
		val have = texts[p]
		if (have == null) { e.textPage(p) { tp -> if (engine === e) { if (tp != null) texts[p] = tp; then(lines(tp)) } }; return }
		then(lines(have))
	}

	private fun lines(tp: PdfEngine.TextPage?): List<RectF> {
		val out = ArrayList<RectF>()
		if (tp == null) return out
		var cur: RectF? = null
		var line = -1
		for (i in 0 until tp.size) {
			val o = i * 8
			val r = RectF(minOf(tp.quads[o], tp.quads[o + 4]), minOf(tp.quads[o + 1], tp.quads[o + 3]), maxOf(tp.quads[o + 2], tp.quads[o + 6]), maxOf(tp.quads[o + 5], tp.quads[o + 7]))
			val c = cur
			if (tp.line[i] != line || c == null) { if (c != null) out.add(c); cur = r; line = tp.line[i] } else c.union(r)
		}
		cur?.let { out.add(it) }
		return out
	}

	/** Draws page [p] again (after Indexium changed what it leaves out). */
	fun redrawPage(p: Int) {
		if (p !in 0 until n) return
		markStale(p)
		schedule()
		invalidate()
	}

	/** Draws everything visible again. */
	fun redrawAll() {
		val (a, b) = visibleRange()
		for (i in (a - 1)..(b + 1)) if (i in 0 until n) markStale(i)
		thumbs.keepOnly(a - 1, b + 1)
		schedule()
		invalidate()
	}

	/** Where the last touch went down (screen pixels), for menus that open at the finger. */
	fun lastTouch(): Pair<Float, Float> = Pair(downX + screenDx, downY + screenDy)

	/** True while a handle, a tool or a note is being dragged (the action bar hides meanwhile). */
	val isDraggingSelection: Boolean get() = dragging != 0 || (longPressDrag && selection != null)

	override fun computeScroll() {
		if (scroller.computeScrollOffset()) {
			offX = scroller.currX / zoom
			offY = scroller.currY / zoom
			clamp()
			moved()
			postInvalidateOnAnimation()
		}
	}

	/* ---------- a small picture cache that recycles what it drops ---------- */

	private class BitmapLru(private val max: Int, private val maxBytes: Long = Long.MAX_VALUE) {
		private val map = LinkedHashMap<Int, Bitmap>(16, 0.75f, true)
		fun get(i: Int): Bitmap? = map[i]
		fun take(i: Int): Bitmap? = map.remove(i)
		fun put(i: Int, b: Bitmap) {
			map.remove(i)?.let { if (it !== b) it.recycle() }
			map[i] = b
			while (map.size > max || map.values.sumOf { it.byteCount.toLong() } > maxBytes) {
				val it = map.entries.iterator()
				val old = it.next()
				it.remove()
				old.value.recycle()
			}
		}
		fun keepOnly(a: Int, b: Int) {
			val it = map.entries.iterator()
			while (it.hasNext()) {
				val en = it.next()
				if (en.key < a || en.key > b) { it.remove(); en.value.recycle() }
			}
		}
		fun clear() { for (b in map.values) b.recycle(); map.clear() }
	}
}
