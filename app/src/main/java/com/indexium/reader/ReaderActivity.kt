package com.indexium.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.artifex.mupdf.fitz.PDFAnnotation
import com.indexium.reader.PageScrollView.Tool

/**
 * Reading screen. Tabs (one engine per open PDF, at most [MAX_OPEN] kept open); a dock with
 * Contents · Highlighter · Pen · Note · More; a side panel with Contents · Notes · Pages · Search;
 * text selection with a dark action bar; notes, pen, undo. Changes are written into the PDF.
 */
class ReaderActivity : Activity(), PageScrollView.Listener, PageSlider.Listener {

	companion object {
		const val EXTRA_NB = "notebookId"
		private const val REQ_SAVE_COPY = 21
		private const val REQ_OPEN = 22
		private const val REQ_EXPORT = 23
		private const val REQ_GALLERY = 24
		private const val REQ_CAMERA = 25
		private const val REQ_ATTACH = 26
		private const val REQ_NOTE_FILE = 27
		private const val REQ_FIND_LINK = 28
		private const val REQ_NB_PNG = 30
		private const val REQ_NB_TEXT = 32
		private const val REQ_NB_STORAGE = 34
		private const val REQ_PAGE_EXPORT = 35
		private const val MAX_OPEN = 4
		private const val MAX_TABS = 12
		/** Embedded-file types Indexium will not open from inside a PDF (see confirmOpenEmbedded). */
		private val RISKY_EXT = setOf("apk", "apks", "xapk", "aab", "dex", "jar", "html", "htm", "xhtml", "shtml", "svg", "js", "mht", "mhtml", "sh", "exe", "bat", "cmd", "msi", "ps1", "vbs")
		private const val AUTOSAVE_LIMIT = 80L * 1024 * 1024
		private const val P_CONTENTS = 0
		private const val P_NOTES = 1
		private const val P_PAGES = 2
		private const val P_SEARCH = 3
	}

	/** One place for the notebook's motion: opening fade 220 ms. */
	private object NotebookMotion {
		fun duration(a: Activity, full: Long): Long {
			val scale = try {
				android.provider.Settings.Global.getFloat(a.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
			} catch (_: Throwable) { 1f }
			return if (scale <= 0.01f) 0L else maxOf(1L, (full * scale).toLong())
		}
		/** Fade the pane in once when it opens (220 ms). */
		fun reveal(a: Activity, v: View, full: Long) {
			v.animate().cancel()
			val d = duration(a, full)
			if (d == 0L) { v.alpha = 1f; return }
			v.alpha = 0f
			v.animate().alpha(1f).setDuration(d).start()
		}
	}

	/** One tab. */
	private inner class Doc(val uri: Uri) {
		var book: Book? = Store.findByUri(this@ReaderActivity, uri.toString())
		var engine: PdfEngine? = null
		var opened = false
		/** Opened via an incoming VIEW intent and not already in the Library: recorded in Recent like any open, but not saved as a tab (its grant may not persist). */
		var fromView = false
		var error: String? = null
		var parked: PageScrollView.Parked? = null
		var noteCounts = IntArray(0)
		/** Colour of the first note on each page (slider marks). */
		var noteColours = IntArray(0)
		var totalNotes = -1
		var backgroundStarted = false
		var outline: List<PdfEngine.OItem>? = null
		val hits = ArrayList<PdfEngine.Hit>()
		var query = ""
		var token: PdfEngine.SearchToken? = null
		var notes: ArrayList<PdfEngine.NoteItem>? = null
		var notesDone = false
		var notesToken: PdfEngine.SearchToken? = null
		/** Outline entries opened in the Contents panel (by index). */
		val open = HashSet<Int>()
		var openSet = false
		val pageThumbs = object : android.util.LruCache<Int, Bitmap>(10 * 1024 * 1024) {
			override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
		}
		var thumbRevision = 0
		var saving = false
		var notebookId: String? = null
		/** Set when this tab's file is a notebook opened as a regular tab (Library / "Open in main tab"). */
		var notebookTabId: String? = null

		init {
			try {
				val path = uri.path
				val dirPath = Notebooks.dir(this@ReaderActivity).path
				if (uri.scheme == "file" && path != null && path.startsWith(dirPath + java.io.File.separator)) {
					val f = java.io.File(path)
					val nb = Store.notebooks(this@ReaderActivity).firstOrNull { it.path.isNotBlank() && java.io.File(dirPath, it.path) == f }
						?: Store.notebooks(this@ReaderActivity).firstOrNull { it.path.isBlank() && try { Notebooks.file(this@ReaderActivity, it.id) == f } catch (_: Throwable) { false } }
					if (nb != null) {
						notebookTabId = nb.id
						if (book == null) book = Book(f.name + "|" + f.length(), uri.toString(), nb.name, f.length(), page = nb.page)
					}
				}
			} catch (_: Throwable) { }
		}
		/** A change came while a save was running: save again when it ends. */
		var saveAgain = false
		var compactSaveAgain = false
		var lastSyncAt = 0L
		val saveWaiters = ArrayList<(String?) -> Unit>()
		var savedOnce = false
		var saveProblemShown = false
		var lastUsed = 0L
		val autosave = Runnable { saveDoc(this) }
		val title: String get() = Files.prettyName(book?.name ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "PDF"))
		val unsaved: Boolean get() = engine?.dirty == true || engine?.pendingEdits == true || saving
		val layout: Int get() = book?.layout?.takeIf { it >= 0 } ?: Store.defaultLayout(this@ReaderActivity)
	}

	/** What the text designer is writing. */
	private sealed class EditTarget {
		class HighlightNote(val page: Int, val quads: List<FloatArray>, val colour: Int, val type: Int) : EditTarget()
		class Existing(val page: Int, val an: PdfEngine.Annot) : EditTarget()
		class NewNote(val page: Int, val x: Float, val y: Float, val colour: Int, val arrow: PdfEngine.ArrowVal? = null) : EditTarget()
		class NewObj(val page: Int, val o: Obj) : EditTarget()
		class Reply(val page: Int, val parentId: Int) : EditTarget()
	}

	private val NOTE_ICONS = arrayOf("Note", "Comment", "Key", "Help", "Paragraph", "Insert")
	private val NOTE_ICON_RES = intArrayOf(R.drawable.ic_note, R.drawable.ic_n_comment, R.drawable.ic_n_key, R.drawable.ic_n_help, R.drawable.ic_n_para, R.drawable.ic_n_insert)
	private fun iconRes(name: String) = NOTE_ICON_RES[maxOf(0, NOTE_ICONS.indexOf(name))]
	/** Text colours always in the palette: black, grey, (the four colours), red, blue, green, purple. */
	private val TEXT_COLOURS = intArrayOf(Art.INK, 0xFF5B5953.toInt(), 0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), 0xFF7C3AED.toInt())
	private val PT_SIZES = intArrayOf(6, 8, 9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 36, 48, 72)
	private val STAMPS = listOf(
		Pair("IMPORTANT", 0xFFD7263D.toInt()), Pair("REVISE", 0xFFE07B39.toInt()), Pair("✓ DONE", 0xFF2E9E5B.toInt()),
		Pair("?", 0xFF1E5EFF.toInt()), Pair("★", 0xFFE0A800.toInt())
	)

	private val docs = ArrayList<Doc>()
	private var cur: Doc? = null

	/** Dark palette in effect at onCreate; compared on resume/config-change (theme may have changed in Settings or via the system). */
	private var appliedDark = false
	private val main = Handler(Looper.getMainLooper())
	private var destroying = false
	private var notebookExportPreparing = false
	private var noteFilePickerOpen = false
	private var colours = Store.PRESETS[0].colours

	private lateinit var root: FrameLayout
	private lateinit var pages: PageScrollView
	/** The book's pages (pages is this, or the notebook's pages while the notebook is the active side). */
	private lateinit var mainPages: PageScrollView
	private lateinit var topWrap: LinearLayout
	/** The book's top bar never swaps: the notebook's bar lives inside the pane header. */
	private lateinit var bookTop: LinearLayout
	private lateinit var tabBar: View
	private lateinit var countBtn: TextView
	private lateinit var layoutBtn: View
	private lateinit var viewBtn: View
	private lateinit var panelTabRow: LinearLayout
	private lateinit var matchBar: LinearLayout
	private lateinit var matchLabel: TextView
	private var matchIndex = 0
	private var sheetFull = false
	/** The redesigned reader, unless Settings › Reader layout says Classic. */
	private fun fresh() = !Store.readerClassic(this)
	/** Notebook switcher chip name, in the pane header. */
	private lateinit var nbChipName: TextView
	/** Pane-header hide button — docked mode only (a floating notebook hides on PDF touch). */
	private lateinit var nbHideBtn: View
	/** Pane-header placement icon: tap cycles float/right/below, long-press picks. */
	private lateinit var nbPlaceBtn: ImageView
	/** Title-bar button shown when the current tab is a notebook opened as a regular tab. */
	private lateinit var nbOriginalBtn: View
	private lateinit var nbPageLabel: TextView
	private lateinit var nbPrevBtn: TextView
	private lateinit var nbNextBtn: TextView
	private lateinit var bottomBar: LinearLayout
	private lateinit var titleView: TextView
	private lateinit var subView: TextView
	private lateinit var tabRow: LinearLayout
	private lateinit var tabScroll: HorizontalScrollView
	private lateinit var slider: PageSlider
	private lateinit var toolStrip: LinearLayout
	private lateinit var dock: LinearLayout
	private var dockTiles: List<Pair<String, LinearLayout>> = emptyList()
	private var dockIds: List<String> = emptyList()
	/** Tool dock as last placed: false in the bottom bar, true as the left-edge vertical dock. */
	private var dockOnLeft = false
	/** Left dock width / total height in dp, from the last buildDock() sizing pass. */
	private var dockWidthDp = 72f
	private var dockHeightDp = 58f
	private lateinit var loading: LinearLayout
	private lateinit var loadingText: TextView
	private lateinit var loadingButton: TextView
	private lateinit var panel: LinearLayout
	private lateinit var panelBody: FrameLayout
	private lateinit var panelTabs: List<TextView>
	/** Floating capture button (Settings › Tools): draggable, position kept as root fractions. */
	private lateinit var captureBtn: ImageView
	private var captureBtnDragging = false
	private val captureFadeNow = Runnable { if (!isFinishing) captureBtn.animate().alpha(0.45f).setDuration(300).start() }
	private lateinit var selBar: LinearLayout
	private lateinit var selScroll: HorizontalScrollView
	private lateinit var noteCard: LinearLayout
	private lateinit var editor: LinearLayout
	private lateinit var editorText: RichEdit
	private lateinit var undoBar: LinearLayout
	private lateinit var undoText: TextView
	private lateinit var undoAction: TextView

	private var barsShown = true
	private var panelTab = P_CONTENTS
	private var lastSideTab = P_CONTENTS
	private var searchBox: EditText? = null
	private var searchStatus: TextView? = null
	private var searchSpin: android.widget.ProgressBar? = null
	private val searchDebounce = Runnable { val d = cur; val q = searchBox?.text?.toString(); if (d != null && q != null && q.trim() != d.query) runSearch(q, false) }
	private var lastAddedDoc: Doc? = null
	private var lastAddedPage = 0
	private var lastAddedId = 0
	private var saveBanner: LinearLayout? = null
	private var saveBannerText: TextView? = null
	private var saveBannerDoc: Doc? = null
	private var nbBubble: TextView? = null
	private var hitsAdapter: BaseAdapter? = null
	private var notesFilter = 0
	private var tagList: List<Store.Tag> = emptyList()
	private var notesAdapter: BaseAdapter? = null
	private var notesStatus: TextView? = null

	/* Pages editor (copy-out only): a page selection plus a session clipboard of
	 * page references. No action here writes to the book being viewed — pages
	 * are copied out to a new PDF or a notebook. */
	private var pagesSelecting = false
	private val pageSelection = ArrayList<Int>()
	private var pagesSelUri: Uri? = null
	/** Display order of the Pages grid (identity; only a notebook drag-reorder permutes it, then the file is rebuilt to match). */
	private var pagesOrderUri: Uri? = null
	private val pagesOrder = ArrayList<Int>()
	private var pagesGridAdapter: BaseAdapter? = null
	private var pagesHeadRefresh: (() -> Unit)? = null
	private class PageClipboard(val uri: Uri, val name: String, val size: Long, val pages: List<Int>)
	private var pageClipboard: PageClipboard? = null
	private var pendingPageExport: Pair<Uri, List<Int>>? = null

	private var tool = Tool.NONE
	private var underlineMode = false
	private var editTarget: EditTarget? = null
	private var emptyPress: Triple<Int, Float, Float>? = null
	private var pendingImage: Bitmap? = null
	private var overlay: View? = null
	private val hideUndo = Runnable { undoBar.visibility = View.GONE }

	/* ---------- editor state (the text designer) ---------- */
	private lateinit var editorTitle: TextView
	private lateinit var editorTools: LinearLayout
	private lateinit var editorExtra: LinearLayout
	private lateinit var editorPics: LinearLayout
	private var edStyle = TextStyle()
	private var edIcon = "Note"
	private var edDesign = 0
	private var edSolid = false
	private val edNewPics = ArrayList<Bitmap>()
	private val edOldPics = ArrayList<Bitmap?>()
	private val edRemoved = HashSet<Int>()
	private var lastCapture: Bitmap? = null
	private var pendingPicture: ((Bitmap) -> Unit)? = null
	private var pendingAttach: Triple<Int, Float, Float>? = null
	private var cameraFile: java.io.File? = null
	private var cardKey = ""
	private var edCat = ""
	private var edNoteSize = 40
	private var edNoteColour = 0
	private var edLink: NoteLink? = null
	private var edLinkChanged = false
	private val edNewFiles = ArrayList<Pair<Uri, String>>()
	private val edOldFiles = ArrayList<String>()
	private val edRemovedFiles = HashSet<Int>()
	private var edShowMore = false
	private lateinit var editorLinks: LinearLayout
	private lateinit var editorButtons: LinearLayout
	/* The text box being written on the page itself. */
	private lateinit var inlineText: RichEdit
	private var inline: Pair<Int, Obj>? = null
	private var inlineK = 1f
	private var inlineExisting = 0
	private var inlineMaxW = 200f
	private var keyboard = 0
	private var placeKind = ""
	/** Points → pixels in the note editor and the note card. */
	private val panelK: Float get() = Ui.dpf(this, 1f) * 1.4f

	/* ---------- start ---------- */

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		AppDiagnostics.launch(this, "Reader")
		appliedDark = Ui.applyTheme(this)
		if (appliedDark) setTheme(R.style.IndexiumThemeDark)
		colours = Store.colours(this)
		buildUi()
		val active = Store.activeTab(this)
		for (u in Store.tabs(this)) docs.add(Doc(Uri.parse(u)))
		val incoming = intent?.data?.takeIf { allowedIncoming(it) }
		when {
			incoming != null -> { openTab(incoming, fromView = true); if (intent?.action != Intent.ACTION_VIEW) openNotebookExtra(intent) }
			docs.isNotEmpty() -> activate(docs.firstOrNull { it.uri.toString() == active } ?: docs[0])
			else -> { finish(); return }
		}
		if (Store.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		// The keyboard makes the screen shorter (panels, search and the editor stay above it), but the pages keep
		// their full height (see the layout listener), so they are not laid out and drawn again while typing.
		window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
	}

	override fun onNewIntent(i: Intent?) {
		super.onNewIntent(i)
		i?.data?.takeIf { allowedIncoming(it) }?.let { openTab(it, fromView = true); if (i?.action != Intent.ACTION_VIEW) openNotebookExtra(i) }
	}

	/** Library asked to show one notebook beside its book. */
	private fun openNotebookExtra(i: Intent?) {
		val id = i?.getStringExtra(EXTRA_NB) ?: return
		i.removeExtra(EXTRA_NB)
		val nb = Store.notebooks(this).firstOrNull { it.id == id } ?: return
		root.post { showNotebook(nb) }
	}

	override fun onResume() {
		super.onResume()
		// App theme may have been changed in Settings: rebuild with the new palette.
		// onCreate restores the open tabs/book/page from prefs, so this is a relaunch in place.
		if (Ui.isDark(this) != appliedDark) { Ui.applyTheme(this); recreate(); return }
		applyLayoutStyle()
		// Colours may have been changed in Settings.
		val c = Store.colours(this)
		if (!c.contentEquals(colours)) {
			colours = c
			if (tool != Tool.NONE) setTool(tool, keep = true)
			selBar.tag = null
			updateSelBar()
		}
		// The bottom bar may have been arranged in Settings.
		if (Store.mainBar(this) != dockIds || Store.toolDockPos(this) == 1 != dockOnLeft) {
			buildDock(); placeDock(); placeSlider(); fillToolStrip()
		}
		if (Store.sliderVertical(this) != slider.vertical) placeSlider()
		val place = Store.notebookPlacement(this)
		if (place != defaultNotePlace) { defaultNotePlace = place; notePlace = place }
		placeNotebookPane()
		// The floating capture switch may have been flipped in Settings.
		refreshFloatingCapture()
		updateNotebookBar()
		mainPages.resumePreviews()
		if (notesOpen()) notePages.resumePreviews()
		if (Store.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		mainPages.invalidate(); notePages.invalidate()
	}

	/* ---------- building the screen ---------- */

	private fun buildUi() {
		val c = this
		root = FrameLayout(c).apply { fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }

		pages = PageScrollView(c)
		mainPages = pages
		pages.listener = Router(pages)
		pages.onTouchStart = {
			focusPane(false)
			if (notesOpen() && noteFloat && Store.notebookAutoHide(this)) hideNotebook()
		}
		root.addView(pages, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		pages.onFrame = { if (inline != null && pages === mainPages) layoutInline() }
		buildNotebookPane()

		// Text written straight onto the page (text boxes, typewriter text).
		inlineText = RichEdit(c).apply {
			background = null
			// Must draw above the notebook pane (4dp Z): at 3dp the pane painted
			// over live inline text in the notebook (typing worked, unseen).
			// Use translationZ alone, not elevation: Z (= elevation + translationZ)
			// decides sibling order, but only elevation casts a shadow — with a
			// background-less field at 5dp elevation the empty rectangle around
			// the text drew a soft shadow over the page while typing.
			translationZ = Ui.dpf(c, 5f)
			isCursorVisible = true
			gravity = Gravity.TOP or Gravity.START
			setLineSpacing(0f, 1.15f)
			includeFontPadding = false
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
			visibility = View.GONE
			onSel = { if (editor.visibility == View.VISIBLE) toolsIfChanged() }
			addTextChangedListener(object : android.text.TextWatcher {
				override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun afterTextChanged(s: android.text.Editable?) { inlineChanged() }
			})
		}
		root.addView(inlineText, FrameLayout.LayoutParams(Ui.dp(c, 100f), Ui.dp(c, 30f)))
		root.viewTreeObserver.addOnGlobalLayoutListener {
			val r = android.graphics.Rect()
			root.getWindowVisibleDisplayFrame(r)
			val kb = maxOf(0, root.rootView.height - r.bottom)
			val k = if (kb > root.rootView.height / 6) kb else 0
			val inner = root.height - root.paddingTop - root.paddingBottom
			if (k == 0 && inner > 0) {
				val lp = mainPages.layoutParams
				if (lp.height != inner) { lp.height = inner; mainPages.layoutParams = lp }
			}
			placeNotebookPane()
			placeFloatingCapture()
			if (k != keyboard) { keyboard = k; onKeyboard() }
			if (slider.vertical) sliderMargins()
		}

		// Top: [Library] title + "Page x of n · k notes" (tap: go to page) [Search] [Panel], then tabs.
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			minimumHeight = Ui.dp(c, 54f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { goLibrary() })
		val titles = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f))
			background = Ui.ripple(null, Ui.dpf(c, 8f))
			isClickable = true
			setOnClickListener { goToDialog() }
		}
		titleView = Ui.text(c, "", 16f, Ui.INK, Ui.SANS_MEDIUM).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END }
		subView = Ui.text(c, "", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0); setSingleLine(); ellipsize = TextUtils.TruncateAt.END }
		titles.addView(titleView)
		titles.addView(subView)
		top.addView(titles, Ui.lp(0, Ui.WRAP, 1f))
		nbOriginalBtn = Ui.text(c, if (c.resources.displayMetrics.widthPixels < Ui.dp(c, 480f)) "⇄" else "Original PDF", 13f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
			background = Ui.ripple(Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 18f)), Ui.dpf(c, 18f))
			contentDescription = "Open original PDF"
			isClickable = true
			visibility = View.GONE
			setOnClickListener { openOriginalForNotebookTab() }
		}
		top.addView(nbOriginalBtn)
		countBtn = Ui.text(c, "", 13f, Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; isClickable = true; visibility = View.GONE
			minWidth = Ui.dp(c, 26f); setPadding(Ui.dp(c, 6f), Ui.dp(c, 3f), Ui.dp(c, 6f), Ui.dp(c, 3f))
			background = Ui.round(Color.TRANSPARENT, Ui.dpf(c, 6f), Ui.dp(c, 2f), Ui.INK)
			setOnClickListener { openPdfList() }
		}
		top.addView(countBtn, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) })
		layoutBtn = Ui.icon(c, R.drawable.ic_layout) { layoutSheet() }
		top.addView(layoutBtn)
		top.addView(Ui.icon(c, R.drawable.ic_search) { togglePanel(P_SEARCH) })
		viewBtn = Ui.text(c, "Aa", 17f, Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; isClickable = true; contentDescription = "View options"
			background = Ui.ripple(null, Ui.dpf(c, 22f))
			setOnClickListener { layoutSheet() }
		}
		top.addView(viewBtn, LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 44f)))
		top.addView(Ui.icon(c, R.drawable.ic_panel) { if (panel.visibility == View.VISIBLE) closePanel() else openPanel(lastSideTab) })
		bookTop = top

		val tabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.GROUND) }
		tabRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f), 0) }
		tabScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(tabRow, ViewGroup.LayoutParams(Ui.WRAP, Ui.MATCH)) }
		tabs.addView(tabScroll, Ui.lp(0, Ui.dp(c, 40f), 1f))
		tabs.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 40f) { v -> plusMenu(v) })

		tabBar = tabs
		topWrap = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setBackgroundColor(Ui.PANEL)
			addView(top, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(tabs, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(Ui.line(c))
		}
		root.addView(topWrap, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.TOP))

		// Bottom: slider, the tool strip (when a tool is on), the dock.
		bottomBar = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL) }
		bottomBar.addView(Ui.line(c))
		matchBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
			setPadding(Ui.dp(c, 16f), 0, Ui.dp(c, 4f), 0); minimumHeight = Ui.dp(c, 48f)
		}
		matchLabel = Ui.text(c, "", 14f)
		matchBar.addView(matchLabel, Ui.lp(0, Ui.WRAP, 1f))
		fun matchButton(label: String, desc: String, run: () -> Unit) = Ui.text(c, label, 16f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minWidth = Ui.dp(c, 44f); minHeight = Ui.dp(c, 44f); isClickable = true
			background = Ui.ripple(null, Ui.dpf(c, 8f)); contentDescription = desc
			setOnClickListener { run() }
		}
		matchBar.addView(matchButton("List", "All search results") { openPanel(P_SEARCH) })
		matchBar.addView(matchButton("‹", "Previous match") { showMatch(matchIndex - 1) })
		matchBar.addView(matchButton("›", "Next match") { showMatch(matchIndex + 1) })
		matchBar.addView(matchButton("×", "Close matches") { matchBar.visibility = View.GONE; pages.clearHits(); slider.setHits(BooleanArray(0)) })
		bottomBar.addView(matchBar, Ui.lp(Ui.MATCH, Ui.WRAP))
		slider = PageSlider(c)
		slider.chapterLabel = { p -> cur?.outline?.lastOrNull { it.page in 0..p }?.title }
		slider.listener = this
		bottomBar.addView(slider, Ui.lp(Ui.MATCH, Ui.dp(c, sliderRowDp())))
		toolStrip = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE; minimumHeight = Ui.dp(c, 48f) }
		bottomBar.addView(toolStrip, Ui.lp(Ui.MATCH, Ui.WRAP))
		dock = LinearLayout(c)
		buildDock()
		root.addView(bottomBar, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM))
		placeDock()
		if (Store.sliderVertical(c)) root.post { placeSlider() }

		// Side panel.
		panel = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			// Flush with the screen edges as before; only the exposed (left) corners are rounded.
			background = android.graphics.drawable.GradientDrawable().apply {
				setColor(Ui.PANEL)
				val r = Ui.dpf(c, 16f)
				setCornerRadii(floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r))
				setStroke(Ui.dp(c, 1f), Ui.LINE)
			}
			outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
			clipToOutline = true
			visibility = View.GONE; elevation = Ui.dpf(c, 2f); isClickable = true
		}
		val ptabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 4f), 0); minimumHeight = Ui.dp(c, 52f) }
		panelTabs = listOf("Contents", "Notes", "Pages", "Search").mapIndexed { i, s -> panelTabView(s) { showPanelTab(i) } }
		panelTabRow = ptabs
		for (t in panelTabs) ptabs.addView(t)
		ptabs.addView(View(c), Ui.lp(0, 1, 1f))
		ptabs.addView(Ui.icon(c, R.drawable.ic_close) { closePanel() })
		// Swipe-down handle (U5): drag the panel sheet down to dismiss it.
		val panelHandle = FrameLayout(c).apply {
			setPadding(0, Ui.dp(c, 6f), 0, Ui.dp(c, 4f))
			addView(View(c).apply { background = Ui.round(Ui.LINE, Ui.dpf(c, 2f)) }, FrameLayout.LayoutParams(Ui.dp(c, 36f), Ui.dp(c, 4f), Gravity.CENTER))
			var dy0 = 0f
			setOnTouchListener { _, ev ->
				when (ev.actionMasked) {
					android.view.MotionEvent.ACTION_DOWN -> { dy0 = ev.rawY; true }
					android.view.MotionEvent.ACTION_MOVE -> ev.rawY - dy0 > Ui.dp(c, 70f)
					android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
						// Down closes; in the new upright layout, up gives the full page grid or list.
						if (ev.rawY - dy0 > Ui.dp(c, 70f)) closePanel()
						else if (fresh() && Ui.portrait(c) && dy0 - ev.rawY > Ui.dp(c, 40f)) { sheetFull = true; placePanel() }
						true
					}
					else -> true
				}
			}
		}
		panel.addView(panelHandle, 0, Ui.lp(Ui.MATCH, Ui.WRAP))
		panel.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(ptabs) }, Ui.lp(Ui.MATCH, Ui.WRAP))
		panel.addView(Ui.line(c))
		panelBody = FrameLayout(c)
		panel.addView(panelBody, Ui.lp(Ui.MATCH, 0, 1f))
		buildFloatingCapture()
		root.addView(panel, Ui.flp(panelWidth(), Ui.MATCH, Gravity.END))

		loadingText = Ui.text(c, "Opening…", 14f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(Ui.dp(c, 24f), Ui.dp(c, 14f), Ui.dp(c, 24f), 0) }
		loadingButton = Ui.button(c, "Close this tab", true) { cur?.let { closeTab(it) } }.apply { visibility = View.GONE }
		loading = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			addView(ProgressBar(c).apply { isIndeterminate = true })
			addView(loadingText)
			addView(loadingButton, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { topMargin = Ui.dp(c, 20f) })
		}
		root.addView(loading, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.CENTER))

		// Dark bar over a selection, and the note card under it.
		selBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 6f), 0)
			isClickable = true
		}
		selScroll = HorizontalScrollView(c).apply {
			isHorizontalScrollBarEnabled = false
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			visibility = View.GONE
			elevation = Ui.dpf(c, 4f)
			addView(selBar, android.widget.FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 46f)))
		}
		root.addView(selScroll, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 46f)))
		noteCard = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.ripple(Ui.round(Ui.CARD, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 12f))
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 3f)
			visibility = View.GONE
			isClickable = true
			setOnClickListener { val an = pages.selectedAnnot?.second; if (an != null && !an.isAttachment) editSelected() }
		}
		root.addView(noteCard, FrameLayout.LayoutParams(minOf(Ui.dp(c, 340f), (resources.displayMetrics.widthPixels * 0.9f).toInt()), Ui.WRAP))

		// The text designer sits above the keyboard.
		editorText = RichEdit(c).apply {
			onSel = { if (editor.visibility == View.VISIBLE && inline == null) toolsIfChanged() }
			minLines = 2
			maxLines = 7
			gravity = Gravity.TOP
			textSize = 16f
			background = Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
		}
		editorTitle = Ui.text(c, "Note", 13f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, 0, Ui.dp(c, 6f)) }
		editorTools = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editorExtra = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		editorPics = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		editorLinks = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editor = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 6f)
			visibility = View.GONE
			isClickable = true
			addView(editorTitle)
			addView(editorExtra, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorTools) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(editorText, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorPics); setPadding(0, Ui.dp(c, 8f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorLinks); setPadding(0, Ui.dp(c, 6f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorButtons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, Ui.dp(c, 10f), 0, 0) }
			editorButtons.addView(Ui.button(c, "Cancel", false) { closeEditor(false) })
			editorButtons.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
			editorButtons.addView(Ui.button(c, "Done", true) { closeEditor(true) })
			addView(editorButtons)
		}
		root.addView(editor, FrameLayout.LayoutParams(minOf(Ui.dp(c, 600f), resources.displayMetrics.widthPixels - Ui.dp(c, 16f)), Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 8f) })

		// "Highlighted · Undo".
		undoText = Ui.text(c, "", 14f, Color.WHITE)
		undoAction = Ui.text(c, "Undo", 14f, 0xFF7FD8CF.toInt(), Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f))
			isClickable = true
		}
		undoBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			setPadding(Ui.dp(c, 18f), 0, Ui.dp(c, 8f), 0)
			elevation = Ui.dpf(c, 4f)
			visibility = View.GONE
			addView(undoText)
			addView(undoAction)
		}
		root.addView(undoBar, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 44f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

		// Non-modal save-failure banner (U1): Retry / Save a copy / Later, above the bottom bar.
		fun bannerAct(label: String, colour: Int, run: () -> Unit): View = Ui.text(c, label, 13f, colour, Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 10f), Ui.dp(c, 10f), Ui.dp(c, 10f))
			background = Ui.ripple(null, Ui.dpf(c, 14f)); isClickable = true
			setOnClickListener { run() }
		}
		val bannerView = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 18f)); elevation = Ui.dpf(c, 4f)
			setPadding(Ui.dp(c, 16f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f))
			visibility = View.GONE
			val txt = Ui.text(c, "", 12.5f, Color.WHITE).apply { maxLines = 3 }
			saveBannerText = txt
			addView(txt, Ui.lp(0, Ui.WRAP, 1f))
			addView(bannerAct("Retry", 0xFF7FD8CF.toInt()) { val d = saveBannerDoc; hideSaveBanner(); if (d != null) saveDoc(d, force = true) })
			addView(bannerAct("Save a copy", Color.WHITE) { val d = saveBannerDoc; hideSaveBanner(); if (d != null && d === cur) saveCopy() })
			addView(bannerAct("Later", 0xFFB9B2A4.toInt()) { hideSaveBanner() })
		}
		saveBanner = bannerView
		root.addView(bannerView, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { leftMargin = Ui.dp(c, 12f); rightMargin = Ui.dp(c, 12f); bottomMargin = Ui.dp(c, 8f) })

		setContentView(root)
		window.statusBarColor = Ui.PANEL
	}

	private fun panelTabView(label: String, click: () -> Unit): TextView =
		Ui.text(this, label, 14.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 9f), Ui.dp(context, 14f), Ui.dp(context, 9f), Ui.dp(context, 12f))
			background = Ui.ripple(null, Ui.dpf(context, 8f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun panelWidth(): Int {
		val w = resources.displayMetrics.widthPixels
		if (fresh()) return if (Ui.portrait(this)) w else minOf(Ui.dp(this, 360f), (w * 0.48f).toInt())
		// Phones (<480dp) get a full-screen panel sheet over the page (page/scroll preserved underneath);
		// larger screens keep the side panel beside the pages.
		return if (w < Ui.dp(this, 480f)) w
		else minOf(Ui.dp(this, 380f), (w * 0.92f).toInt())
	}
	private fun panelOccupiedWidth() = if (::panel.isInitialized && panel.visibility == View.VISIBLE) panel.layoutParams.width else 0

	/* ---------- tabs ---------- */

	private fun openTab(u: Uri, fromView: Boolean = false) {
		AppDiagnostics.log(this, "Reader navigation: open tab requested")
		val existing = docs.firstOrNull { it.uri == u }
		if (existing != null) { activate(existing); return }
		// A stale Recent/Library URI must not crash the Reader before startOpen()
		// can display the recoverable missing-file message.
		val meta = try {
			Files.meta(this, u)
		} catch (t: Throwable) {
			AppDiagnostics.log(this, "PDF METADATA UNAVAILABLE: ${t.javaClass.simpleName}: ${t.message}")
			null
		}
		if (meta != null) {
			val key = Files.key(meta)
			val same = docs.firstOrNull { it.book?.key == key }
			if (same != null) { activate(same); return }
		}
		if (docs.size >= MAX_TABS) {
			val old = docs.filter { it !== cur }.minByOrNull { it.lastUsed }
			if (old != null) closeTab(old, switch = false)
		}
		val d = Doc(u)
		d.fromView = fromView && d.book == null
		val i = cur?.let { docs.indexOf(it) } ?: -1
		if (i >= 0) docs.add(i + 1, d) else docs.add(d)
		activate(d)
	}

	private fun activate(d: Doc) {
		if (d === noteDoc) return
		focusPane(false)
		if (cur === d && d.engine != null) return
		closePopup()
		hideSelBar()
		hideSaveBanner()
		closeEditor(true)
		val old = cur
		if (old != null && old !== d) {
			old.parked?.let { recycle(it) }
			old.parked = pages.park()
			old.token?.stopped = true
			old.notesToken?.stopped = true
			if (old.engine?.dirty == true) saveDoc(old)
		}
		cur = d
		updateNotebookTabAction()
		d.lastUsed = System.currentTimeMillis()
		closeExtraEngines()
		val e = d.engine
		if (e == null) startOpen(d)
		else if (d.opened) showDoc(d)
		else showLoading(d)
		renderTabs()
		saveTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	private fun closeExtraEngines() {
		val open = docs.filter { it.engine != null && it !== cur }.sortedByDescending { it.lastUsed }
		for (d in open.drop(MAX_OPEN - 1)) {
			// Unsaved notes stay in memory until they are safely in the file.
			if (d.notebookId == null && d.unsaved) saveDoc(d, force = true) else shutDoc(d)
		}
	}

	/** Saves (if needed) and closes a tab's engine; the tab itself stays. */
	private fun shutDoc(d: Doc, discard: Boolean = false) {
		val e = d.engine ?: return
		main.removeCallbacks(d.autosave)
		d.token?.stopped = true
		d.notesToken?.stopped = true
		if (!discard && d.opened && (e.dirty || e.pendingEdits || d.saving)) e.saveAndClose { err -> if (err != null) { e.log("Tab close save failed: $err"); e.close(); if (!destroying) toast("PDF save failed: $err") } }
		else e.close()
		d.engine = null
		d.opened = false
		d.backgroundStarted = false
		d.outline = null
		d.notes = null
		d.pageThumbs.evictAll()
		d.parked?.let { recycle(it) }
		d.parked = null
	}

	private fun closeTab(d: Doc, switch: Boolean = true, discard: Boolean = false) {
		val i = docs.indexOf(d)
		if (i < 0) return
		// Unsaved notes: write them first, and keep the tab open if that fails.
		if (!discard && d.opened && d.notebookId == null && d.unsaved) {
			saveDoc(d, force = true) { err ->
				if (err == null) closeTab(d, switch)
				else if (!destroying && !isFinishing && d in docs) {
					if (d !== cur) activate(d)
					keepOrDiscard(d, err) { closeTab(d, switch, true) }
				}
			}
			return
		}
		focusPane(false)
		d.book?.let { b -> if (d === cur && d.opened) b.page = pages.page; Store.put(this, b) }
		if (d === cur) { pages.clearAll(); cur = null; hideSelBar(); closeEditor(false) }
		shutDoc(d, discard && d.unsaved)
		docs.removeAt(i)
		if (docs.isEmpty()) { saveTabs(); goLibrary(); return }
		if (switch && cur == null) activate(docs[minOf(i, docs.size - 1)])
		else { renderTabs(); saveTabs() }
	}

	private fun keepOrDiscard(d: Doc, err: String, discard: () -> Unit) {
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Notes not saved in “" + d.title + "”")
			.setMessage("Indexium could not write to this file ($err). Save a copy to keep your notes.")
			.setPositiveButton("Save a copy") { _, _ -> if (d in docs) { if (d !== cur) activate(d); saveCopy() } }
			.setNeutralButton("Retry") { _, _ -> if (d in docs) closeTab(d) }
			.setNegativeButton("Close without saving") { _, _ -> discard() }
			.show()
	}

	private fun closeAllTabs() {
		for (d in docs.toList()) closeTab(d, switch = false)
	}

	private var exiting = false

	/** Saves everything, waits until the files are written, then closes Indexium completely. */
	private fun closeIndexium() {
		if (noteDoc != null) {
			if (!notebookClosing) shutNotebook { noteBox.visibility = View.GONE; placeNotebookPane(); closeIndexium() }
			return
		}
		val d = cur
		if (d != null && d.opened) d.book?.page = pages.page
		for (x in docs) x.book?.let { Store.put(this, it) }
		saveTabs()
		val dirty = docs.filter { it.engine != null && it.unsaved }
		if (dirty.isEmpty()) { exitNow(); return }
		val c = this
		val wait = AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Saving…")
			.setMessage("Indexium closes when your notes are written into the PDF" + (if (dirty.size > 1) "s" else "") + ".")
			.setCancelable(false).create()
		wait.show()
		var left = dirty.size
		var failure: String? = null
		for (x in dirty) {
			saveDoc(x,force = true) { err ->
				if (err != null) failure = err
				left--
				if (left == 0) {
					try { wait.dismiss() } catch (_: Throwable) { }
					if (failure == null) exitNow()
					else dirty.firstOrNull { it.unsaved }?.let { bad -> keepOrDiscard(bad, failure!!) { closeTab(bad, discard = true); if (docs.isNotEmpty()) closeIndexium() } }
				}
			}
		}

	}

	private fun exitNow() {
		if (exiting) return
		exiting = true
		for (x in docs) shutDoc(x)
		// Close the whole app: the Library (under this screen) closes the task.
		startActivity(Intent(this, LibraryActivity::class.java).putExtra(LibraryActivity.EXTRA_EXIT, true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
		finish()
	}

	private fun recycle(p: PageScrollView.Parked) {
		for (b in p.thumbs.values) b.recycle()
		for (b in p.fulls.values) b.recycle()
	}

	private fun saveTabs() = Store.setTabs(this, docs.filter { !it.fromView }.map { it.uri.toString() }, bookDoc()?.takeIf { !it.fromView }?.uri?.toString())

	private fun renderTabs() {
		val c = this
		tabRow.removeAllViews()
		applyLayoutStyle()
		for (d in docs) {
			val active = d === cur
			val chip = LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 4f), 0)
				val r = Ui.dpf(c, 10f)
				background = when {
					d.notebookTabId != null && d.notebookTabId == highlightedTabId && !active -> Ui.round(Ui.ACCENT_SOFT, r, Ui.dp(c, 1f), Ui.ACCENT)
					active -> Ui.round(Ui.PANEL, 0f).apply { cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
					else -> Ui.ripple(null, r)
				}
				isClickable = true
				setOnClickListener { activate(d) }
				setOnLongClickListener { v -> tabMenu(v, d); true }
			}
			if (d.unsaved) chip.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 3f)) },
				LinearLayout.LayoutParams(Ui.dp(c, 6f), Ui.dp(c, 6f)).apply { rightMargin = Ui.dp(c, 6f) })
			chip.addView(Ui.text(c, d.title, 13.5f, if (active) Ui.INK else Ui.MUTED, if (active) Ui.SANS_MEDIUM else Ui.SANS).apply {
				setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 190f)
			})
			chip.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_s)
				imageTintList = ColorStateList.valueOf(if (active) Ui.INK else Ui.MUTED)
				scaleType = ImageView.ScaleType.CENTER
				background = Ui.ripple(null, Ui.dpf(c, 14f))
				setOnClickListener { closeTab(d) }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { leftMargin = Ui.dp(c, 2f) })
			tabRow.addView(chip, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 36f)).apply { rightMargin = Ui.dp(c, 2f) })
			if (active) chip.post { tabScroll.requestChildRectangleOnScreen(tabRow, android.graphics.Rect(chip.left, 0, chip.right, chip.height), false) }
		}
	}

	private fun tabMenu(anchor: View, d: Doc) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Close")
		if (docs.size > 1) m.menu.add(0, 2, 1, "Close other tabs")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> closeTab(d)
				2 -> { activate(d); for (o in docs.filter { it !== d }) closeTab(o, switch = false) }
			}
			true
		}
		m.show()
	}

	private fun plusMenu(anchor: View) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Open PDF…")
		m.menu.add(0, 2, 1, "From the Library")
		val recent = Store.recent(this).filter { b -> docs.none { it.uri.toString() == b.uri || it.book?.key == b.key } }.take(6)
		for ((k, b) in recent.withIndex()) m.menu.add(1, 10 + k, 2 + k, Files.prettyName(b.name))
		m.setOnMenuItemClickListener { item ->
			when {
				item.itemId == 1 -> pickPdf()
				item.itemId == 2 -> goLibrary()
				item.itemId >= 10 -> openTab(Uri.parse(recent[item.itemId - 10].uri))
			}
			true
		}
		m.show()
	}

	private fun pickPdf() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_OPEN) } catch (t: Throwable) { toast("No file picker on this device") }
	}

	private var popupBox: FrameLayout? = null
	private var previewGeneration = 0
	private fun closePopup() {
		previewGeneration++
		popupBox?.let { root.removeView(it) }; popupBox = null
	}

	/* ---------- opening a tab's PDF ---------- */

	private fun startOpen(d: Doc) {
		val origUri = d.uri
		// VIEW guests (N1): open a private writable working copy instead of the read-only,
		// temporary VIEW grant, so annotations save and the tab stays openable after the grant expires.
		// A book picked in Indexium also arrives as an intent, but can be written: it is never a guest.
		val writable = Files.canSave(this, origUri)
		if (writable) d.fromView = false
		val workUri = if (origUri.scheme == "content") try {
			if (d.fromView) Files.workingCopy(this, origUri)
			else if (writable && Files.putBackWorkingCopy(this, origUri)) null
			else Files.existingWorkingCopy(this, origUri)
		} catch (_: Throwable) { null } else null
		val u = workUri ?: origUri
		AppDiagnostics.log(this, "PDF OPEN REQUEST: ${d.title} (scheme=${u.scheme ?: "unknown"})")
		val meta = try {
			// Best-effort persistable grant for every open, VIEW guests included (no-op if the provider won't allow it).
			Files.keepAccess(this, origUri)
			when (u.scheme) {
				"file" -> {
					val file = java.io.File(u.path ?: "")
					if (!file.isFile) throw java.io.FileNotFoundException("The PDF file no longer exists.")
					if (!file.canRead()) throw SecurityException("Android does not allow Indexium to read this file.")
				}
				"content" -> {
					val descriptor = contentResolver.openFileDescriptor(u, "r")
					if (descriptor == null) throw java.io.FileNotFoundException("Android can no longer access this PDF. Reopen it from its original location.")
					descriptor.close()
				}
			}
			Files.meta(this, u)
		} catch (t: Exception) {
			d.error = t.message ?: "The PDF is missing or access was denied."
			AppDiagnostics.log(this, "PDF OPEN FAILED before MuPDF: ${d.title}: ${t.javaClass.simpleName}: ${t.message}")
			if (d === cur) showLoading(d)
			return
		}
		// Identity (key/name/uri) always refers to the ORIGINAL file, even when the engine opens the working copy.
		val idMeta = if (workUri != null) (try { Files.meta(this, origUri) } catch (_: Throwable) { null }) ?: meta else meta
		val key = d.book?.key ?: Files.key(idMeta)
		val b = Store.find(this, key) ?: Store.findByUri(this, origUri.toString()) ?: Book(key, origUri.toString(), idMeta.name, idMeta.size)
		b.key = key
		if (workUri == null) { b.uri = u.toString(); b.name = meta.name; b.size = meta.size }
		else if (d.book == null) { b.name = idMeta.name; b.size = idMeta.size }
		// Record every open (VIEW guests too) so it appears in Recent / the "+" recents menu;
		// guest tabs stay out of the saved-tab list (saveTabs excludes fromView docs).
		b.opened = System.currentTimeMillis()
		Store.put(this, b)
		d.book = b
		d.error = null
		val e = PdfEngine(applicationContext)
		d.engine = e
		e.displayName = idMeta.name
		e.log("file: " + meta.name + ", " + (if (meta.size >= 0) (meta.size / 1024).toString() + " KB" else "size unknown"))
		showLoading(d)
		renderTabs()
		e.open(u) { r -> onOpened(d, e, r, false) }
	}

	private fun onOpened(d: Doc, e: PdfEngine, r: PdfEngine.OpenResult, retry: Boolean) {
		if (d.engine !== e) return
		if (r.needsPassword) {
			Sheets.askPassword(this, retry, { pw -> e.authenticate(pw) { r2 -> onOpened(d, e, r2, true) } }, { closeTab(d) })
			return
		}
		if (!r.ok) {
			d.error = r.error ?: "unknown error"
			AppDiagnostics.log(this, "PDF OPEN FAILED in MuPDF: ${d.title}: ${d.error}")
			if (d === cur) showLoading(d)
			return
		}
		AppDiagnostics.log(this, "PDF OPENED: ${d.title} (${r.pages} pages)")
		d.opened = true
		val b = d.book ?: return
		b.pages = r.pages
		if (b.page >= r.pages) b.page = 0
		if (notesActive && d === mainCur) focusPane(false)
		val thumb = Store.thumb(this, b.key)
		if (!thumb.exists()) e.saveThumb(thumb, 300)
		if (d === cur) showDoc(d)
		if (r.repaired) autoRepair(d)
	}

	private fun showLoading(d: Doc) {
		pages.clearAll()
		titleView.text = d.title
		loading.visibility = View.VISIBLE
		val err = d.error
		loading.getChildAt(0).visibility = if (err == null) View.VISIBLE else View.GONE
		loadingButton.visibility = if (err == null) View.GONE else View.VISIBLE
		loadingText.text = if (err == null) "Opening…" else
			"Indexium can't open this file.\n\n$err\n\nIf it was opened before, Android may no longer allow access to it. Open it again with Open PDF."
		subView.text = if (err == null) "Opening…" else "Could not open"
	}

	private fun showDoc(d: Doc) {
		val e = d.engine ?: return
		val b = d.book ?: return
		titleView.text = d.title
		pages.setPageColour(colourOf(d))
		applyBookOrientation(d)
		applyColourToBars()
		slider.count = e.pageCount
		slider.page = b.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		val parked = d.parked
		d.parked = null
		pages.show(e, b.page, 0f, parked, d.layout, b.crop, b.evenCrop, cropSet(b), b.oddManualCrop, b.evenManualCrop)
		e.setDrawFilter(0, emptySet()) { changed -> if (changed && cur === d) pages.redrawAll() }
		if (tool != Tool.NONE) setTool(tool, keep = true)
		loadMarks()
		loading.visibility = if ((parked != null && parked.fulls.isNotEmpty()) || d.backgroundStarted) View.GONE else View.VISIBLE
		loading.getChildAt(0).visibility = View.VISIBLE
		loadingButton.visibility = View.GONE
		loadingText.text = "Opening…"
		updateSub()
	}

	private fun colourOf(d: Doc?) = d?.book?.colour?.takeIf { it >= 0 }
		?: if (Store.followThemeColour(this)) (if (Ui.isDark(this)) Store.NIGHT else Store.DAY) else Store.defaultColour(this)

	private fun orientKey(d: Doc) = d.book?.key ?: d.uri.toString()

	/** Restores this book's remembered orientation when per-book orientation is on (U11). */
	private fun applyBookOrientation(d: Doc) {
		if (!Store.orientPerBook(this)) return
		requestedOrientation = when (Store.bookOrientation(this, orientKey(d))) {
			android.content.res.Configuration.ORIENTATION_PORTRAIT -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
			android.content.res.Configuration.ORIENTATION_LANDSCAPE -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
			else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
		}
	}

	/** A damaged PDF (MuPDF repaired it while opening): never rewrite the user's file on a mere open —
	 *  offer to save a repaired copy instead (repairedNotice), which needs an explicit yes. */
	private fun autoRepair(d: Doc) {
		if (d === cur) repairedNotice()
	}

	private fun repairedNotice() {
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("This PDF was damaged")
			.setMessage("MuPDF repaired it while opening, which is why it was slow. Save a repaired copy? The copy opens quickly next time, and notes save into it quickly.")
			.setPositiveButton("Save copy") { _, _ -> saveCopy() }
			.setNegativeButton("Not now", null)
			.show()
	}

	private fun saveCopy() {
		val d = cur
		val name = Files.prettyName(d?.book?.name ?: d?.title ?: "Document") + (if (d?.noteCounts?.any { it > 0 } == true) " (annotated).pdf" else " (copy).pdf")
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_SAVE_COPY) } catch (t: Throwable) { toast("No app can save files here") }
	}

	private fun exportNotesPdf() {
		val d = cur ?: return
		if (d.noteCounts.none { it > 0 }) { toast("This PDF has no notes yet"); return }
		val name = d.title + " (notes).pdf"
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_EXPORT) } catch (t: Throwable) { toast("No app can save files here") }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		if (requestCode == REQ_NOTE_FILE) noteFilePickerOpen = false
		if (requestCode == REQ_NB_STORAGE && resultCode != RESULT_OK) { pendingNbBook = null; pendingNbThen = null }
		if (resultCode != RESULT_OK) {
			if (requestCode == REQ_GALLERY || requestCode == REQ_CAMERA) pendingPicture = null
			return
		}
		if (requestCode == REQ_NB_STORAGE) {
			val u = data?.data
			if (u != null) {
				try { Notebooks.setPublicFolder(this, u) } catch (t: Throwable) { toast("Could not use that folder — notebooks will stay in Indexium's folder") }
			}
			Store.setNotebookStorageAsked(this, true)
			resumePendingNotebook()
			return
		}
		if (requestCode == REQ_NB_PNG || requestCode == REQ_NB_TEXT) { data?.data?.let { notebookSaved(requestCode, it) }; return }
		if (requestCode == REQ_CAMERA) {
			val f = cameraFile
			val done = pendingPicture
			pendingPicture = null
			val bm = if (f != null && f.exists()) Art.load(this, Uri.fromFile(f)) else null
			if (bm != null && done != null) done(bm) else toast("No photo was taken")
			return
		}
		val u = data?.data ?: return
		when (requestCode) {
			REQ_FIND_LINK -> {
				val l = pendingLink ?: return
				pendingLink = null
				Files.keepAccess(this, u)
				val meta = Files.meta(this, u)
				val key = Files.key(meta)
				val b = Store.find(this, key) ?: Book(key, u.toString(), meta.name, meta.size)
				b.uri = u.toString(); b.page = l.page
				Store.put(this, b)
				openTab(u)
			}
			REQ_NOTE_FILE -> {
				if (editor.visibility != View.VISIBLE) return
				edNewFiles.add(Pair(u, Files.meta(this, u).name))
				fillEditorAttach()
			}
			REQ_GALLERY -> {
				val done = pendingPicture
				pendingPicture = null
				val bm = Art.load(this, u)
				if (bm != null && done != null) done(bm) else toast("Could not read that picture")
			}
			REQ_ATTACH -> {
				val d = cur ?: return
				val at = pendingAttach ?: return
				pendingAttach = null
				toast("Attaching…")
				d.engine?.addAttachment(at.first, at.second, at.third, u, colourFor("note")) { list, id -> edited(d, at.first, list, "File attached", null, id) }
			}
			REQ_SAVE_COPY -> {
				val e = cur?.engine ?: return
				toast("Saving…")
				e.saveCopy(u) { err -> toast(if (err == null) "Copy saved" else "Could not save: $err") }
			}
			REQ_EXPORT -> {
				val d = cur ?: return
				val e = d.engine ?: return
				val list = d.noteCounts.indices.filter { d.noteCounts[it] > 0 }
				toast("Making the PDF…")
				e.exportPages(list, u) { err -> toast(if (err == null) "Saved: " + list.size + " pages with notes" else "Could not save: $err") }
			}
			REQ_PAGE_EXPORT -> {
				// Extract: pages copied out of [srcUri] into this brand-new file. The source is never written.
				val (srcUri, list) = pendingPageExport ?: return
				pendingPageExport = null
				toast("Making the PDF…")
				fun done(err: String?) {
					if (err == null) toast("Saved extract · " + list.size + " page" + (if (list.size == 1) "" else "s") + " · original untouched")
					else toast("Could not save: $err")
					pageSelection.clear(); pagesSelecting = false
					if (panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES) else pagesHeadRefresh?.invoke()
				}
				val owner = docs.firstOrNull { it.uri == srcUri && it.engine != null } ?: noteDoc?.takeIf { it.uri == srcUri && it.engine != null }
				val eng = owner?.engine
				if (eng != null) eng.exportPages(list, u) { err -> done(err) }
				else {
					val e = cur?.engine
					if (e == null) toast("Open a PDF first") else e.exportPagesFromUri(srcUri, list, u) { err -> done(err) }
				}
			}
			REQ_OPEN -> { Files.keepAccess(this, u); openTab(u) }
		}
	}

	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == Images.REQ_STORAGE) {
			val bm = pendingImage
			pendingImage = null
			if (bm != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) Images.saveToGallery(this, bm)
			else if (bm != null) toast("Indexium needs storage permission to save pictures")
		}
	}

	/* ---------- saving ---------- */

	private fun markDirty(d: Doc) {
		renderTabs()
		updateSub()
		main.removeCallbacks(d.autosave)
		val size = d.book?.size ?: -1L
		if (d.saving) d.saveAgain = true
		if (d === noteDoc && notebookClosing) return
		val isNotebook = d.notebookId != null
		if ((isNotebook || Store.autoSave(this)) && (isNotebook || size in 0..AUTOSAVE_LIMIT)) {
			if (d.saving) d.saveAgain = true else main.postDelayed(d.autosave, if (isNotebook) 1200L else 2500L)
		}
	}

	/** A forced save is a worker-queue barrier: it follows edits already posted even if dirty is not
	 * visible on the main thread yet. Requests arriving during an in-flight save share one next pass. */
	private fun saveDoc(d: Doc, force: Boolean = false, compact: Boolean = false, done: ((String?) -> Unit)? = null) {
		val e = d.engine ?: run { done?.invoke("Document closed"); return }
		main.removeCallbacks(d.autosave)
		if (done != null) d.saveWaiters.add(done)
		d.compactSaveAgain = d.compactSaveAgain || compact
		if (d.saving) { d.saveAgain = true; return }
		if (!force && !e.dirty && !e.pendingEdits && done == null) return
		d.saving = true
		if (!destroying && d === cur) updateSub()
		fun finish(err: String?) {
			d.saving = false; d.saveAgain = false; d.compactSaveAgain = false
			val waiters = d.saveWaiters.toList(); d.saveWaiters.clear()
			if (err == null) { d.savedOnce = true; d.saveProblemShown = false; if (saveBannerDoc === d) hideSaveBanner() }
			if (!destroying) {
				if (err != null && !d.saveProblemShown) {
					d.saveProblemShown = true
					if (d.notebookId != null) { if (waiters.isEmpty()) toast("Notebook not saved: $err") }
					else saveProblem(d,err)
				}
				renderTabs(); if (d === cur) updateSub()
			}
			waiters.forEach { it(err) }
		}
		fun drain() {
			if (d.engine !== e || e.closed) { finish("Document closed"); return }
			if (e.pendingEdits) { main.postDelayed({ drain() },20L); return }
			d.saveAgain = false
			val compactPass = d.compactSaveAgain; d.compactSaveAgain = false
			e.save(false,compactPass) { err ->
				if (destroying) return@save
				if (err != null) { finish(err); return@save }
				if (d.saveAgain || e.dirty || e.pendingEdits || d.compactSaveAgain) { drain(); return@save }
				val id = d.notebookId
				// Debounce public-folder syncs (forced/compact saves always sync):
				// snapshotting + verifying the whole file on every 1.2s autosave is pure churn.
				val syncDue = force || compactPass || System.currentTimeMillis() - d.lastSyncAt >= 30_000L
				if (id != null && syncDue && Notebooks.hasPublicFolder(applicationContext)) {
					d.lastSyncAt = System.currentTimeMillis()
					e.snapshotSaved { snapshot, error ->
						if (destroying) { snapshot?.delete(); return@snapshotSaved }
						if (d.saveAgain || e.dirty || e.pendingEdits || d.compactSaveAgain) {
							snapshot?.delete(); drain()
						} else {
							if (snapshot != null) syncNotebookPublic(id,snapshot)
							else if (!destroying) toast("Notebook saved locally; folder snapshot failed: $error")
							finish(null)
						}
					}
				} else finish(null)
			}
		}
		drain()
	}

	private fun hideSaveBanner() { saveBanner?.visibility = View.GONE }

	private fun saveProblem(d: Doc, err: String) {
		// Non-modal banner (U1): annotating keeps flowing; Retry / Save a copy / Later at the bottom.
		// The full error stays in More → Open log.
		val b = saveBanner; val t = saveBannerText
		if (b != null && t != null) {
			saveBannerDoc = d
			t.text = "Couldn't save into “" + d.title + "”. Your notes are safe here — retry, or save a copy."
			b.visibility = View.VISIBLE
			b.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
			return
		}
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Can't save into “" + d.title + "”")
			.setMessage("Android didn't let Indexium write to this file ($err).\n\nIf you opened it with an older version of Indexium, open it again with Open PDF (that gives permission to save). Or save your notes in a copy.")
			.setPositiveButton("Save a copy") { _, _ -> if (d === cur) saveCopy() }
			.setNegativeButton("Later", null)
			.show()
	}

	/* ---------- PageScrollView.Listener ---------- */

	/** Passes on what a page view reports, only while it is the active one (the book or the notebook). */
	private inner class Router(val v: PageScrollView) : PageScrollView.Listener {
		private val on: Boolean get() = pages === v
		override fun onPageChanged(page: Int) { if (on) this@ReaderActivity.onPageChanged(page) else if (v === notePages) { noteNb?.page = page; updateNotebookFoot() } }
		override fun onTap() { if (on) this@ReaderActivity.onTap() }
		override fun onUserScroll() { if (on) this@ReaderActivity.onUserScroll() }
		override fun onFirstPageShown() { if (v === mainPages) { if (on) this@ReaderActivity.onFirstPageShown() else loading.visibility = View.GONE } }
		override fun onLink(link: PdfEngine.PLink) { if (on) this@ReaderActivity.onLink(link) }
		override fun onSelectionChanged() { if (on) this@ReaderActivity.onSelectionChanged() }
		override fun onHighlighterDone(page: Int, quads: List<FloatArray>) { if (on) this@ReaderActivity.onHighlighterDone(page, quads) }
		override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean, byFinger: Boolean, widthScale: Float) { if (on) this@ReaderActivity.onStroke(page, stroke, highlighter, byFinger, widthScale) }
		override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) { if (on) this@ReaderActivity.onShape(page, kind, x0, y0, x1, y1) }
		override fun onErase(page: Int, ids: List<Int>) { if (on) this@ReaderActivity.onErase(page, ids) }
		override fun onErasePartial(page: Int, path: FloatArray, radius: Float) { if (on) this@ReaderActivity.onErasePartial(page, path, radius) }
		override fun onOpenPicture(page: Int, an: PdfEngine.Annot) { if (on) this@ReaderActivity.onOpenPicture(page, an) }
		override fun onWidget(page: Int, w: PdfEngine.Widget) { if (on) this@ReaderActivity.onWidget(page, w) }
		override fun onPlaceNote(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onPlaceNote(page, x, y) }
		override fun onLongPressEmpty(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onLongPressEmpty(page, x, y) }
		override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) { if (on) this@ReaderActivity.onMoveAnnot(page, id, dx, dy) }
		override fun onMoveAnnotAcross(fromPage: Int, id: Int, toPage: Int, newX: Float, newY: Float) { if (on) this@ReaderActivity.onMoveAnnotAcross(fromPage, id, toPage, newX, newY) }
		override fun onObjChange(page: Int, id: Int, o: Obj) { if (on) this@ReaderActivity.onObjChange(page, id, o) }
		override fun onArrowChange(page: Int, id: Int, arrow: PdfEngine.ArrowVal) { if (on) this@ReaderActivity.onArrowChange(page, id, arrow) }
		override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) { if (on) this@ReaderActivity.onPlace(page, x0, y0, x1, y1, dragged) }
		override fun onResize(page: Int, id: Int, from: RectF, to: RectF) { if (on) this@ReaderActivity.onResize(page, id, from, to) }
		override fun onEditSelected() { if (on) this@ReaderActivity.onEditSelected() }
		override fun onStylusButtonTap() { if (on) this@ReaderActivity.onStylusButtonTap() }
	}

	override fun onPageChanged(page: Int) {
		slider.page = page
		cur?.book?.page = page
		updateSub()
	}

	override fun onTap() {
		if (editor.visibility == View.VISIBLE) { if (inline != null) closeEditor(true); return }
		if (notePop != null) { pages.clearSelection(); return }
		if (popupBox != null) { closePopup(); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (panel.visibility == View.VISIBLE && !isWide()) { closePanel(); return }
		showBars(!barsShown)
	}

	override fun onUserScroll() {
		if (barsShown && Store.hideBars(this) && panel.visibility != View.VISIBLE && tool == Tool.NONE &&
			pages.selection == null && pages.selectedAnnot == null && editor.visibility != View.VISIBLE) showBars(false)
		if (emptyPress != null) { emptyPress = null; updateSelBar() }
	}

	override fun onFirstPageShown() {
		loading.visibility = View.GONE
		val d = cur ?: return
		val e = d.engine ?: return
		if (d.backgroundStarted) return
		d.backgroundStarted = true
		e.measurePages { if (cur === d) pages.sizesChanged() }
		if (e.isPdf) rescanNotes(d)
	}

	private fun rescanNotes(d: Doc) {
		val e = d.engine ?: return
		d.noteCounts = IntArray(e.pageCount)
		d.noteColours = IntArray(e.pageCount)
		e.scanNotes { from, counts, cols ->
			for (k in counts.indices) if (from + k < d.noteCounts.size) { d.noteCounts[from + k] = counts[k]; d.noteColours[from + k] = cols[k] }
			noteCountsChanged(d)
		}
	}

	/** Slider marks: each page with notes, in the colour of its first note. */
	private fun sliderMarks(d: Doc): IntArray {
		val n = d.noteCounts.size
		return IntArray(n) { if (d.noteCounts[it] > 0) (d.noteColours.getOrNull(it)?.takeIf { c -> c != 0 } ?: Ui.MARK) else 0 }
	}

	/** Slider dots: pages where the current search found something. */
	private fun sliderHits(d: Doc): BooleanArray {
		val n = d.engine?.pageCount ?: 0
		val a = BooleanArray(n)
		for (h in d.hits) if (h.page in 0 until n) a[h.page] = true
		return a
	}

	private fun noteCountsChanged(d: Doc) {
		d.totalNotes = d.noteCounts.sum()
		d.book?.notes = d.totalNotes
		if (d === cur) {
			slider.setMarks(sliderMarks(d))
			updateSub()
		}
	}

	override fun onLink(link: PdfEngine.PLink) {
		val u = link.uri
		if (u != null) confirmOpenUrl(u)
		else if (link.page >= 0) pages.goToPage(link.page)
	}

	/** A link from a PDF or a note: only http, https and mailto, and only after the reader has seen the full address. */
	private fun confirmOpenUrl(u: String) {
		if (!NoteLink.isSafeWeb(u)) { toast("Blocked a link that is not a web or mail address"); return }
		AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Open this link?").setMessage(u.trim())
			.setPositiveButton("Open") { _, _ ->
				val i = Intent(Intent.ACTION_VIEW, Uri.parse(u.trim())).addCategory(Intent.CATEGORY_BROWSABLE)
				try { startActivity(i) } catch (_: Throwable) { toast("No app can open $u") }
			}
			.setNegativeButton("Cancel", null).show()
	}

	/** A file from inside a PDF was put there by whoever made the PDF: risky types are refused, others need a yes. */
	private fun confirmOpenEmbedded(f: java.io.File, open: () -> Unit) {
		if (f.extension.lowercase() in RISKY_EXT) { toast("Indexium will not open ." + f.extension.lowercase() + " files from a PDF. Use Share to save it."); return }
		AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Open this file?")
			.setMessage("\"" + f.name + "\" came from inside the PDF. Only open it if you trust where the PDF came from.")
			.setPositiveButton("Open") { _, _ -> open() }
			.setNegativeButton("Cancel", null).show()
	}

	/** Refuses file:// addresses inside Indexium's own storage (another app could point at them). */
	private fun allowedIncoming(u: Uri): Boolean {
		val scheme = u.scheme?.lowercase()
		if (scheme == "content") {
			val t = try { contentResolver.getType(u) } catch (_: Throwable) { null }
			val ok = t == null || t == "application/pdf" || t == "application/octet-stream" || t == "application/x-pdf"
			if (!ok) toast("Indexium opens PDFs only")
			return ok
		}
		if (scheme != "file") return false
		if (!(u.path ?: "").lowercase().endsWith(".pdf")) { toast("Indexium opens PDFs only"); return false }
		return try {
			val p = java.io.File(u.path ?: return false).canonicalPath
			val own = mutableListOf(java.io.File(applicationInfo.dataDir).canonicalPath)
			if (android.os.Build.VERSION.SDK_INT >= 24) own.add(java.io.File(applicationInfo.deviceProtectedDataDir).canonicalPath)
			own.none { p == it || p.startsWith(it + "/") }
		} catch (_: Throwable) { false }
	}

	override fun onSelectionChanged() {
		// Tapping something else while writing on the page keeps what was written.
		if (inline != null && editor.visibility == View.VISIBLE && (pages.selection != null || pages.selectedAnnot != null)) closeEditor(true)
		emptyPress = null
		updateSelBar()
	}

	override fun onHighlighterDone(page: Int, quads: List<FloatArray>) {
		val d = cur ?: return
		val e = d.engine ?: return
		val type = markType(Store.markKind(this))
		val col = colourFor("highlighter")
		e.addMarkup(page, type, quads, col, null, null, emptyList()) { list, _ -> edited(d, page, list, markLabel(type)) }
	}

	override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean, byFinger: Boolean, widthScale: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		// Touch-only devices have no stylus to separate drawing from scrolling:
		// a finger drag that reads as a scroll attempt (long, straight,
		// vertical-dominant — see isScrollLikeStroke) is dropped instead of
		// saved, and the pen goes silent so the next drags scroll until the pen
		// is reselected. Real writing strokes keep the pen active, so freehand
		// writing is uninterrupted; stylus strokes are always kept. (On stylus
		// devices fingers already navigate via Store.stylusSeen/fingerNav.)
		if (byFinger && isScrollLikeStroke(page, stroke)) { setTool(Tool.NONE); return }
		if (highlighter) e.addInk(page, stroke, colourFor("hpen"), 12f, 0.35f) { list, _ -> edited(d, page, list, null) }
		else e.addInk(page, stroke, colourFor("pen"), (if (Store.penWide(this)) 4f else 1.5f) * widthScale, 1f) { list, _ -> edited(d, page, list, null) }
	}

	/** Barrel-button tap while hovering: toggle between pen and eraser. */
	override fun onStylusButtonTap() {
		if (tool == Tool.ERASER) setTool(Tool.PEN, keep = true)
		else if (tool == Tool.PEN || tool == Tool.HPEN) setTool(Tool.ERASER, keep = true)
	}

	/** True when a finger stroke reads as a page‑scroll attempt: long on screen
	 *  (over 120dp tall), vertical‑dominant (height at least 3× width) and straight
	 *  (path length within 1.35× the end‑to‑end distance). Writing strokes are short
	 *  and curved on screen, so they never match at any zoom. */
	private fun isScrollLikeStroke(page: Int, stroke: FloatArray): Boolean {
		if (stroke.size < 4) return false
		val k = pages.screenScale(page)
		var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
		var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
		var path = 0f
		var i = 0
		while (i < stroke.size - 1) {
			val x = stroke[i]; val y = stroke[i + 1]
			minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
			if (i + 3 < stroke.size) path += Math.hypot((stroke[i + 2] - x).toDouble(), (stroke[i + 3] - y).toDouble()).toFloat()
			i += 2
		}
		val h = (maxY - minY) * k; val w = (maxX - minX) * k
		if (h < Ui.dp(this, 120f) || h < w * 3f) return false
		val dx = (stroke[stroke.size - 2] - stroke[0]) * k
		val dy = (stroke[stroke.size - 1] - stroke[1]) * k
		val disp = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
		return disp > 0f && path * k / disp < 1.35f
	}

	override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		e.addShape(page, kind, x0, y0, x1, y1, colourFor("pen"), if (Store.penWide(this)) 3f else 1.5f) { list, _ -> edited(d, page, list, "Shape added") }
		// As with a pen stroke: one shape object (box, oval, line, arrow), then
		// the tool goes silent and touches only scroll until it is reselected.
		setTool(Tool.NONE)
	}

	override fun onErase(page: Int, ids: List<Int>) {
		val d = cur ?: return
		d.engine?.deleteAnnots(page, ids) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onErasePartial(page: Int, path: FloatArray, radius: Float) {
		val d = cur ?: return
		d.engine?.eraseInk(page, path, radius) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onPlaceNote(page: Int, x: Float, y: Float) {
		openEditor(EditTarget.NewNote(page, x - 10f, y - 10f, colourFor("note")), "")
	}

	override fun onLongPressEmpty(page: Int, x: Float, y: Float) {
		if (cur?.engine?.isPdf != true) return
		emptyPress = Triple(page, x, y)
		updateSelBar()
	}

	override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) {
		val d = cur ?: return
		d.engine?.moveAnnot(page, id, dx, dy) { list, nid -> edited(d, page, list, "Moved", { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onMoveAnnotAcross(fromPage: Int, id: Int, toPage: Int, newX: Float, newY: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		e.moveAnnotAcross(fromPage, id, toPage, newX, newY) { _, nid ->
			if (nid == 0) { toast("That didn't work. More → Open log has details."); return@moveAnnotAcross }
			e.annots(toPage) { tl ->
				edited(d, toPage, tl, "Moved to page " + (toPage + 1), { n -> if (n != 0) pages.selectAnnotById(toPage, n) }, nid)
				e.annots(fromPage) { fl -> if (fl != null) edited(d, fromPage, fl, null) }
			}
		}
	}

	override fun onObjChange(page: Int, id: Int, o: Obj) {
		val d = cur ?: return
		if (o.kind == Obj.STAMP) Store.setStampH(this, o.box.height())
		d.engine?.updateObj(page, id, o) { list, nid -> edited(d, page, list, null, { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onArrowChange(page: Int, id: Int, arrow: PdfEngine.ArrowVal) {
		val d = cur ?: return
		d.engine?.setArrow(page, id, arrow) { list, nid -> edited(d, page, list, null, { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onOpenPicture(page: Int, an: PdfEngine.Annot) = openPictures(page, an.id, 0)

	/** Filling in a form field. */
	override fun onWidget(page: Int, w: PdfEngine.Widget) {
		val d = cur ?: return
		val e = d.engine ?: return
		val done: (List<PdfEngine.Annot>?, Int) -> Unit = { list, _ -> edited(d, page, list, "Filled in") }
		when (w.type) {
			com.artifex.mupdf.fitz.PDFWidget.TYPE_CHECKBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_RADIOBUTTON -> e.setWidget(page, w.id, null, done)
			com.artifex.mupdf.fitz.PDFWidget.TYPE_COMBOBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_LISTBOX -> {
				if (w.options.isEmpty()) return
				AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle(w.name.ifEmpty { "Choose" })
					.setSingleChoiceItems(w.options, w.options.indexOf(w.value)) { dlg, which -> dlg.dismiss(); e.setWidget(page, w.id, w.options[which], done) }
					.setNegativeButton("Cancel", null).show()
			}
			else -> {
				val c = this
				val et = Ui.styleEditText(EditText(c)).apply {
					setText(w.value)
					setSelection(text.length)
					if (w.multiline) { minLines = 3; gravity = Gravity.TOP } else setSingleLine()
				}
				val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(et) }
				val dlg = AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle(w.name.ifEmpty { "Fill in" }).setView(pad)
					.setPositiveButton("OK") { _, _ -> e.setWidget(page, w.id, et.text.toString(), done) }
					.setNegativeButton("Cancel", null).create()
				dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
				dlg.show()
			}
		}
	}

	private fun markType(k: Int) = when (k) {
		1 -> PDFAnnotation.TYPE_UNDERLINE
		2 -> PDFAnnotation.TYPE_STRIKE_OUT
		3 -> PDFAnnotation.TYPE_SQUIGGLY
		else -> PDFAnnotation.TYPE_HIGHLIGHT
	}

	private fun markLabel(type: Int) = when (type) {
		PDFAnnotation.TYPE_UNDERLINE -> "Underlined"
		PDFAnnotation.TYPE_STRIKE_OUT -> "Struck out"
		PDFAnnotation.TYPE_SQUIGGLY -> "Squiggled"
		else -> "Highlighted"
	}

	/** After any edit: redraw the page, mark unsaved, update counts and the Notes panel, offer Undo. */
	private fun edited(d: Doc, page: Int, list: List<PdfEngine.Annot>?, label: String?, then: ((Int) -> Unit)? = null, newId: Int = 0) {
		if (destroying) return
		if (list == null) { toast("That didn't work. More → Open log has details."); return }
		val view = when { d === noteDoc -> notePages; d === bookDoc() -> mainPages; else -> null }
		view?.pageEdited(page, list)
		d.thumbRevision++; d.pageThumbs.remove(page)
		markDirty(d)
		if (newId != 0) { lastAddedDoc = d; lastAddedPage = page; lastAddedId = newId }
		d.notes = null
		if (d === cur && panel.visibility == View.VISIBLE && panelTab in setOf(P_NOTES, P_PAGES)) showPanelTab(panelTab)
		d.engine?.notesOnPage(page) { c ->
			if (page < d.noteCounts.size) {
				d.noteCounts[page] = c
				if (page < d.noteColours.size) d.noteColours[page] = list.firstOrNull { !it.hidden && it.type != PDFAnnotation.TYPE_LINK && it.type != PDFAnnotation.TYPE_POPUP }?.color ?: 0
				noteCountsChanged(d)
			}
		}
		// Undo works on the active side: something added to the other side just says so.
		if (label != null) { if (d === cur) showUndo(label, false) else toast(label) }
		then?.invoke(newId)
	}

	/* ---------- undo ---------- */

	private fun showUndo(label: String, redo: Boolean) {
		undoText.text = label
		undoAction.text = if (redo) "Redo" else "Undo"
		undoAction.setOnClickListener { undo(redo) }
		undoBar.visibility = View.VISIBLE
		undoBar.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
		main.removeCallbacks(hideUndo)
		main.postDelayed(hideUndo, 4500)
	}

	private fun undo(redo: Boolean) {
		val d = cur ?: return
		val e = d.engine ?: return
		undoBar.visibility = View.GONE
		pages.clearSelection()
		e.undo(redo) { ok ->
			if (!ok && !redo && lastAddedDoc === d && lastAddedId != 0) {
				// The engine undo stack is cleared by the autosave attempt that follows each edit,
				// so a later Undo (e.g. from More) finds nothing. Fall back to deleting the
				// annotation we last added — the same path the snackbar Undo takes while it lasts.
				val pg = lastAddedPage; val aid = lastAddedId; lastAddedDoc = null; lastAddedId = 0
				e.deleteAnnots(pg, listOf(aid)) { list2, _ ->
					if (list2 == null) { toast("Nothing to undo"); return@deleteAnnots }
					if (d === cur) pages.refreshAll()
					d.thumbRevision++; d.pageThumbs.evictAll()
					markDirty(d)
					d.notes = null
					rescanNotes(d)
					if (d === cur && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES)
					showUndo("Undone", true)
				}
				return@undo
			}
			if (!ok) { toast(if (redo) "Nothing to redo" else "Nothing to undo"); return@undo }
			if (d === cur) pages.refreshAll()
			d.thumbRevision++; d.pageThumbs.evictAll()
			markDirty(d)
			d.notes = null
			rescanNotes(d)
			if (d === cur && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES)
			showUndo(if (redo) "Redone" else "Undone", !redo)
		}
	}

	/* ---------- tools ---------- */

	private fun colourFor(tool: String) =
		if (Store.toolUseCustom(this, tool)) Store.toolCustomColour(this, tool)
		else colours[Store.toolColour(this, tool)]

	private fun toolKey(t: Tool) = when (t) { Tool.HIGHLIGHTER -> "highlighter"; Tool.NOTE -> "note"; Tool.HPEN -> "hpen"; else -> "pen" }

	private fun toolWidth(t: Tool): Float = when (t) { Tool.HPEN -> 12f; Tool.SHAPE -> if (Store.penWide(this)) 3f else 1.5f; else -> if (Store.penWide(this)) 4f else 1.5f }

	private fun setTool(t: Tool, keep: Boolean = false) {
		if (!keep && t != Tool.NONE && cur?.engine?.isPdf != true) { toast("Notes can only be added to PDF files"); return }
		if (t == Tool.PEN) AppDiagnostics.log(this, "PEN ACTIVATION START: document=${cur?.title ?: "none"}, opened=${cur?.opened == true}, engineReady=${cur?.engine?.isPdf == true}")
		try {
			tool = t
			pages.clearSelection()
			pages.shapeKind = Store.shapeKind(this)
			pages.eraserPartial = Store.eraserPartial(this)
			pages.setTool(t, colourFor(toolKey(t)), toolWidth(t))
			pages.placeKind = placeKind
			markDock()
			fillToolStrip()
			if (t != Tool.NONE) showBars(true)
			main.post { marginToolStrip() }
			if (t == Tool.PEN) AppDiagnostics.log(this, "PEN ACTIVATION COMPLETE")
		} catch (e: Throwable) {
			AppDiagnostics.log(this, "TOOL ACTIVATION FAILED: ${t.name}: ${e.javaClass.simpleName}: ${e.message}")
			tool = Tool.NONE
			toast(if (t == Tool.PEN) "Pen could not be activated. Diagnostic log saved." else "Tool could not be activated. Diagnostic log saved.")
		}
	}

	/* ---------- the bottom bar (arranged in Settings) ---------- */

	/** Height of the horizontal slider row in the bottom bar (Standard size; no setting). */
	private fun sliderRowDp() = 46f

	private fun buildDock() {
		val c = this
		dockIds = Store.mainBar(c)
		val left = Store.toolDockPos(c) == 1
		dock.removeAllViews()
		val list = ArrayList<Pair<String, LinearLayout>>()
		// Reflow to the room each tile actually gets (+1 for More): in the
		// bottom bar that is screen width / count, on the left edge it is the
		// height left between the bars / count. Icon size, label size and
		// tile height step down through tiers, long labels switch to their
		// short dock wording, and a side dock too short for readable text
		// drops the labels (icons stay, full names remain the content
		// descriptions) rather than truncating them. Ui.tile also auto-shrinks
		// the label within its tier, so any other resize stays one line.
		// root.width/height are 0 at first build: fall back to the display.
		dock.orientation = if (left) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
		dock.gravity = Gravity.CENTER
		dock.setBackgroundColor(Ui.PANEL)
		dock.setPadding(Ui.dp(c, if (left) 3f else 4f), Ui.dp(c, if (left) 6f else 0f), Ui.dp(c, if (left) 3f else 4f), Ui.dp(c, if (left) 6f else 4f))
		val count = dockIds.size + 1
		val dm = c.resources.displayMetrics
		val windowWDp = if (root.width > 0) root.width / dm.density else dm.widthPixels / dm.density
		val windowHDp = if (root.height > 0) root.height / dm.density else dm.heightPixels / dm.density
		val limitingDp = if (left) {
			val topReserve = if (::topWrap.isInitialized && topWrap.height > 0) topWrap.height / dm.density else 110f
			val bottomReserve = when {
				::bottomBar.isInitialized && bottomBar.height > 0 -> bottomBar.height / dm.density
				Store.sliderVertical(c) -> 0f
				else -> 50f // the horizontal slider row; the tool strip may add more later
			}
			maxOf(120f, windowHDp - topReserve - bottomReserve - 16f) / count
		} else (windowWDp - 8f) / count
		var iconDp = 24f; var maxSp = 11; var tileMinH = 54f; var showLabels = true
		when {
			limitingDp >= 84f -> { iconDp = 26f; maxSp = 12; tileMinH = 58f }
			limitingDp >= 68f -> { iconDp = 24f; maxSp = 11; tileMinH = 54f }
			limitingDp >= 56f -> { iconDp = 22f; maxSp = 10; tileMinH = 50f }
			limitingDp >= 46f -> { iconDp = 20f; maxSp = 9; tileMinH = 46f }
			limitingDp >= 38f -> { iconDp = 19f; maxSp = 8; tileMinH = 44f }
			else -> { iconDp = 18f; maxSp = 8; tileMinH = 40f; showLabels = false }
		}
		iconDp = iconDp.coerceIn(17f, 30f)
		maxSp = (maxSp + 0.5f).toInt().coerceIn(8, 13)
		tileMinH = tileMinH.coerceIn(38f, 68f)
		if (slim() && !left) { showLabels = false; tileMinH = 36f; iconDp = 20f }
		val minSp = 8
		if (left) tileMinH = minOf(tileMinH, maxOf(limitingDp, 34f))
		val compact = limitingDp < 72f
		fun dockLabel(id: String) = if (compact) Store.itemShortLabel(id) else Store.itemLabel(id)
		for (id in dockIds) list.add(Pair(id, Ui.tile(c, Store.itemIcon(id), dockLabel(id), iconDp = iconDp, labelSp = maxSp.toFloat(), minLabelSp = minSp, maxLabelSp = maxSp, minHeightDp = tileMinH, showLabel = showLabels) { v -> runItem(id, v) }))
		list.add(Pair("more", Ui.tile(c, R.drawable.ic_more, "More", iconDp = iconDp, labelSp = maxSp.toFloat(), minLabelSp = minSp, maxLabelSp = maxSp, minHeightDp = tileMinH, showLabel = showLabels) { moreSheet() }))
		dockTiles = list
		// Left width from the longest label actually shown; total height for centring.
		dockWidthDp = if (showLabels) {
			val longest = (dockIds.map { dockLabel(it) } + "More").maxOf { it.length }
			(longest * maxSp * 0.62f + 14f).coerceIn(54f, 92f)
		} else (iconDp + 18f).coerceIn(48f, 64f)
		dockHeightDp = count * tileMinH + if (left) 12f else 4f
		// Wrap heights (minimumHeight on the tile keeps them equal) so large
		// system font scales grow the row instead of clipping the label.
		for ((_, t) in list) {
			if (left) dock.addView(t, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
			else dock.addView(t, Ui.lp(0, Ui.WRAP, 1f))
		}
		markDock()
	}

	/** Attaches the tool dock where Settings puts it: in the bottom bar, or as a
	 *  vertical strip on the left edge just above the pages (below the notebook
	 *  pane, the top bar and the side panel in z-order). No-op re-parenting when
	 *  it is already in the right place; only the width is refreshed. */
	private fun placeDock() {
		val left = Store.toolDockPos(this) == 1
		val dest: ViewGroup = if (left) root else bottomBar
		if (dock.parent !== dest) {
			(dock.parent as? ViewGroup)?.removeView(dock)
			dock.elevation = if (left) Ui.dpf(this, 2.5f) else 0f
			if (left) root.addView(dock, root.indexOfChild(mainPages) + 1,
				Ui.flp(Ui.dp(this, dockWidthDp), Ui.WRAP, Gravity.LEFT or Gravity.TOP))
			else bottomBar.addView(dock, Ui.lp(Ui.MATCH, Ui.WRAP))
		}
		dockOnLeft = left
		if (left) {
			val lp = dock.layoutParams as? FrameLayout.LayoutParams
			val w = Ui.dp(this, dockWidthDp)
			if (lp != null && lp.width != w) { lp.width = w; dock.layoutParams = lp }
		}
		applyBarGeometry()
	}

	private fun penFamily(t: Tool) = t in setOf(Tool.PEN, Tool.HPEN, Tool.SHAPE, Tool.ERASER)

	private fun markDock() {
		for ((id, tile) in dockTiles) {
			val on = when (id) {
				"highlighter" -> tool == Tool.HIGHLIGHTER
				"gesture" -> tool == Tool.SELECT
				"pen" -> penFamily(tool)
				"note" -> tool == Tool.NOTE
				else -> tool == Tool.PLACE && placeKind == id
			}
			tile.background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(this, 10f)) else Ui.ripple(null, Ui.dpf(this, 10f))
		}
	}

	/** Runs a bar / More item. Things that go somewhere on the page wait for a tap there. */
	private fun runItem(id: String, anchor: View?) {
		when (id) {
			"contents" -> {
				// Contents always opens the original book — even while the floating notebook is focused.
				when {
					notesActive -> { focusPane(false); togglePanel(P_CONTENTS) }
					cur?.notebookTabId != null -> {
						openOriginalForNotebookTab()
						main.postDelayed({ if (!isDestroyed && !isFinishing) togglePanel(P_CONTENTS) }, 400)
					}
					else -> togglePanel(lastSideTab)
				}
			}
			"highlighter" -> setTool(if (tool == Tool.HIGHLIGHTER) Tool.NONE else Tool.HIGHLIGHTER)
			"pen" -> setTool(if (penFamily(tool)) Tool.NONE else Tool.PEN)
			"note" -> setTool(if (tool == Tool.NOTE) Tool.NONE else Tool.NOTE)
			"textbox", "typewriter", "picture", "stamp", "file" -> {
				if (tool == Tool.PLACE && placeKind == id) { setTool(Tool.NONE); return }
				placeKind = id
				setTool(Tool.PLACE)
			}
			"capture" -> capture()
			"gesture" -> setTool(if (tool == Tool.SELECT) Tool.NONE else Tool.SELECT)
			"notebook" -> toggleNotebook()
			"goto" -> goToDialog()
			"pages" -> { pagesSelecting = true; openPanel(P_PAGES) }
			"search" -> togglePanel(P_SEARCH)
			"undo" -> undo(false)
		}
	}

	/** A tap while placing. */
	override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) {
		val kind = placeKind
		val anchor: View = bottomBar
		setTool(Tool.NONE)
		when (kind) {
			"textbox" -> newObj(page, Obj.TEXTBOX, RectF(x0, y0, x0 + 120f, y0 + 20f), Float.NaN, Float.NaN)
			"typewriter" -> newObj(page, Obj.TYPEWRITER, RectF(x0, y0 - 8f, x0 + 120f, y0 + 8f), Float.NaN, Float.NaN)
			"picture" -> pictureSource(anchor) { bm -> addPictureAt(page, x0, y0, bm) }
			"stamp" -> stampMenu(anchor, page, x0, y0)
			"file" -> { pendingAttach = Triple(page, x0, y0); pickAttachment() }
		}
	}

	override fun onEditSelected() = editSelected()

	override fun onResize(page: Int, id: Int, from: RectF, to: RectF) {
		val d = cur ?: return
		d.engine?.resizeAnnot(page, id, from, to) { list, _ -> edited(d, page, list, "Resized", { pages.selectAnnotById(page, id) }) }
	}

	/** Tells the engine what to leave out when drawing: the object being written. */
	private fun applyFilter(then: (() -> Unit)? = null) {
		val d = cur ?: return
		val e = d.engine ?: return
		val skip = if (inlineExisting != 0) setOf(inlineExisting) else emptySet()
		e.setDrawFilter(0, skip) { changed -> if (cur === d) { if (changed) pages.redrawAll(); then?.invoke() } }
	}

	private fun sep(): View = View(this).apply { setBackgroundColor(Ui.LINE); layoutParams = LinearLayout.LayoutParams(1, Ui.dp(context, 24f)).apply { setMargins(Ui.dp(context, 8f), 0, Ui.dp(context, 8f), 0) } }

	/** Tap a dot to use that colour; tap the selected dot again (or hold any dot) to edit
	 *  that colour right here — the GoodNotes/Notability tap-again pattern. Editing a
	 *  slot's RGB lives on the strip now; Settings keeps no colour editing.
	 *
	 *  [applyToSelection] is set when the edit was started from a selected
	 *  highlight/object (selection bar or note popover): picking the new colour
	 *  then also recolours that annotation (or highlights the selected text), so
	 *  the colour lands on the object in the same gesture instead of only
	 *  changing the palette and needing a second tap on the dot. From the tool
	 *  strip there is no selected object, so the palette alone is edited. */
	private fun editSlotColour(i: Int, applyToSelection: Boolean = false) {
		val c = this
		val title = "Colour " + (i + 1) + if (applyToSelection) " — tap a swatch to apply it here" else " — tap a swatch to apply"
		Sheets.pickColour(c, title, colours[i], applyOnSwatch = true) { nc ->
			val all = colours.copyOf()
			all[i] = nc
			colours = all
			Store.setColours(c, all)
			// Refresh in place (C1): no setTool(), so the selection, popover and editor stay open.
			pages.setTool(tool, colourFor(toolKey(tool)), toolWidth(tool))
			fillToolStrip()
			notePop?.refreshColours(all, pages.selectedAnnot?.second?.color ?: colourFor(toolKey(tool)))
			if (editor.visibility == View.VISIBLE) fillEditorTools()
			else { selBar.tag = null; updateSelBar() }
			if (applyToSelection && editor.visibility != View.VISIBLE) {
				val sa = pages.selectedAnnot
				when {
					sa != null -> {
						val k = sa.second.obj?.kind
						if (k == Obj.TEXTBOX || k == Obj.TYPEWRITER) Store.setToolColour(c, "note", i)
						recolour(nc)
					}
					pages.selection != null -> markup(PDFAnnotation.TYPE_HIGHLIGHT, i)
				}
			}
		}
	}

	/** The strip's "+" dot: a custom colour for this family only (GoodNotes-style).
	 *  Tap it to pick/activate it, tap it again (or hold it) to change it; tapping a slot clears it. */
	private fun editCustomColour(key: String) {
		val c = this
		val initial = if (Store.toolUseCustom(c, key)) Store.toolCustomColour(c, key) else colourFor(key)
		Sheets.pickColour(c, "Custom colour — tap a swatch to use it", initial, applyOnSwatch = true) { nc ->
			Store.setToolCustomColour(c, key, nc)
			Store.setToolUseCustom(c, key, true)
			setTool(tool, keep = true)
		}
	}

	private fun colourDots(row: LinearLayout, key: String, enabled: Boolean) {
		val c = this
		val sel = Store.toolColour(c, key)
		val useCustom = enabled && Store.toolUseCustom(c, key)
		for (i in 0..3) {
			row.addView(View(c).apply {
				val on = i == sel && enabled && !useCustom
				background = Ui.ripple(Ui.round(colours[i], Ui.dpf(c, 13f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 13f))
				alpha = if (enabled) 1f else 0.4f
				isClickable = true
				contentDescription = "Colour " + (i + 1) + (if (on) " (in use — tap again to edit)" else "")
				setOnClickListener {
					if (enabled && i == sel && !useCustom) { editSlotColour(i); return@setOnClickListener }
					Store.setToolColour(c, key, i)
					Store.setToolUseCustom(c, key, false)
					if (tool == Tool.ERASER) tool = Tool.PEN
					setTool(tool, keep = true)
				}
				if (enabled) setOnLongClickListener { editSlotColour(i); true }
			}, LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
		}
		val custom = Store.toolCustomColour(c, key)
		row.addView(TextView(c).apply {
			text = "+"
			textSize = 16f
			gravity = Gravity.CENTER
			includeFontPadding = false
			setTextColor(if (useCustom) Color.WHITE else Ui.INK)
			background = Ui.ripple(Ui.round(if (useCustom) custom else Ui.CARD, Ui.dpf(c, 13f), Ui.dp(c, if (useCustom) 3f else 1f), if (useCustom) Ui.INK else Ui.LINE), Ui.dpf(c, 13f))
			alpha = if (enabled) 1f else 0.4f
			isClickable = true
			contentDescription = if (useCustom) "Custom colour (tap again to edit)" else "Custom colour"
			setOnClickListener { if (enabled) editCustomColour(key) }
			if (enabled) setOnLongClickListener { editCustomColour(key); true }
		}, LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
	}

	private fun fillToolStrip() {
		val c = this
		toolStrip.removeAllViews()
		// Markup pens float on the left of a tablet or sideways phone; otherwise the strip is in the lower bar.
		val side = penBarFloats()
		placeToolStrip(side)
		if (::slider.isInitialized && !slider.vertical) slider.visibility = if (side) View.GONE else View.VISIBLE
		if (side) bottomBar.post { marginToolStrip() }
		if (tool == Tool.NONE) { toolStrip.visibility = View.GONE; return }
		toolStrip.visibility = View.VISIBLE
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0) }
		when (tool) {
			Tool.NOTE -> {
				row.addView(Ui.text(c, "Tap the page where the note goes", 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				colourDots(row, "note", true)
				// Saved note colours: tap to use, long-press to delete, + to save the current one.
				row.addView(sep())
				val nstyles = Store.noteStyles(c)
				for (st in nstyles) row.addView(noteStyleChip(st, nstyles))
				row.addView(stripText("+", false) {
					val ns = Store.NoteStyle(Store.toolColour(c, "note"),
						if (Store.toolUseCustom(c, "note")) Store.toolCustomColour(c, "note") else 0)
					val l = Store.noteStyles(c)
					if (l.none { it.colour == ns.colour && it.rgb == ns.rgb }) { l.add(ns); Store.setNoteStyles(c, l.takeLast(6)); toast("Style saved") }
					fillToolStrip()
				})
			}
			Tool.PLACE -> {
				val hint = when (placeKind) {
					"picture" -> "Tap where the picture goes"
					"stamp" -> "Tap where the stamp goes"
					"file" -> "Tap where the file goes"
					else -> "Tap where the text goes"
				}
				row.addView(Ui.text(c, hint, 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				if (placeKind == "textbox") colourDots(row, "note", true)
			}
			Tool.SELECT -> {
				row.addView(Ui.text(c, "Drag under text to select", 13f, Ui.MUTED))
			}
			Tool.HIGHLIGHTER -> {
				colourDots(row, "highlighter", true)
				row.addView(sep())
				val k = Store.markKind(c)
				for ((i, lbl) in listOf("H", "U", "S", "~").withIndex()) row.addView(stripText(lbl, k == i) { Store.setMarkKind(c, i); fillToolStrip() })
				// Saved marker styles: tap to use, long-press to delete, + to save the current one.
				row.addView(sep())
				val mstyles = Store.markerStyles(c)
				for (st in mstyles) row.addView(markerStyleChip(st, mstyles))
				row.addView(stripText("+", false) {
					val ns = Store.MarkerStyle(Store.markKind(c), Store.toolColour(c, "highlighter"),
						if (Store.toolUseCustom(c, "highlighter")) Store.toolCustomColour(c, "highlighter") else 0)
					val l = Store.markerStyles(c)
					if (l.none { it.mark == ns.mark && it.colour == ns.colour && it.rgb == ns.rgb }) { l.add(ns); Store.setMarkerStyles(c, l.takeLast(6)); toast("Style saved") }
					fillToolStrip()
				})
			}
			else -> {
				// Pen · Highlighter pen · Shapes · Eraser
				row.addView(stripIcon(R.drawable.ic_pen, tool == Tool.PEN) { setTool(Tool.PEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_hpen, tool == Tool.HPEN) { setTool(Tool.HPEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_shapes, tool == Tool.SHAPE) { setTool(Tool.SHAPE, keep = true) })
				row.addView(stripIcon(R.drawable.ic_eraser, tool == Tool.ERASER) { setTool(Tool.ERASER, keep = true) })
				row.addView(sep())
				if (tool != Tool.ERASER) colourDots(row, if (tool == Tool.HPEN) "hpen" else "pen", true)
				row.addView(sep())
				when (tool) {
					Tool.SHAPE -> {
						val sk = Store.shapeKind(c)
						for ((i, ic) in listOf(R.drawable.ic_rect, R.drawable.ic_oval, R.drawable.ic_line, R.drawable.ic_arrow).withIndex())
							row.addView(stripIcon(ic, sk == i) { Store.setShapeKind(c, i); setTool(Tool.SHAPE, keep = true) })
						row.addView(stripText(if (Store.penWide(c)) "Thick" else "Thin", false) { Store.setPenWide(c, !Store.penWide(c)); setTool(Tool.SHAPE, keep = true) })
					}
					Tool.ERASER -> {
						val part = Store.eraserPartial(c)
						row.addView(stripText("Whole", !part) { Store.setEraserPartial(c, false); setTool(Tool.ERASER, keep = true) })
						row.addView(stripText("Partial", part) { Store.setEraserPartial(c, true); setTool(Tool.ERASER, keep = true) })
					}
					Tool.PEN -> {
						val wide = Store.penWide(c)
						row.addView(stripText("Thin", !wide) { Store.setPenWide(c, false); setTool(Tool.PEN, keep = true) })
						row.addView(stripText("Thick", wide) { Store.setPenWide(c, true); setTool(Tool.PEN, keep = true) })
					}
					else -> { }
				}
				// Saved styles: tap to use, long-press to delete, + to save the current one.
				if (tool == Tool.PEN || tool == Tool.HPEN) {
					row.addView(sep())
					val styles = Store.penStyles(c)
					for (st in styles) row.addView(styleChip(st, styles))
					row.addView(stripText("+", false) {
						val key = if (tool == Tool.HPEN) "hpen" else "pen"
						val ns = Store.PenStyle(if (tool == Tool.HPEN) 1 else 0, Store.toolColour(c, key), Store.penWide(c),
							if (Store.toolUseCustom(c, key)) Store.toolCustomColour(c, key) else 0)
						val l = Store.penStyles(c)
						if (l.none { it.kind == ns.kind && it.colour == ns.colour && it.wide == ns.wide && it.rgb == ns.rgb }) { l.add(ns); Store.setPenStyles(c, l.takeLast(6)); toast("Style saved") }
						fillToolStrip()
					})
				}
				row.addView(sep())
				if ("undo" !in dockIds) row.addView(stripIcon(R.drawable.ic_undo, false) { undo(false) })
				if ("undo" !in dockIds) row.addView(stripIcon(R.drawable.ic_undo, false) { undo(true) }.apply { scaleX = -1f; contentDescription = "Redo" })
			}
		}
		val closeBtn = stripIcon(R.drawable.ic_close, false) { setTool(Tool.NONE) }
		if (side) {
			row.orientation = LinearLayout.VERTICAL
			row.gravity = Gravity.CENTER_HORIZONTAL
			row.setPadding(0, 0, 0, 0)
			for (i in 0 until row.childCount) {
				val v = row.getChildAt(i)
				val lp = v.layoutParams as LinearLayout.LayoutParams
				if (lp.width == 1) { lp.width = Ui.dp(c, 24f); lp.height = 1 } // separators lie flat
				lp.gravity = Gravity.CENTER_HORIZONTAL
				lp.setMargins(0, Ui.dp(c, 4f), 0, Ui.dp(c, 4f))
				v.layoutParams = lp
			}
			toolStrip.addView(closeBtn)
			toolStrip.addView(ScrollView(c).apply { isVerticalScrollBarEnabled = false; isVerticalFadingEdgeEnabled = true; addView(row) }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
			return
		}
		// Compact (phone) strips: prompt moves above the row and the close button is pinned outside the
		// scrollable row, so the colour dots (incl. Custom +) and the ✕ are always visible/reachable.
		if (resources.displayMetrics.widthPixels < Ui.dp(c, 480f)) {
			var prompt: View? = null
			if ((tool == Tool.NOTE || tool == Tool.PLACE || tool == Tool.SELECT) && row.childCount > 0) {
				prompt = row.getChildAt(0); row.removeView(prompt)
			}
			val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
			if (prompt != null) {
				prompt.setPadding(Ui.dp(c, 8f), Ui.dp(c, 2f), Ui.dp(c, 8f), Ui.dp(c, 2f))
				content.addView(prompt, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
			}
			val mid = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			mid.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(row) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
			mid.addView(closeBtn, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { leftMargin = Ui.dp(c, 8f) })
			content.addView(mid, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
			toolStrip.addView(content, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
		} else {
			row.addView(closeBtn)
			toolStrip.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(row) }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
		}
	}

	/** Moves the tool strip between the lower bar and a floating bar on the left edge. */
	private fun placeToolStrip(side: Boolean) {
		val dest: ViewGroup = if (side) root else bottomBar
		if (toolStrip.parent !== dest) {
			(toolStrip.parent as? ViewGroup)?.removeView(toolStrip)
			if (side) root.addView(toolStrip, root.indexOfChild(mainPages) + 1, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.LEFT or Gravity.CENTER_VERTICAL))
			else bottomBar.addView(toolStrip, if (dock.parent === bottomBar) bottomBar.indexOfChild(dock) else bottomBar.childCount, Ui.lp(Ui.MATCH, Ui.WRAP))
			toolStrip.orientation = if (side) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
			toolStrip.background = if (side) Ui.round(Ui.PANEL, Ui.dpf(this, 16f), Ui.dp(this, 1f), Ui.LINE) else null
			toolStrip.elevation = if (side) Ui.dpf(this, 3f) else 0f
			val pad = if (side) Ui.dp(this, 4f) else 0
			toolStrip.setPadding(pad, pad, pad, pad)
		}
		if (side) marginToolStrip()
	}

	/** Keeps the floating bar clear of the header, the lower bar and a left-edge dock. */
	private fun marginToolStrip() {
		if (toolStrip.parent !== root) return
		val lp = toolStrip.layoutParams as FrameLayout.LayoutParams
		lp.leftMargin = Ui.dp(this, 8f) + if (dockOnLeft) Ui.dp(this, dockWidthDp) else 0
		lp.topMargin = (if (barsShown) topWrap.height else 0) + Ui.dp(this, 8f)
		lp.bottomMargin = (if (barsShown) bottomBar.height else 0) + Ui.dp(this, 8f)
		toolStrip.layoutParams = lp
	}

	private fun styleChip(st: Store.PenStyle, all: MutableList<Store.PenStyle>): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
			val col = if (st.rgb != 0) st.rgb else colours[st.colour.coerceIn(0, 3)]
			val h = if (st.kind == 1) Ui.dp(c, 8f) else if (st.wide) Ui.dp(c, 5f) else Ui.dp(c, 2f)
			addView(View(c).apply { background = Ui.round(if (st.kind == 1) (col and 0x00FFFFFF) or 0x66000000 else col, Ui.dpf(c, 2f)) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), h))
			isClickable = true
			setOnClickListener {
				val key = if (st.kind == 1) "hpen" else "pen"
				Store.setToolColour(c, key, st.colour)
				if (st.rgb != 0) { Store.setToolCustomColour(c, key, st.rgb); Store.setToolUseCustom(c, key, true) }
				else Store.setToolUseCustom(c, key, false)
				Store.setPenWide(c, st.wide)
				setTool(if (st.kind == 1) Tool.HPEN else Tool.PEN, keep = true)
			}
			setOnLongClickListener { all.remove(st); Store.setPenStyles(c, all); fillToolStrip(); toast("Style removed"); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) }
		}
	}

	private fun markerStyleChip(st: Store.MarkerStyle, all: MutableList<Store.MarkerStyle>): View {
		val c = this
		val col = if (st.rgb != 0) st.rgb else colours[st.colour.coerceIn(0, 3)]
		val lbl = listOf("H", "U", "S", "~")[st.mark.coerceIn(0, 3)]
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
			addView(Ui.text(c, lbl, 14f, col, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				if (st.mark == 1 || st.mark == 3) paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
				if (st.mark == 2) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
			})
			isClickable = true
			setOnClickListener {
				Store.setToolColour(c, "highlighter", st.colour)
				if (st.rgb != 0) { Store.setToolCustomColour(c, "highlighter", st.rgb); Store.setToolUseCustom(c, "highlighter", true) }
				else Store.setToolUseCustom(c, "highlighter", false)
				Store.setMarkKind(c, st.mark.coerceIn(0, 3))
				setTool(tool, keep = true)
			}
			setOnLongClickListener { all.remove(st); Store.setMarkerStyles(c, all); fillToolStrip(); toast("Style removed"); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) }
		}
	}

	private fun noteStyleChip(st: Store.NoteStyle, all: MutableList<Store.NoteStyle>): View {
		val c = this
		val col = if (st.rgb != 0) st.rgb else colours[st.colour.coerceIn(0, 3)]
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
			addView(View(c).apply { background = Ui.round(col, Ui.dpf(c, 11f), Ui.dp(c, 1f), Ui.LINE) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)))
			isClickable = true
			setOnClickListener {
				Store.setToolColour(c, "note", st.colour)
				if (st.rgb != 0) { Store.setToolCustomColour(c, "note", st.rgb); Store.setToolUseCustom(c, "note", true) }
				else Store.setToolUseCustom(c, "note", false)
				setTool(tool, keep = true)
			}
			setOnLongClickListener { all.remove(st); Store.setNoteStyles(c, all); fillToolStrip(); toast("Style removed"); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) }
		}
	}

	private fun stripText(s: String, on: Boolean, click: () -> Unit): View =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			when (s) {
				"U" -> paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
				"S" -> paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
				"H" -> { setBackgroundColor(0); }
			}
			setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun stripIcon(res: Int, on: Boolean, click: () -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
		scaleType = ImageView.ScaleType.CENTER
		background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click() }
	}

	/* ---------- the selection bar and the note card ---------- */

	private fun hideSelBar() { selScroll.visibility = View.GONE; noteCard.visibility = View.GONE; closeNotePopover() }

	/* ---------- the note popover (sticky notes and text boxes) ---------- */

	private var notePop: NotePopover? = null
	private var notePopKey: String? = null
	private fun closeNotePopover() { notePop?.dismiss(); notePop = null; notePopKey = null }

	private fun popBounds(): android.graphics.Rect {
		val m = Ui.dp(this, 8f)
		val top = (if (barsShown) topWrap.bottom else 0) + m
		val bottom = root.height - (if (barsShown) bottomBar.height else 0) - m
		return android.graphics.Rect(m, top, maxOf(m + 1, root.width - m), maxOf(top + 1, bottom))
	}

	/** One popover in place of the action bar and note card: text, pictures, colours and actions together. */
	private fun showNotePopover(p: Int, an: PdfEngine.Annot, r: RectF) {
		val c = this
		val replies = pages.annotsOf(p).filter { it.replyTo == an.id }
		val key = "${cur?.uri}:$p:${an.id}:${an.text.hashCode()}:${an.pics}:${replies.size}:${an.style?.json() ?: ""}:${an.obj?.style?.json() ?: ""}:${an.files.size}:${an.link?.json() ?: ""}:${colours.contentHashCode()}"
		notePop?.let { if (key == notePopKey) { it.markColour(an.color); it.reanchor(r); return } }
		closeNotePopover()
		val isBox = an.obj?.kind == Obj.TEXTBOX
		val hasMore = an.pics > 0 || an.files.isNotEmpty() || an.link != null
		val body = if (an.text.isBlank() && hasMore) null else Ui.text(c, "", 15f).also {
			if (an.text.isBlank()) { it.text = "Empty note — tap to write"; it.setTextColor(Ui.MUTED) } else styledText(it, an.text, an.obj?.style ?: an.style, Ui.PANEL)
		}
		val extras = ArrayList<View>()
		if (an.files.isNotEmpty() || an.link != null) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for ((k, f) in an.files.withIndex()) row.addView(cardChip(R.drawable.ic_attach, f) { openNoteFile(p, an.id, k) })
			an.link?.let { l -> row.addView(cardChip(R.drawable.ic_link, l.chip(cur?.book?.key)) { openLink(l) }) }
			extras += HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) }
		}
		for (rp in replies) extras += Ui.text(c, "↳ " + rp.contents, 13.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) }
		val pop = NotePopover(root, if (isBox) "Text box" else "Note", body, extras, colours, an.color, an.pics,
			NotePopover.Actions(
				edit = { editSelected() },
				sendNotebook = { sendAnnotToNotebook(p, an) },
				delete = { deleteSelected() },
				close = { pages.clearSelection() },
				colour = { i, col -> if (isBox) Store.setToolColour(c, "note", i); recolour(col) },
				editColour = { i -> editSlotColour(i, true) },
				same = { a, b -> sameColour(a, b) },
				reply = if (an.isNote) ({ replySelected() }) else null,
				more = if (isBox) ({ v: View -> objMore(v) }) else ({ v: View -> annotArrowMore(v) }),
				shareImage = { Images.share(c, it) },
				copyImage = { Images.copy(c, it) },
				saveImage = { savePicture(it) },
				release = { list -> list.forEach { if (!it.isRecycled && it !== pendingImage) it.recycle() } }),
			{ popBounds() })
		notePop = pop; notePopKey = key
		pop.show(r)
		if (an.pics > 0) cur?.engine?.loadPictures(p, an.id) { list -> pop.setImages(list.mapNotNull { Art.decode(it, 2400) }) }
	}

	private fun updateSelBar() {
		if (editor.visibility == View.VISIBLE) { hideSelBar(); return }
		val sel = pages.selection
		val sa = pages.selectedAnnot
		val ep = emptyPress
		if ((sel == null && sa == null && ep == null) || pages.isDraggingSelection) { hideSelBar(); return }
		val r: RectF = if (ep != null) {
			val (x, y) = pages.lastTouch()
			RectF(x - 1f, y - 1f, x + 1f, y + 1f)
		} else pages.selectionRect() ?: run { hideSelBar(); return }
		if (ep == null && sel == null && sa != null && pages !== notePages && (sa.second.isNote || sa.second.obj?.kind == Obj.TEXTBOX)) {
			selScroll.visibility = View.GONE; noteCard.visibility = View.GONE
			showNotePopover(sa.first, sa.second, r); return
		}
		closeNotePopover()
		val kind = when {
			ep != null -> "e"
			sel != null -> "t"
			else -> "a" + sa!!.second.id + ":" + sa.second.color + ":" + sa.second.type + ":" + sa.second.text.hashCode() + ":" + sa.second.pics + ":" + (sa.second.obj?.json() ?: "") + ":" + sa.second.files.size + ":" + (sa.second.link != null)
		}
		if (selBar.tag != kind || selScroll.visibility != View.VISIBLE) {
			selBar.tag = kind
			fillSelBar(sel != null, sa?.second, ep != null)
			selScroll.scrollTo(0, 0)
		}
		selScroll.visibility = View.VISIBLE
		showBars(true)
		selBar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
		val w = minOf(selBar.measuredWidth, maxOf(1, root.width - Ui.dp(this, 16f)))
		if (selScroll.layoutParams.width != w) { selScroll.layoutParams = selScroll.layoutParams.apply { width = w } }
		val h = Ui.dp(this, 46f)
		val m = Ui.dpf(this, 8f)
		val topLimit = (if (barsShown) topWrap.bottom.toFloat() else 0f) + m
		val bottomLimit = root.height - (if (barsShown) bottomBar.height.toFloat() else 0f) - m
		var y = r.top - h - Ui.dpf(this, 14f)
		var below = false
		if (y < topLimit) { y = r.bottom + Ui.dpf(this, 30f); below = true }
		if (y + h > bottomLimit) y = maxOf(topLimit, minOf(r.centerY(), bottomLimit - h))
		val x = (r.centerX() - w / 2f).coerceIn(m, maxOf(m, root.width - w - m))
		selScroll.translationX = x
		selScroll.translationY = y
		// The note card: a note's text, its pictures and replies, under the bar.
		val an = sa?.second
		val p = sa?.first ?: -1
		val replies = if (an != null) pages.annotsOf(p).filter { it.replyTo == an.id } else emptyList()
		val extra = an != null && (an.pics > 0 || an.files.isNotEmpty() || an.link != null)
		val showCard = an != null && pages !== notePages && !((an.isNote || an.obj?.kind == Obj.TEXTBOX) && (an.pics > 0 || an.link != null)) && (an.isNote || an.isAttachment || (an.isMarkup && (an.contents.isNotBlank() || extra)) || replies.isNotEmpty() || (an.obj?.isText == true && an.files.isNotEmpty()))
		if (showCard && an != null) {
			val key = p.toString() + ":" + an.id + ":" + an.text.hashCode() + ":" + an.pics + ":" + replies.size + ":" + (an.style?.json() ?: "") + ":" + an.files.size + ":" + (an.link?.json() ?: "")
			if (key != cardKey || noteCard.visibility != View.VISIBLE) { cardKey = key; fillNoteCard(p, an, replies) }
			noteCard.visibility = View.VISIBLE
			noteCard.measure(View.MeasureSpec.makeMeasureSpec(noteCard.layoutParams.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
			val cw = noteCard.measuredWidth
			val ch = noteCard.measuredHeight
			val cx = (r.centerX() - cw / 2f).coerceIn(m, maxOf(m, root.width - cw - m))
			var cy = if (below) y + h + Ui.dpf(this, 8f) else r.bottom + Ui.dpf(this, 12f)
			if (cy + ch > bottomLimit) cy = maxOf(topLimit, y - ch - Ui.dpf(this, 8f))
			noteCard.translationX = cx
			noteCard.translationY = cy
		} else noteCard.visibility = View.GONE
	}

	/**
	 * A note's text with its style (sizes in points shown at [panelK]), on the
	 * chrome surface [bg] (note card / popover). A saved colour that would
	 * vanish there (default ink in Dark mode) is shown readable; the saved
	 * style itself is not touched — this is display on a panel, not the page.
	 */
	private fun styledText(tv: TextView, text: String, st: TextStyle?, bg: Int = Ui.CARD) {
		val s = st ?: TextStyle()
		tv.setTextColor(Ui.readableOn(s.color, bg))
		tv.setTypeface(Typeface.SANS_SERIF, when { s.bold && s.italic -> Typeface.BOLD_ITALIC; s.bold -> Typeface.BOLD; s.italic -> Typeface.ITALIC; else -> Typeface.NORMAL })
		tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, s.pt * panelK)
		tv.text = s.spanned(text, panelK, bg)
	}

	private fun cardChip(icon: Int, label: String, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.ACCENT).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 220f) })
			isClickable = true
			setOnClickListener { click() }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f); topMargin = Ui.dp(c, 8f) }
		}
	}

	private fun fillNoteCard(p: Int, an: PdfEngine.Annot, replies: List<PdfEngine.Annot>) {
		val c = this
		noteCard.removeAllViews()
		val tv = Ui.text(c, "", 15f).apply { maxLines = 8; ellipsize = TextUtils.TruncateAt.END }
		if (an.isAttachment) {
			tv.text = "📎 " + an.fileName.ifEmpty { an.contents.ifEmpty { "Attached file" } }
		} else {
			val t = an.text.ifBlank { if (an.pics > 0 || an.files.isNotEmpty() || an.link != null) "" else "Empty note — tap to write" }
			styledText(tv, t, an.obj?.style ?: an.style)
		}
		if (tv.text.isNotEmpty()) noteCard.addView(tv)
		if (an.pics > 0 && !an.isPicture) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 8f), 0, 0) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
			val e = cur?.engine
			e?.loadPictures(p, an.id) { list ->
				for ((k, bytes) in list.withIndex()) {
					val bm = Art.decode(bytes, 240) ?: continue
					row.addView(ImageView(c).apply {
						setImageBitmap(bm)
						scaleType = ImageView.ScaleType.CENTER_CROP
						background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f))
						clipToOutline = true
						setOnClickListener { openPictures(p, an.id, k) }
					}, LinearLayout.LayoutParams(Ui.dp(c, 64f), Ui.dp(c, 64f)).apply { rightMargin = Ui.dp(c, 6f) })
				}
				updateSelBar()
			}
		}
		// Files kept in the note, and where it links to.
		if (an.files.isNotEmpty() || an.link != null) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for ((k, f) in an.files.withIndex()) row.addView(cardChip(R.drawable.ic_attach, f) { openNoteFile(p, an.id, k) })
			an.link?.let { l -> row.addView(cardChip(R.drawable.ic_link, l.chip(cur?.book?.key)) { openLink(l) }) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
		}
		for (r in replies) noteCard.addView(Ui.text(c, "↳ " + r.contents, 13.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0); maxLines = 4 })
	}

	/** The long-press menu on an empty place: Note · Text box · … (arranged in Settings). */
	private fun emptyAction(id: String, v: View?) {
		val ep = emptyPress ?: return
		val (p, x, y) = ep
		fun go(f: () -> Unit) { emptyPress = null; hideSelBar(); f() }
		when (id) {
			"note" -> go { openEditor(EditTarget.NewNote(p, x - 10f, y - 10f, colourFor("note")), "") }
			"textbox" -> go { newObj(p, Obj.TEXTBOX, RectF(x, y, x + 120f, y + 20f), Float.NaN, Float.NaN) }
			"typewriter" -> go { newObj(p, Obj.TYPEWRITER, RectF(x, y - 8f, x + 120f, y + 8f), Float.NaN, Float.NaN) }
			"picture" -> pictureSource(v ?: selBar) { bm -> go { addPictureAt(p, x, y, bm) } }
			"file" -> go { pendingAttach = Triple(p, x, y); pickAttachment() }
			"stamp" -> stampMenu(v ?: selBar, p, x, y)
			"copylink" -> go { copyLink(p, y) }
			"capture" -> go { val (sx, sy) = pages.lastTouch(); capture(RectF(sx - Ui.dp(this, 90f), sy - Ui.dp(this, 60f), sx + Ui.dp(this, 90f), sy + Ui.dp(this, 60f))) }
		}
	}

	/** The menu on selected text: colours, then the items arranged in Settings, then ⋯ with the rest. */
	private fun textAction(id: String, v: View?) {
		val c = this
		when (id) {
			"underline" -> markup(PDFAnnotation.TYPE_UNDERLINE, Store.toolColour(c, "highlighter"))
			"strike" -> markup(PDFAnnotation.TYPE_STRIKE_OUT, Store.toolColour(c, "highlighter"))
			"squiggly" -> markup(PDFAnnotation.TYPE_SQUIGGLY, Store.toolColour(c, "highlighter"))
			"arrowbox" -> {
				val sel = pages.selection ?: return
				val quads = pages.selectionQuads()
				if (quads.isEmpty()) return
				val t = quadLeftCenter(quads)
				val slot = nextArrowSlot(sel.page, 150f, 56f, quadUnion(quads))
				pages.clearSelection()
				val o = Obj(Obj.TEXTBOX, slot, color = colourFor("note"), style = Store.lastStyle(c, "textbox") ?: TextStyle(), solid = Store.lastSolid(c, "textbox"))
				setObjArrow(o, t[0], t[1], true)
				openEditor(EditTarget.NewObj(sel.page, o), "")
			}
			"arrownote" -> {
				val sel = pages.selection ?: return
				val quads = pages.selectionQuads()
				if (quads.isEmpty()) return
				val t = quadLeftCenter(quads)
				val slot = nextArrowSlot(sel.page, 44f, 44f, quadUnion(quads))
				pages.clearSelection()
				val host = RectF(slot.left, slot.top, slot.left + 40f, slot.top + 40f)
				openEditor(EditTarget.NewNote(sel.page, slot.left, slot.top, colourFor("note"), arrowForRect(host, t[0], t[1], true)), "")
			}
			"note" -> {
				val sel = pages.selection ?: return
				val quads = pages.selectionQuads()
				if (quads.isEmpty()) return
				pages.clearSelection()
				openEditor(EditTarget.HighlightNote(sel.page, quads, colourFor("highlighter"), PDFAnnotation.TYPE_HIGHLIGHT), "")
			}
			"copy" -> { copy(pages.selectionText()); pages.clearSelection() }
			"tonote" -> selectionToNotebook(null)
			"copylink" -> {
				val sel = pages.selection ?: return
				val q = pages.selectionQuads().firstOrNull()
				pages.clearSelection()
				copyLink(sel.page, q?.get(1) ?: 0f)
			}
			"search" -> { val t = pages.selectionText(); cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
		}
	}

	private fun fillSelBar(text: Boolean, an: PdfEngine.Annot?, empty: Boolean) {
		val c = this
		selBar.removeAllViews()
		val isPdf = cur?.engine?.isPdf == true
		fun more(items: List<String>, run: (String, View) -> Unit) {
			if (items.isEmpty()) return
			selBar.addView(barIcon(R.drawable.ic_more_w) { v ->
				val m = PopupMenu(Ui.popupContext(c), v)
				for ((k, id) in items.withIndex()) m.menu.add(0, k, k, Store.itemLabel(id))
				m.setOnMenuItemClickListener { item -> run(items[item.itemId], v); true }
				m.show()
			})
		}
		if (empty) {
			val shown = Store.emptyMenu(c)
			for (id in shown) selBar.addView(barTextButton(Store.itemLabel(id), 0) { v -> emptyAction(id, v) })
			more(Store.EMPTY_ITEMS.filter { it !in shown }) { id, v -> emptyAction(id, v) }
			return
		}
		fun dots(onPick: (Int, Int) -> Unit) {
			for ((i, col) in colours.withIndex()) {
				val on = an != null && sameColour(an.color, col)
				selBar.addView(View(c).apply {
					background = Ui.ripple(Ui.round(col, Ui.dpf(c, 11f), Ui.dp(c, if (on) 3f else 0f), Color.WHITE), Ui.dpf(c, 11f))
					isClickable = true
					// Tap again on the ringed dot (or hold any dot) edits that slot colour instead of picking it;
					// finishing that edit applies the new colour to the selection/object right away.
					setOnClickListener { if (on) editSlotColour(i, true) else onPick(i, col) }
					setOnLongClickListener { editSlotColour(i, true); true }
				}, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
			}
		}
		fun divider() = selBar.addView(View(c).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(1, Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		if (text) {
			val pdfOnly = setOf("underline", "strike", "squiggly", "note", "arrownote", "arrowbox")
			val all = Store.TEXT_ITEMS.filter { (isPdf || it !in pdfOnly) && (pages === mainPages || it != "tonote") }
			val shown = Store.textMenu(c).filter { it in all }
			if (isPdf) dots { i, _ -> markup(PDFAnnotation.TYPE_HIGHLIGHT, i) }
			var divided = !isPdf
			for (id in shown) {
				val isMark = id == "underline" || id == "strike" || id == "squiggly"
				if (!isMark && !divided) { divider(); divided = true }
				selBar.addView(when (id) {
					"underline" -> barText("U", 1) { textAction(id, null) }
					"strike" -> barText("S", 2) { textAction(id, null) }
					"squiggly" -> barText("~", 0) { textAction(id, null) }
					"note" -> barIcon(R.drawable.ic_note_w) { v -> textAction(id, v) }
					"arrownote" -> barTextButton("Note↗", 0) { v -> textAction(id, v) }
					"arrowbox" -> barTextButton("Box↗", 0) { v -> textAction(id, v) }
					"tonote" -> if (pages === notePages) View(c) else dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.selectionText(), null) }) { at -> selectionToNotebook(at) }
					"copy" -> barIcon(R.drawable.ic_copy) { v -> textAction(id, v) }
					"copylink" -> barIcon(R.drawable.ic_link_w) { v -> textAction(id, v) }
					else -> barTextButton("Find", 0) { v -> textAction(id, v) }
				})
			}
			more(all.filter { it !in shown }) { id, v -> textAction(id, v) }
			return
		}
		if (an == null) return
		val o = an.obj
		when {
			an.isAttachment -> {
				selBar.addView(barTextButton("Open", R.drawable.ic_open_w) { openAttachment(false) })
				selBar.addView(barTextButton("Share", R.drawable.ic_share_w) { openAttachment(true) })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isPicture -> {
				selBar.addView(barTextButton("View", R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barTextButton; openPictures(p, a.id, 0) })
				selBar.addView(barTextButton("Text box", R.drawable.ic_text_w) {
					val (p, a) = pages.selectedAnnot ?: return@barTextButton
					val b = a.obj?.box ?: return@barTextButton
					pages.clearSelection()
					val ob = Obj(Obj.TEXTBOX, RectF(b.left, b.top - 26f, b.left + maxOf(130f, b.width()), b.top - 6f), color = colourFor("note"), group = a.id)
					ob.style = Store.lastStyle(c, "textbox") ?: TextStyle()
					openEditor(EditTarget.NewObj(p, ob), "")
				})
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null && o.kind == Obj.STAMP -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null -> {
				dots { i, col -> Store.setToolColour(c, "note", i); recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				if (an.pics > 0) selBar.addView(barIcon(R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barIcon; openPictures(p, a.id, 0) })
				an.link?.let { l -> selBar.addView(barIcon(R.drawable.ic_link_w) { openLink(l) }) }
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> objMore(v) })
			}
			an.isNote -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_reply_w) { replySelected() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isMarkup -> {
				dots { _, col -> recolour(col) }
				if (an.type == PDFAnnotation.TYPE_HIGHLIGHT || an.type == PDFAnnotation.TYPE_UNDERLINE)
					selBar.addView(barText(if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) "U" else "H", if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) 1 else 0) { switchType() })
				divider()
				if (pages === mainPages) selBar.addView(dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.annotText(), null) }) { at -> highlightToNotebook(at) })
				selBar.addView(barIcon(R.drawable.ic_note_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_copy) { copy(pages.annotText()); pages.clearSelection() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> selMore(v, false) })
			}
			else -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
		}
	}

	/* ---------- links ---------- */

	/** "4.2 Photosynthesis · p.12": the chapter (from the contents) and the page. */
	private fun placeLabel(d: Doc, page: Int): String {
		val items = d.outline
		if (items == null) d.engine?.outline { list -> d.outline = list }
		val ch = items?.lastOrNull { it.page in 0..page }?.title?.trim()
		return if (ch.isNullOrEmpty()) "p." + (page + 1) else (if (ch.length > 22) ch.take(21) + "…" else ch) + " · p." + (page + 1)
	}

	/** Copies a link to this place (PDF, page, height on the page); paste it in a note's Link. */
	private fun copyLink(page: Int, y: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		// The label names the chapter, so wait for the contents list the first time.
		if (d.outline == null) { e.outline { list -> d.outline = list; if (cur === d) copyLink(page, y) }; return }
		val b = d.book ?: return
		val l = NoteLink('p', key = b.key, name = b.name, page = page, y = y, label = placeLabel(d, page), uri = b.uri)
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Indexium link", l.clip()))
		toast("Link copied — paste it into a note with Link")
	}

	/** Follows a note's link: a website, a place in this PDF, or another PDF (opened in a tab). */
	private fun openLink(l: NoteLink) {
		if (l.isWeb) {
			confirmOpenUrl(l.url)
			return
		}
		// A link in the notebook opens its place in the book beside it.
		focusPane(false)
		val d = cur
		fun go(e: PdfEngine) {
			val p = l.page.coerceIn(0, e.pageCount - 1)
			val h = e.heights[p]
			pages.goToPage(p, if (h > 0f) ((l.y - e.originY[p]) / h - 0.1f).coerceIn(0f, 0.95f) else 0f)
		}
		fun same(x: Book?) = x != null && (x.key == l.key || (l.uri.isNotEmpty() && x.uri == l.uri) || x.name == l.name)
		if (d != null && same(d.book) && d.opened) { hideSelBar(); pages.clearSelection(); d.engine?.let { go(it) }; return }
		val open = docs.firstOrNull { same(it.book) }
		if (open != null) {
			open.book?.page = l.page
			activate(open)
			if (open.opened) open.engine?.let { go(it) }
			return
		}
		// A closed PDF: by its key, its address, or its name (the key changes when notes are saved into it).
		val all = Store.books(this)
		val b = all.firstOrNull { it.key == l.key }
			?: (if (l.uri.isNotEmpty()) all.firstOrNull { it.uri == l.uri } else null)
			?: all.filter { it.name == l.name }.let { if (it.size == 1) it[0] else it.maxByOrNull { x -> x.opened } }
		if (b != null && canOpen(Uri.parse(b.uri))) {
			b.page = l.page
			Store.put(this, b)
			openTab(Uri.parse(b.uri))
			return
		}
		// Not found (moved or never opened here): let the person find the file once.
		pendingLink = l
		AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Find “" + Files.prettyName(l.name) + "”")
			.setMessage("Indexium can't find this PDF (it may have been moved). Choose the file once; the link will work from then on.")
			.setPositiveButton("Find this PDF") { _, _ ->
				val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
					.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
				try { startActivityForResult(i, REQ_FIND_LINK) } catch (_: Throwable) { toast("No file picker on this device") }
			}
			.setNegativeButton("Cancel", null).show()
	}

	private var pendingLink: NoteLink? = null

	/** Can this address still be opened (file there, permission kept)? */
	private fun canOpen(u: Uri): Boolean = try {
		if (u.scheme == "file") java.io.File(u.path ?: "").exists()
		else contentResolver.openFileDescriptor(u, "r")?.use { true } ?: false
	} catch (_: Throwable) { false }

	private fun openNoteFile(page: Int, id: Int, index: Int) {
		val e = cur?.engine ?: return
		e.openNoteFile(page, id, index) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openNoteFile }
			val u = ShareProvider.uriFor(this, f)
			val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			confirmOpenEmbedded(f) { try { startActivity(i) } catch (_: Throwable) { toast("No app can open " + f.name) } }
		}
	}



	private fun sameColour(a: Int, b: Int) =
		Math.abs(Color.red(a) - Color.red(b)) < 12 && Math.abs(Color.green(a) - Color.green(b)) < 12 && Math.abs(Color.blue(a) - Color.blue(b)) < 12

	private fun barIcon(res: Int, click: (View) -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		scaleType = ImageView.ScaleType.CENTER
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	/** A text button in the dark bar; deco 1 underlines, 2 strikes through the letter. */
	private fun barText(s: String, deco: Int, click: () -> Unit): View =
		Ui.text(this, s, 16f, Color.WHITE, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			if (deco == 1) paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
			if (deco == 2) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 38f), Ui.dp(context, 42f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun barTextButton(s: String, icon: Int, click: (View) -> Unit): View = LinearLayout(this).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
		setPadding(Ui.dp(context, 10f), 0, Ui.dp(context, 10f), 0)
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		if (icon != 0) addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(Ui.dp(context, 22f), Ui.dp(context, 22f)).apply { rightMargin = Ui.dp(context, 6f) })
		addView(Ui.text(context, s, 14.5f, Color.WHITE, Ui.SANS_MEDIUM))
		layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	/* ---------- arrows on notes and text boxes ---------- */

	/** Sends a note or text box to the notebook (the popover's notebook icon); the original stays. */
	private fun sendAnnotToNotebook(p: Int, an: PdfEngine.Annot) {
		if (an.text.isBlank()) { toast("Nothing to send"); return }
		sendToNotebook(an.text, null, p, an.obj?.box ?: an.rect, null)
	}

	private fun hostRectOf(an: PdfEngine.Annot): RectF {
		an.obj?.let { return RectF(it.box) }
		if (an.quads.isNotEmpty()) {
			val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
			for (q in an.quads) for (k in 0 until 4) r.union(q[k * 2], q[k * 2 + 1])
			if (r.left <= r.right) return r
		}
		return RectF(an.rect)
	}

	/** A new elbow-first arrow from [host] to (tx, ty): bend near the box, head at the target. */
	private fun arrowForRect(host: RectF, tx: Float, ty: Float, anchored: Boolean): PdfEngine.ArrowVal {
		val t = Art.pushOutside(host, tx, ty, 10f)
		val s = Art.edgePoint(host, t[0], t[1])
		val dx = t[0] - s[0]; val dy = t[1] - s[1]
		val len = maxOf(1f, Math.hypot(dx.toDouble(), dy.toDouble()).toFloat())
		val off = minOf(36f, len * 0.16f)
		val e = Art.pushOutside(host, s[0] + dx * 0.35f - dy / len * off, s[1] + dy * 0.35f + dx / len * off, 22f)
		return PdfEngine.ArrowVal(1, t[0], t[1], e[0], e[1], anchored)
	}

	private fun setObjArrow(o: Obj, tx: Float, ty: Float, anchored: Boolean) {
		val ar = arrowForRect(o.box, tx, ty, anchored)
		o.arrowOn = true; o.arrowMode = ar.mode
		o.tipX = ar.tx; o.tipY = ar.ty; o.elbowX = ar.ex; o.elbowY = ar.ey
		o.arrowAnchored = anchored
	}

	private fun quadLeftCenter(quads: List<FloatArray>): FloatArray {
		val q = quads.first()
		return floatArrayOf((q[0] + q[4]) / 2f - 4f, (q[1] + q[5]) / 2f)
	}

	/** Union rect of the selection's quads, in page points. */
	private fun quadUnion(quads: List<FloatArray>): RectF {
		var l = Float.POSITIVE_INFINITY; var t = Float.POSITIVE_INFINITY
		var r = Float.NEGATIVE_INFINITY; var b = Float.NEGATIVE_INFINITY
		for (q in quads) for (i in 0..7 step 2) {
			l = minOf(l, q[i]); r = maxOf(r, q[i]); t = minOf(t, q[i + 1]); b = maxOf(b, q[i + 1])
		}
		return RectF(l, t, r, b)
	}

	/** Slot for a note/text box created (with arrow) from selected text: the first
	 * free spot on screen beside the selection — right, below, left, then the
	 * visible right edge — falling back to the page-margin slot. A box wider
	 * than the viewport shrinks to fit it (floor 96 pt; a 44 pt note never grows). */
	private fun nextArrowSlot(page: Int, w: Float, h: Float, sel: RectF): RectF {
		val area = pages.pageArea(page) ?: RectF(0f, 0f, 612f, 792f)
		val vis = pages.visiblePageRect(page) ?: area
		val taken = pages.annotsOf(page).map { it.obj?.box ?: it.rect }
		fun free(r: RectF) = taken.none { o -> r.left < o.right && r.right > o.left && r.top < o.bottom && r.bottom > o.top }
		fun inVis(r: RectF) = r.left >= vis.left && r.top >= vis.top && r.right <= vis.right && r.bottom <= vis.bottom && free(r)
		val ew = minOf(w, maxOf(96f, vis.right - vis.left))
		val cy = sel.centerY()
		// Only while the selection itself is in view; otherwise the margin slot below is today's behaviour.
		if (sel.centerX() in vis.left..vis.right && cy in vis.top..vis.bottom) {
			val besideY = (cy - h / 2f).coerceIn(vis.top, maxOf(vis.top, vis.bottom - h))
			val beside = RectF(sel.right + 10f, besideY, sel.right + 10f + ew, besideY + h)
			if (inVis(beside)) return beside
			val belowX = sel.left.coerceIn(vis.left, maxOf(vis.left, vis.right - ew))
			val below = RectF(belowX, sel.bottom + 10f, belowX + ew, sel.bottom + 10f + h)
			if (inVis(below)) return below
			val left = RectF(sel.left - ew - 10f, besideY, sel.left - 10f, besideY + h)
			if (inVis(left)) return left
			val visRightX = vis.right - ew - 12f
			val topLim = vis.top + 6f; val botLim = vis.bottom - h - 6f
			val y0 = besideY.coerceIn(topLim, maxOf(topLim, botLim))
			var cand = RectF(visRightX, y0, visRightX + ew, y0 + h)
			if (inVis(cand)) return cand
			var y = y0 + h + 8f
			while (y <= botLim) { cand = RectF(visRightX, y, visRightX + ew, y + h); if (inVis(cand)) return cand; y += h + 8f }
			y = y0 - h - 8f
			while (y >= topLim) { cand = RectF(visRightX, y, visRightX + ew, y + h); if (inVis(cand)) return cand; y -= h + 8f }
		}
		return nextMarginSlot(page, w, h, cy)
	}

	/** The next free slot down the right margin beside [besideY], clear of the page's other objects. */
	private fun nextMarginSlot(page: Int, w: Float, h: Float, besideY: Float): RectF {
		val area = pages.pageArea(page) ?: RectF(0f, 0f, 612f, 792f)
		val x = (area.right - w - 12f).coerceAtLeast(area.left + 6f)
		val taken = pages.annotsOf(page).map { it.obj?.box ?: it.rect }
		fun free(y: Float): Boolean {
			val t = y + h
			return taken.none { o -> x < o.right && x + w > o.left && y < o.bottom && t > o.top }
		}
		val topLim = area.top + 6f; val botLim = area.bottom - h - 6f
		val y0 = (besideY - h / 2).coerceIn(topLim, maxOf(topLim, botLim))
		if (free(y0)) return RectF(x, y0, x + w, y0 + h)
		var y = y0 + h + 8f
		while (y <= botLim) { if (free(y)) return RectF(x, y, x + w, y + h); y += h + 8f }
		y = y0 - h - 8f
		while (y >= topLim) { if (free(y)) return RectF(x, y, x + w, y + h); y -= h + 8f }
		return RectF(x, y0, x + w, y0 + h)
	}

	/** "Add arrow" (10) and Straight/Elbow/Curved (11–13) for notes and highlights. */
	private fun applyArrowItem(itemId: Int): Boolean {
		val (p, an) = pages.selectedAnnot ?: return false
		if (an.obj != null) return false
		val d = cur ?: return false
		val host = hostRectOf(an)
		val nar = when (itemId) {
			10 -> {
				val area = pages.pageArea(p)
				var tx = host.centerX() + 64f; var ty = host.centerY() + 48f
				if (area != null) { tx = tx.coerceIn(area.left + 8f, area.right - 8f); ty = ty.coerceIn(area.top + 8f, area.bottom - 8f) }
				arrowForRect(host, tx, ty, false)
			}
			11, 12, 13 -> {
				val base = an.arrow ?: return false
				val c = base.copy(); c.mode = itemId - 11
				if (c.mode > 0 && c.ex.isNaN()) { val f = arrowForRect(host, c.tx, c.ty, c.anchored); c.ex = f.ex; c.ey = f.ey }
				c
			}
			14 -> null
			else -> return false
		}
		d.engine?.setArrow(p, an.id, nar) { list, _ -> edited(d, p, list, when (itemId) { 10 -> "Arrow added"; 14 -> "Arrow deleted"; else -> "Changed" }) }
		return true
	}

	/** The ⋯ arrow menu of a sticky note or highlight: "Add arrow", or the three shapes. */
	private fun annotArrowMore(anchor: View) {
		val (_, an) = pages.selectedAnnot ?: return
		val m = PopupMenu(Ui.popupContext(this), anchor)
		val ar = an.arrow
		if (ar == null) m.menu.add(0, 10, 0, "Add arrow")
		else {
			m.menu.add(0, 11, 0, (if (ar.mode == 0) "✓ " else "") + "Straight")
			m.menu.add(0, 12, 1, (if (ar.mode == 1) "✓ " else "") + "Elbow")
			m.menu.add(0, 13, 2, (if (ar.mode == 2) "✓ " else "") + "Curved")
			m.menu.add(0, 14, 3, "Delete arrow")
		}
		m.setOnMenuItemClickListener { item -> applyArrowItem(item.itemId) }
		m.show()
	}

	private fun selMore(anchor: View, text: Boolean) {
		val t = if (text) pages.selectionText() else pages.annotText()
		val sa = pages.selectedAnnot
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Share text")
		m.menu.add(0, 2, 1, "Search in this PDF")
		if (!text) m.menu.add(0, 3, 2, "Reply")
		if (!text && sa != null) m.menu.add(0, 4, 3, "Copy link to here")
		if (!text && sa?.second?.obj == null && sa != null) {
			val ar = sa.second.arrow
			if (ar == null) m.menu.add(0, 10, 4, "Add arrow")
			else {
				m.menu.add(0, 11, 4, (if (ar.mode == 0) "✓ " else "") + "Arrow: Straight")
				m.menu.add(0, 12, 5, (if (ar.mode == 1) "✓ " else "") + "Arrow: Elbow")
				m.menu.add(0, 13, 6, (if (ar.mode == 2) "✓ " else "") + "Arrow: Curved")
				m.menu.add(0, 14, 7, "Delete arrow")
			}
		}
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> Images.shareText(this, t, cur?.title ?: "")
				2 -> { cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
				3 -> replySelected()
				4 -> { val (p, an) = pages.selectedAnnot ?: return@setOnMenuItemClickListener true; pages.clearSelection(); copyLink(p, an.rect.top) }
				10, 11, 12, 13, 14 -> applyArrowItem(item.itemId)
			}
			true
		}
		m.show()
	}

	private fun objMore(anchor: View) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		val o0 = an.obj ?: return
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, if (o0.solid) "See-through background" else "Solid background")
		m.menu.add(0, 3, 4, "Add a picture")
		m.menu.add(0, 6, 5, "Copy link to here")
		if (o0.kind == Obj.TEXTBOX && !o0.hasArrow) m.menu.add(0, 10, 6, "Add arrow")
		else if (o0.kind == Obj.TEXTBOX) {
			m.menu.add(0, 11, 6, (if (o0.arrowMode == 0) "✓ " else "") + "Arrow: Straight")
			m.menu.add(0, 12, 7, (if (o0.arrowMode == 1) "✓ " else "") + "Arrow: Elbow")
			m.menu.add(0, 13, 8, (if (o0.arrowMode == 2) "✓ " else "") + "Arrow: Curved")
			m.menu.add(0, 14, 9, "Delete arrow")
		}
		m.setOnMenuItemClickListener { item ->
			val o = o0.copy()
			when (item.itemId) {
				1 -> { o.solid = !o.solid; Store.setLastSolid(this, "textbox", o.solid) }
				6 -> { pages.clearSelection(); copyLink(p, o.box.top); return@setOnMenuItemClickListener true }
				3 -> { pictureSource(anchor) { bm -> d.engine?.addPictures(p, an.id, listOf(Art.jpeg(bm))) { list, _ -> edited(d, p, list, "Picture added") } }; return@setOnMenuItemClickListener true }
				10 -> {
					val area = pages.pageArea(p)
					var tx = o.box.centerX() + 64f; var ty = o.box.centerY() + 48f
					if (area != null) { tx = tx.coerceIn(area.left + 8f, area.right - 8f); ty = ty.coerceIn(area.top + 8f, area.bottom - 8f) }
					setObjArrow(o, tx, ty, false)
				}
				14 -> { o.arrowOn = false }
				11, 12, 13 -> {
					o.arrowMode = item.itemId - 11
					if (o.arrowMode > 0 && o.elbowX.isNaN()) {
						val f = arrowForRect(o.box, o.tipX, o.tipY, o.arrowAnchored); o.elbowX = f.ex; o.elbowY = f.ey
					}
				}
			}
			d.engine?.updateObj(p, an.id, o) { list, nid -> edited(d, p, list, null, { n -> if (n != 0) pages.selectAnnotById(p, n) }, nid) }
			true
		}
		m.show()
	}

	private fun copy(t: String) {
		if (t.isEmpty()) { toast("No text here"); return }
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Indexium", t))
		toast("Copied")
	}

	private fun markup(type: Int, colourIndex: Int) {
		val d = cur ?: return
		val e = d.engine ?: return
		val sel = pages.selection ?: return
		val quads = pages.selectionQuads()
		if (quads.isEmpty()) return
		Store.setToolColour(this, "highlighter", colourIndex)
		pages.clearSelection()
		e.addMarkup(sel.page, type, quads, colours[colourIndex], null, null, emptyList()) { list, _ -> edited(d, sel.page, list, markLabel(type)) }
	}

	private fun recolour(col: Int) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		d.engine?.recolor(p, an.id, col) { list, nid -> edited(d, p, list, null, { n -> if (n != 0 && n != an.id) pages.selectAnnotById(p, n) }, nid) }
	}

	private fun switchType() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.switchType(p, an.id) { list, _ -> edited(d, p, list, "Changed") }
	}

	private fun deleteSelected() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.deleteAnnots(p, listOf(an.id)) { list, _ -> edited(d, p, list, "Deleted") }
	}

	private fun replySelected() {
		val (p, an) = pages.selectedAnnot ?: return
		openEditor(EditTarget.Reply(p, an.id), "")
	}

	/* ---------- new objects ---------- */

	private fun newObj(page: Int, kind: Int, box: RectF, tipX: Float, tipY: Float) {
		val key = if (kind == Obj.TYPEWRITER) "typewriter" else "textbox"
		val o = Obj(kind, box, tipX, tipY, if (kind == Obj.TYPEWRITER) Art.INK else colourFor("note"), Store.lastStyle(this, key) ?: TextStyle(),
			Store.lastSolid(this, key), 0)
		openEditor(EditTarget.NewObj(page, o), "")
	}

	/** Stamps: the five built in, then your own (long-press to delete), then "+ New stamp". */
	private fun stampMenu(anchor: View, page: Int, x: Float, y: Float) {
		val c = this
		emptyPress = null
		hideSelBar()
		val all = ArrayList<Store.Stamp>()
		for ((l, col) in STAMPS) all.add(Store.Stamp(l, col, 0))
		val mine = Store.stamps(c)
		all.addAll(mine)
		var dlg: Dialog? = null
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var row: LinearLayout? = null
		fun place(s: Store.Stamp) {
			dlg?.dismiss()
			val d = cur ?: return
			val h = Store.stampH(c)
			val o = Obj(Obj.STAMP, RectF(x, y, x + h * 2.5f, y + h), color = s.colour, design = s.design, label = s.label)
			d.engine?.addObj(page, o, emptyList()) { list, id -> edited(d, page, list, "Stamp added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
		}
		val tiles = all.size + 1
		for (k in 0 until tiles) {
			if (k % 3 == 0) { row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(row) }
			val cell: View = if (k < all.size) {
				val s = all[k]
				ImageView(c).apply {
					setImageBitmap(stampPicture(s))
					scaleType = ImageView.ScaleType.CENTER_INSIDE
					setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f))
					background = Ui.ripple(Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
					setOnClickListener { place(s) }
					if (k >= STAMPS.size) setOnLongClickListener {
						AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Delete this stamp?")
							.setMessage("Stamps already on pages stay.")
							.setPositiveButton("Delete") { _, _ -> Store.setStamps(c, Store.stamps(c).filter { it.label != s.label || it.colour != s.colour || it.design != s.design }); dlg?.dismiss(); stampMenu(anchor, page, x, y) }
							.setNegativeButton("Cancel", null).show()
						true
					}
				}
			} else Ui.text(c, "+ New stamp", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT), Ui.dpf(c, 10f))
				setOnClickListener { dlg?.dismiss(); newStamp { s -> place(s) } }
			}
			row!!.addView(cell, LinearLayout.LayoutParams(0, Ui.dp(c, 56f), 1f).apply { setMargins(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f)) })
		}
		val left = (3 - tiles % 3) % 3
		for (k in 0 until left) row?.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
		if (mine.isNotEmpty()) box.addView(Ui.text(c, "Long-press one of your stamps to delete it. Select a stamp on the page and drag its corner to make it bigger or smaller.", 12f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 8f), 0, 0) })
		dlg = Sheets.bottom(this, "Stamps", ScrollView(c).apply { addView(box) })
	}

	private fun stampPicture(s: Store.Stamp): Bitmap {
		val o = Obj(Obj.STAMP, RectF(0f, 0f, 60f, 24f), color = s.colour, design = s.design, label = s.label)
		Art.fit(o)
		return Art.render(o, null, 240f).first
	}

	private val STAMP_SYMBOLS = arrayOf("", "✓", "★", "!", "?", "✗", "♥", "⚑", "☐", "➜", "☺")

	/** "+ New stamp": text, an optional symbol, colour and design, with a preview. */
	private fun newStamp(done: (Store.Stamp) -> Unit) {
		val c = this
		var symbol = ""
		var colour = 0xFFD7263D.toInt()
		var design = 0
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val preview = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE; background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)); setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f)) }
		val text = Ui.styleEditText(EditText(c)).apply { hint = "Text, e.g. EXAM (can be empty with a symbol)"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
		val syms = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		val shapes = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		fun label() = (if (symbol.isEmpty()) "" else symbol + (if (text.text.isBlank()) "" else " ")) + text.text.toString().trim()
		fun build() {
			val l = label()
			preview.setImageBitmap(if (l.isEmpty()) null else stampPicture(Store.Stamp(l, colour, design)))
			syms.removeAllViews()
			for (s in STAMP_SYMBOLS) syms.addView(toolText(if (s.isEmpty()) "None" else s, symbol == s) { symbol = s; build() }.apply { setTextColor(if (symbol == s) Ui.ACCENT else colour) })
			cols.removeAllViews()
			val list = colours.toMutableList(); for (x in intArrayOf(0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), Art.INK)) if (x !in list) list.add(x)
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 8f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Stamp colour", colour) { col -> colour = col; build() } } })
			shapes.removeAllViews()
			for ((k, n) in listOf("Box", "Text only", "Round").withIndex()) shapes.addView(toolText(n, design == k) { design = k; build() })
		}
		text.addTextChangedListener(object : android.text.TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: android.text.Editable?) { build() }
		})
		box.addView(preview, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 64f)))
		box.addView(text)
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(syms) })
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(cols); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f)) })
		box.addView(shapes)
		build()
		AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("New stamp").setView(ScrollView(c).apply { addView(box) })
			.setPositiveButton("Save and place") { _, _ ->
				val l = label()
				if (l.isEmpty()) { toast("Write a text or choose a symbol"); return@setPositiveButton }
				val s = Store.Stamp(l, colour, design)
				val all = Store.stamps(c); all.add(s); Store.setStamps(c, all)
				done(s)
			}
			.setNegativeButton("Cancel", null).show()
	}

	private fun addPictureAt(page: Int, x: Float, y: Float, bm: Bitmap) {
		val d = cur ?: return
		val jpeg = Art.jpeg(bm)
		d.engine?.addPicture(page, x, y, jpeg, bm.width, bm.height) { list, id -> edited(d, page, list, "Picture added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
	}

	/* ---------- pictures: where they come from, and seeing them ---------- */

	/** Asks where a picture should come from (last capture, clipboard, gallery, camera), then calls [done]. */
	private fun pictureSource(anchor: View, done: (Bitmap) -> Unit) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		val clips = Clips.list(this)
		if (lastCapture != null || clips.isNotEmpty()) m.menu.add(0, 1, 0, "Last capture")
		if (clips.isNotEmpty()) m.menu.add(0, 5, 0, "Clips (" + clips.size + ")…")
		m.menu.add(0, 2, 1, "Paste from clipboard")
		m.menu.add(0, 3, 2, "Gallery")
		m.menu.add(0, 4, 3, "Camera")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> (lastCapture ?: clips.firstOrNull()?.let { Clips.load(it) })?.let { done(it) }
				5 -> clipsGrid(done)
				2 -> {
					val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
					val clip = cm.primaryClip
					var bm: Bitmap? = null
					if (clip != null) for (k in 0 until clip.itemCount) { val u = clip.getItemAt(k).uri ?: continue; bm = Art.load(this, u); if (bm != null) break }
					if (bm != null) done(bm) else toast("There is no picture in the clipboard. Use Copy after a capture, or copy a picture in another app.")
				}
				3 -> {
					pendingPicture = done
					val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
					try { startActivityForResult(i, REQ_GALLERY) } catch (_: Throwable) { pendingPicture = null; toast("No gallery app") }
				}
				4 -> {
					pendingPicture = done
					val f = java.io.File(ShareProvider.dir(this), "camera-" + System.currentTimeMillis() + ".jpg")
					cameraFile = f
					val u = ShareProvider.uriFor(this, f)
					val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_OUTPUT, u)
						.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
					i.clipData = ClipData.newRawUri("", u)
					try { startActivityForResult(i, REQ_CAMERA) } catch (_: Throwable) { pendingPicture = null; toast("No camera app") }
				}
			}
			true
		}
		m.show()
	}

	/** The last captures, to put into a note (any PDF). */
	private fun clipsGrid(done: (Bitmap) -> Unit) {
		val c = this
		val files = Clips.list(c)
		var dlg: Dialog? = null
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 100f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 8f)
		}
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = files.size
			override fun getItem(p: Int) = files[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val img = (cv as? ImageView) ?: ImageView(c).apply {
					scaleType = ImageView.ScaleType.CENTER_CROP
					background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f), 1, Ui.LINE)
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.dp(c, 100f))
				}
				img.setImageBitmap(Clips.load(files[p], 300))
				return img
			}
		}
		grid.setOnItemClickListener { _, _, p, _ -> dlg?.dismiss(); Clips.load(files[p])?.let { done(it) } ?: toast("Could not read that clip") }
		dlg = Sheets.bottom(this, "Clips", FrameLayout(c).apply { addView(grid, FrameLayout.LayoutParams(Ui.MATCH, minOf(Ui.dp(c, 420f), (resources.displayMetrics.heightPixels * 0.6f).toInt()))) })
	}

	private fun openPictures(page: Int, id: Int, start: Int) {
		val d = cur ?: return
		val e = d.engine ?: return
		val an = pages.selectedAnnot?.takeIf { it.first == page && it.second.id == id }?.second
		val generation = ++previewGeneration
		e.loadPictures(page, id) { list ->
			if (generation != previewGeneration || cur !== d) return@loadPictures
			val bms = list.mapNotNull { Art.decode(it, 2400) }
			if (bms.isEmpty() && an?.link == null && an?.text.isNullOrBlank()) { toast("No picture found"); return@loadPictures }
			showViewer(bms, start, an?.text.orEmpty(), an?.link, true, an != null)
		}
	}

	/** Shared floating annotation preview; images keep their pinch/pan and swipe gestures. */
	private fun showViewer(bms: List<Bitmap>, start: Int, content: String = "", link: NoteLink? = null, owned: Boolean = false, canEdit: Boolean = false) {
		closePopup()
		val c = this
		val frame = FrameLayout(c).apply { background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE); elevation = Ui.dpf(c, 12f); isClickable = true; clipToOutline = true }
		popupBox = frame
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
		val title = Ui.text(c, "Annotation preview", 14f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 12f), 0, 0, 0) }
		head.addView(title, Ui.lp(0, Ui.WRAP, 1f))
		if (canEdit && pages.selectedAnnot != null) head.addView(Ui.icon(c, R.drawable.ic_edit_w, Ui.INK, 40f) { closePopup(); editSelected() })
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 40f) { closePopup() })
		col.addView(head, Ui.lp(Ui.MATCH, Ui.dp(c, 44f)))
		// Fixed pop-up size, whatever the text length: the text scrolls inside its own area.
		val w = minOf(root.width, maxOf(Ui.dp(c, 240f), (root.width * .64f).toInt()))
		val h = if (bms.isEmpty()) minOf(root.height, maxOf(Ui.dp(c, 200f), (root.height * .4f).toInt()))
			else minOf(root.height, maxOf(Ui.dp(c, 200f), (root.height * .55f).toInt()))
		if (content.isNotBlank()) {
			val textLimit = maxOf(Ui.dp(c, 64f), (h * 0.3f).toInt())
			val textScroll = object : ScrollView(c) {
				override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
					// With pictures, the text never takes more than ~30% of the pop-up.
					val hs = if (bms.isEmpty()) heightMeasureSpec else View.MeasureSpec.makeMeasureSpec(textLimit, View.MeasureSpec.AT_MOST)
					super.onMeasure(widthMeasureSpec, hs)
				}
			}.apply {
				isFillViewport = false
				isVerticalScrollBarEnabled = true
				addView(Ui.text(c, content, 14f, Ui.INK).apply {
					setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
					setTextIsSelectable(true)
				})
			}
			col.addView(textScroll, if (bms.isEmpty()) Ui.lp(Ui.MATCH, 0, 1f) else Ui.lp(Ui.MATCH, Ui.WRAP))
		} else if (bms.isEmpty()) col.addView(View(c), Ui.lp(Ui.MATCH, 0, 1f))
		if (link != null) col.addView(Ui.text(c, if (link.isWeb) link.url else "Open source PDF", 13f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f)); setOnClickListener { openLink(link) } })
		if (bms.isNotEmpty()) {
			var index = start.coerceIn(0, bms.lastIndex)
			val img = ZoomImage(c)
			val buttons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
			val counter = Ui.text(c, "", 12f, Ui.INK)
			fun show() { img.bitmap = bms[index]; counter.text = "${index + 1} / ${bms.size}" }
			img.onSwipe = { dir -> index = (index + dir).coerceIn(0, bms.lastIndex); show() }
			col.addView(img, Ui.lp(Ui.MATCH, 0, 1f))
			buttons.addView(Ui.text(c, "‹", 24f, Ui.ACCENT).apply { setPadding(12,0,12,0); setOnClickListener { index = (index-1).coerceAtLeast(0); show() } })
			buttons.addView(counter)
			buttons.addView(Ui.text(c, "›", 24f, Ui.ACCENT).apply { setPadding(12,0,12,0); setOnClickListener { index = (index+1).coerceAtMost(bms.lastIndex); show() } })
			buttons.addView(Ui.icon(c, R.drawable.ic_share_w, Ui.INK, 36f) { Images.share(c, bms[index]) })
			buttons.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 36f) { Images.copy(c, bms[index]) })
			buttons.addView(Ui.icon(c, R.drawable.ic_camera_w, Ui.INK, 36f) { savePicture(bms[index]) })
			col.addView(buttons); show()
			if (owned) frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
				override fun onViewAttachedToWindow(v: View) {}
				override fun onViewDetachedFromWindow(v: View) { img.bitmap = null; bms.forEach { if (!it.isRecycled && it !== pendingImage) it.recycle() } }
			})
		}
		val grip = Ui.text(c, "Resize  ↘", 12f, Ui.MUTED).apply { gravity = Gravity.END; setPadding(0, 8, 12, 8) }
		col.addView(grip)
		frame.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		root.addView(frame, FrameLayout.LayoutParams(w, h).apply { leftMargin = (root.width-w)/2; topMargin = (root.height-h)/2 })
		var dx = 0f; var dy = 0f; var sw = 0; var sh = 0
		title.setOnTouchListener { _, ev ->
			val lp = frame.layoutParams as FrameLayout.LayoutParams
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = ev.rawX - lp.leftMargin; dy = ev.rawY - lp.topMargin }
				android.view.MotionEvent.ACTION_MOVE -> { lp.leftMargin = (ev.rawX-dx).toInt().coerceIn(0, maxOf(0, root.width-frame.width)); lp.topMargin = (ev.rawY-dy).toInt().coerceIn(0, maxOf(0, root.height-frame.height)); frame.layoutParams = lp }
			}; true
		}
		grip.setOnTouchListener { _, ev ->
			val lp = frame.layoutParams as FrameLayout.LayoutParams
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = ev.rawX; dy = ev.rawY; sw = frame.width; sh = frame.height }
				android.view.MotionEvent.ACTION_MOVE -> {
					val mw = maxOf(1, root.width-lp.leftMargin); val mh = maxOf(1, root.height-lp.topMargin)
					lp.width = (sw+ev.rawX-dx).toInt().coerceIn(minOf(Ui.dp(c, 220f), mw),mw)
					lp.height = (sh+ev.rawY-dy).toInt().coerceIn(minOf(Ui.dp(c, 180f), mh),mh)
					frame.layoutParams = lp
				}
			}; true
		}
	}

	private fun savePicture(bm: Bitmap) {
		if (!Images.saveToGallery(this, bm)) pendingImage = bm
	}

	/* ---------- attachments ---------- */

	private fun pickAttachment() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		try { startActivityForResult(i, REQ_ATTACH) } catch (_: Throwable) { toast("No file picker") }
	}

	private fun openAttachment(share: Boolean) {
		val e = cur?.engine ?: return
		val (p, an) = pages.selectedAnnot ?: return
		e.openAttachment(p, an.id) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openAttachment }
			val u = ShareProvider.uriFor(this, f)
			val mime = contentResolver.getType(u) ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u)
			else Intent(Intent.ACTION_VIEW).setDataAndType(u, mime)
			i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			if (share) { try { startActivity(Intent.createChooser(i, "Share file")) } catch (_: Throwable) { toast("No app can share " + f.name) } }
			else confirmOpenEmbedded(f) { try { startActivity(i) } catch (_: Throwable) { toast("No app can open " + f.name) } }
		}
	}

	/* ---------- the text designer (notes in a panel; text boxes on the page) ---------- */

	private fun editSelected() {
		val (p, an) = pages.selectedAnnot ?: return
		openEditor(EditTarget.Existing(p, an), an.obj?.text ?: an.text)
	}

	private fun targetObjKind(t: EditTarget?): Int = when (t) {
		is EditTarget.NewObj -> t.o.kind
		is EditTarget.Existing -> t.an.obj?.kind ?: -1
		else -> -1
	}

	private fun targetIsNote(t: EditTarget?) = t is EditTarget.NewNote || (t is EditTarget.Existing && t.an.isNote)

	private fun styleKey(t: EditTarget?) = when (targetObjKind(t)) { Obj.TEXTBOX -> "textbox"; Obj.TYPEWRITER -> "typewriter"; else -> "note" }

	private fun curEdit(): RichEdit = if (inline != null) inlineText else editorText
	private fun curK(): Float = if (inline != null) inlineK else panelK

	private fun faceOf(st: TextStyle): Typeface = Typeface.create(Art.family(st.font), when { st.bold && st.italic -> Typeface.BOLD_ITALIC; st.bold -> Typeface.BOLD; st.italic -> Typeface.ITALIC; else -> Typeface.NORMAL })

	/**
	 * The ground the text being written sits on: the page's paper colour for
	 * on-page text, the panel card for the note editor. Keyed to that ground,
	 * not to the app theme — Dark chrome over a white page still writes dark.
	 */
	private fun editBg(): Int = if (inline != null) pages.paperColor else Ui.CARD

	/** The editor's base look (the parts with their own style keep it).
	 *  The base colour is drawn readable on [editBg] (see [Ui.readableOn]):
	 *  the saved style keeps the true colour, only what's typed is stood in. */
	private fun applyBase(et: EditText, k: Float) {
		et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, edStyle.pt * k)
		et.setTextColor(Ui.readableOn(edStyle.color, editBg()))
		et.typeface = faceOf(edStyle)
	}

	private fun openEditor(t: EditTarget, text: String) {
		closePopup()
		if (editor.visibility == View.VISIBLE) closeEditor(true)
		editTarget = t
		emptyPress = null
		hideSelBar()
		edNewPics.clear(); edOldPics.clear(); edRemoved.clear()
		edNewFiles.clear(); edOldFiles.clear(); edRemovedFiles.clear()
		edStyle = Store.lastStyle(this, styleKey(t)) ?: TextStyle()
		edIcon = "Note"; edCat = ""; edNoteColour = colourFor("note"); edNoteSize = Store.noteSize(this)
		edLink = null; edLinkChanged = false; edShowMore = false
		edDesign = 0
		edSolid = Store.lastSolid(this, styleKey(t))
		when (t) {
			is EditTarget.Existing -> {
				val an = t.an
				edStyle = (an.obj?.style ?: an.style ?: TextStyle()).copy()
				edIcon = an.icon.ifEmpty { "Note" }
				edCat = an.cat
				edNoteColour = an.color
				if (an.isNote) edNoteSize = Math.round(an.rect.width()).coerceIn(10, 72)
				edLink = an.link
				edOldFiles.addAll(an.files)
				an.obj?.let { edDesign = it.design; edSolid = it.solid }
				if (an.pics > 0 && !an.isPicture) cur?.engine?.loadPictures(t.page, an.id) { list ->
					if (editTarget !== t) return@loadPictures
					for (b in list) edOldPics.add(Art.decode(b, 240))
					fillEditorAttach()
				}
			}
			is EditTarget.NewObj -> { edStyle = t.o.style.copy(); edDesign = t.o.design; edSolid = t.o.solid }
			is EditTarget.NewNote -> edNoteColour = t.colour
			else -> { }
		}
		val kind = targetObjKind(t)
		if (kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) { startInline(t, text); return }
		editorTitle.text = when (t) {
			is EditTarget.HighlightNote -> "Note on the highlight"
			is EditTarget.NewNote -> "New note"
			is EditTarget.Reply -> "Reply"
			is EditTarget.Existing -> "Edit note"
			else -> "Note"
		}
		editorTitle.visibility = View.VISIBLE
		editorText.visibility = View.VISIBLE
		editorButtons.visibility = View.VISIBLE
		applyBase(editorText, panelK)
		editorText.setText(edStyle.spanned(text, panelK, Ui.CARD))
		editorText.setSelection(editorText.text.length)
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		editorText.requestFocus()
		editorText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editorText, 0) }, 120)
	}

	/** The editor sits just above the keyboard. */
	private fun positionEditor() {
		val lp = editor.layoutParams as FrameLayout.LayoutParams
		val m = Ui.dp(this, 8f)
		if (lp.bottomMargin != m) { lp.bottomMargin = m; editor.layoutParams = lp }
	}

	private fun onKeyboard() {
		if (editor.visibility == View.VISIBLE) { positionEditor(); editor.post { layoutInline() } }
	}

	/* ----- writing on the page ----- */

	private var inlineGrowLeft = false
	private var inlineMinW = 40f
	private var inlineBusy = false
	/** Direct typing in the notebook: the box spans from the tap to the page's right margin. */
	private var inlineFullWidth = false

	private fun startInline(t: EditTarget, text: String) {
		closePopup()
		val page: Int
		val o: Obj
		when (t) {
			is EditTarget.NewObj -> { page = t.page; o = t.o.copy() }
			is EditTarget.Existing -> { page = t.page; o = t.an.obj?.copy() ?: return }
			else -> return
		}
		o.style = edStyle; o.design = edDesign; o.solid = edSolid; o.text = text
		inline = Pair(page, o)
		// A brand-new box starts readable on this page: on a Night/Black page the
		// remembered default (near-black ink) would vanish, so it is stood in here
		// and saved that way. Existing boxes keep their saved colours untouched —
		// only their typing display is stood in (applyBase/spanned displayBg).
		if (t is EditTarget.NewObj) {
			edStyle.color = Ui.readableOn(edStyle.color, pages.paperColor)
			for (si in edStyle.spans.indices) {
				val sp = edStyle.spans[si]
				if (sp.type == 'c') edStyle.spans[si] = TSpan(sp.start, sp.end, sp.type, Ui.readableOn(sp.v, pages.paperColor))
			}
		}
		inlineExisting = if (t is EditTarget.Existing) t.an.id else 0
		if (inlineExisting != 0) applyFilter()
		inlineK = pages.screenScale(page)
		inlineGrowLeft = o.hasTip && o.box.right <= o.tipX + 1f
		inlineFullWidth = inlineExisting == 0 && o.kind == Obj.TYPEWRITER && !o.hasTip && pages === notePages
		inlineMinW = when {
			inlineExisting != 0 -> o.box.width()
			// Direct typing on a notebook page starts at the tap and runs to the
			// right margin (see onBlankTap): keep that span as the floor so the
			// first lines wrap at the margin instead of in a narrow column.
			inlineFullWidth -> o.box.width()
			else -> 40f
		}
		inlineBusy = true
		applyBase(inlineText, inlineK)
		inlineText.setText(edStyle.spanned(text, inlineK, pages.paperColor))
		inlineText.setSelection(inlineText.text.length)
		inlineBusy = false
		inlineText.visibility = View.VISIBLE
		pages.previewText = false
		inlineChanged()
		editorTitle.visibility = View.GONE
		editorText.visibility = View.GONE
		editorButtons.visibility = View.GONE
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		inlineText.requestFocus()
		inlineText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(inlineText, 0) }, 120)
	}

	/** Where the notebook pane sits in root coordinates (needed to map its edges to page points). */
	private fun refreshNoteScreen() {
		if (pages === notePages) {
			val a = IntArray(2); val b = IntArray(2)
			root.getLocationInWindow(a); notePages.getLocationInWindow(b)
			notePages.screenDx = (b[0] - a[0]).toFloat() - notePages.translationX
			notePages.screenDy = (b[1] - a[1]).toFloat() - notePages.translationY
		}
	}

	/**
	 * Room from the box to the edge of the part of the page actually visible in its pane,
	 * in page points. At zoom 1 this is at least the room to the page margin; zoomed in
	 * (page wider than the pane) it is much less — the live box/editor must wrap there
	 * instead of running past the pane onto the book (or off the screen).
	 */
	private fun inlineVisibleRoom(page: Int, o: Obj): Float {
		if (pages.width <= 0) return Float.MAX_VALUE
		refreshNoteScreen()
		val boxTop = pages.toScreen(page, RectF(o.box.left, o.box.top, o.box.left, o.box.top))
		val edgeX = if (inlineGrowLeft) pages.screenDx else pages.screenDx + pages.width
		val pt = pages.pointAtScreen(edgeX, boxTop.top) ?: return Float.MAX_VALUE
		if (pt.first != page) return Float.MAX_VALUE
		return if (inlineGrowLeft) o.box.right - pt.second else pt.second - o.box.left
	}

	private fun inlineMaxW(page: Int, o: Obj): Float {
		val area = pages.pageArea(page) ?: return 200f
		val pageRoom = if (inlineGrowLeft) o.box.right - area.left - 6f else area.right - 6f - o.box.left
		val room = minOf(pageRoom, inlineVisibleRoom(page, o))
		// A plain new box (and any box on a blank notebook page) may use all the room
		// to the margin, so a paragraph wraps at the margin — not at 40% of the page.
		// Boxes already on a book page, and arrow/margin boxes, keep their old bound
		// so re-editing them does not suddenly reflow across the page.
		val fullRoom = !inlineGrowLeft && !o.hasTip && (inlineExisting == 0 || pages === notePages)
		val lim = if (fullRoom) room else maxOf(inlineMinW, area.width() * 0.4f)
		return maxOf(40f, minOf(lim, room))
	}

	/** The text changed: the box takes the text's size, the frame is drawn again under the text. */
	private fun inlineChanged() {
		if (inlineBusy) return
		val (page, o) = inline ?: return
		o.text = inlineText.text.toString()
		o.style = TextStyle.fromSpanned(inlineText.text, edStyle)
		o.design = edDesign; o.solid = edSolid
		o.pics = edOldPics.indices.count { it !in edRemoved } + edNewPics.size
		val right = o.box.right
		Art.autoSize(o, minOf(inlineMinW, inlineMaxW(page, o)), inlineMaxW(page, o))
		if (inlineGrowLeft) o.box.offset(right - o.box.right, 0f)
		pages.editPreview = Pair(page, o)
		layoutInline()
	}

	/** Puts the text field exactly over the box on the screen, and keeps it above the keyboard. */
	private fun layoutInline() {
		val (page, o) = inline ?: return
		if (inlineBusy) return
		refreshNoteScreen()
		val k = pages.screenScale(page)
		if (Math.abs(k - inlineK) > 0.001f) {
			// Zoomed: the text is drawn at the new size.
			inlineK = k
			val st = TextStyle.fromSpanned(inlineText.text, edStyle)
			val a = inlineText.selectionStart; val b = inlineText.selectionEnd
			val txt = inlineText.text.toString()
			inlineBusy = true
			applyBase(inlineText, k)
			inlineText.setText(st.spanned(txt, k, pages.paperColor))
			if (a >= 0 && b <= txt.length) inlineText.setSelection(a, b)
			inlineBusy = false
			// Zoom also changed how much of the page the pane shows: re-fit the box
			// to the visible room (inlineMaxW) so the text wraps inside the pane
			// instead of past its edge. inlineChanged lays the editor out again
			// (now at the new scale), so there is nothing left to do here.
			inlineChanged()
			return
		}
		val r = pages.toScreen(page, o.box)
		// Keep the box between the top bar and the editor above the keyboard.
		// The screen above the keyboard (the window gets shorter while it is open).
		val visible = root.height - root.paddingTop - root.paddingBottom
		val editorTop = visible - (if (editor.height > 0) editor.height else Ui.dp(this, 120f)) - Ui.dp(this, 16f)
		val topLimit = (if (barsShown) topWrap.bottom else 0) + Ui.dp(this, 8f)
		var ty = 0f
		if (r.bottom > editorTop) ty = editorTop - r.bottom
		if (r.top + ty < topLimit) ty = topLimit - r.top
		ty = minOf(0f, ty)
		if (Math.abs(pages.translationY - ty) > 1f) pages.translationY = ty
		r.offset(0f, ty)
		val pad = (Art.textInset(o) * k).toInt()
		val lp = inlineText.layoutParams as FrameLayout.LayoutParams
		// Keep the editor inside its pane: zoomed in, the box can be wider than the
		// part of the page on show, and the editor (a child of the root, over every
		// pane) would otherwise paint text past the notebook's edge. The field
		// wraps at its own width, so clamping the width wraps the text too.
		var leftPx = r.left
		var w = r.width().toInt()
		if (pages.width > 0) {
			val paneLeft = pages.screenDx
			val paneRight = paneLeft + pages.width
			if (leftPx < paneLeft) leftPx = paneLeft
			val maxW = (paneRight - leftPx).toInt()
			if (maxW > 0 && w > maxW) w = maxW
		}
		val widthPx = maxOf(w, Ui.dp(this, 24f))
		val h = maxOf(r.height().toInt() + pad, Ui.dp(this, 20f))
		if (lp.leftMargin != leftPx.toInt() || lp.topMargin != r.top.toInt() || lp.width != widthPx || lp.height != h) {
			lp.leftMargin = leftPx.toInt(); lp.topMargin = r.top.toInt(); lp.width = widthPx; lp.height = h
			inlineText.layoutParams = lp
		}
		if (inlineText.paddingLeft != pad || inlineText.paddingTop != pad) inlineText.setPadding(pad, pad, pad, 0)
	}

	private fun endInline() {
		inline = null
		inlineText.visibility = View.GONE
		pages.translationY = 0f
	}

	/* ----- the tools: colour, size, B, I, pictures, files, link ----- */

	/** Colour, bold, italic and size where the cursor (or the start of the selection) is. */
	private fun effective(): IntArray {
		val et = curEdit()
		val a = et.selectionStart; val b = et.selectionEnd
		val e = et.text
		if (e == null || a < 0 || b <= a) return intArrayOf(edStyle.color, if (edStyle.bold) 1 else 0, if (edStyle.italic) 1 else 0, edStyle.pt)
		return TextStyle.fromSpanned(e, edStyle).at(a)
	}

	private fun copySpan(sp: Any): Any = when (sp) {
		is DisplayColSpan -> DisplayColSpan(sp.shown, sp.saved)
		is ColSpan -> ColSpan(sp.c); is BoldSpan -> BoldSpan(sp.on); is ItalSpan -> ItalSpan(sp.on); is PtSpan -> PtSpan(sp.pt, sp.k); else -> sp
	}

	/** Sets colour ('c'), bold ('b'), italic ('i') or size ('p'): on the selected words, or on the whole text when nothing is selected. */
	private fun setAttr(type: Char, v: Int) {
		val et = curEdit()
		val e = et.text ?: return
		val a = et.selectionStart; val b = et.selectionEnd
		if (a >= 0 && b > a) {
			val cls: Class<*> = when (type) { 'c' -> ColSpan::class.java; 'b' -> BoldSpan::class.java; 'i' -> ItalSpan::class.java; else -> PtSpan::class.java }
			for (sp in e.getSpans(a, b, cls)) {
				val s0 = e.getSpanStart(sp); val e0 = e.getSpanEnd(sp)
				e.removeSpan(sp)
				if (s0 < a) e.setSpan(copySpan(sp), s0, a, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
				if (e0 > b) e.setSpan(copySpan(sp), b, e0, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
			}
			val span: Any = when (type) { 'c' -> colourSpan(v, editBg()); 'b' -> BoldSpan(v == 1); 'i' -> ItalSpan(v == 1); else -> PtSpan(v, curK()) }
			e.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
		} else {
			when (type) { 'c' -> edStyle.color = v; 'b' -> edStyle.bold = v == 1; 'i' -> edStyle.italic = v == 1; else -> edStyle.pt = v }
			applyBase(et, curK())
		}
		inlineChanged()
		fillEditorTools()
	}

	private fun toolText(s: String, on: Boolean, click: (View) -> Unit): TextView =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click(it) }
		}

	private var shownEff = IntArray(0)
	private var shownBullet = false

	/** The line under the cursor is a bullet: then indent / outdent are offered. */
	private fun inBullet(): Boolean {
		val e = curEdit(); val t = e.text?.toString() ?: return false
		val i = t.lastIndexOf('\n', (e.selectionStart - 1).coerceAtLeast(-1)) + 1
		return Regex("^ *• ").containsMatchIn(t.substring(i))
	}

	/** The cursor moved: show the style there (only rebuilt when it differs). */
	private fun toolsIfChanged() {
		if (editTarget == null) return
		if (!effective().contentEquals(shownEff) || inBullet() != shownBullet) fillEditorTools()
	}

	private fun fillEditorTools() {
		val c = this
		val t = editTarget ?: return
		shownEff = effective()
		shownBullet = inBullet()
		editorTools.removeAllViews()
		editorExtra.removeAllViews()
		if (t is EditTarget.Reply) { editorTools.visibility = View.GONE; editorExtra.visibility = View.GONE; return }
		editorTools.visibility = View.VISIBLE
		val eff = effective()
		val kind = targetObjKind(t)
		// Text colour: "A" over a bar in the colour.
		editorTools.addView(LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			addView(Ui.text(c, "A", 17f, Ui.INK, Ui.SANS_MEDIUM).apply { gravity = Gravity.CENTER })
			addView(View(c).apply { background = Ui.round(eff[0], Ui.dpf(c, 2f), 1, Ui.LINE) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 4f)))
			isClickable = true
			setOnClickListener { v -> colourPalette(v, eff[0]) }
		})
		editorTools.addView(toolText("B", eff[1] == 1) { setAttr('b', if (eff[1] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.BOLD) })
		editorTools.addView(toolText("I", eff[2] == 1) { setAttr('i', if (eff[2] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.ITALIC) })
		// Size in points: one button, tap for the list of sizes.
		editorTools.addView(toolText(eff[3].toString() + " pt ▾", false) { v -> sizeMenu(v, eff[3]) })
		editorTools.addView(sep())
		// List; indent / outdent appear only while the cursor is on a bullet line.
		editorTools.addView(toolText("• List", shownBullet) { curEdit().toggleBullet(); fillEditorTools() })
		if (shownBullet) {
			editorTools.addView(toolText("⇤", false) { curEdit().indentBullet(false) }.apply { textSize = 20f })
			editorTools.addView(toolText("⇥", false) { curEdit().indentBullet(true) }.apply { textSize = 20f })
		}
		if (kind == Obj.TEXTBOX) editorTools.addView(toolText("✓ Done", true) { closeEditor(true) })
		editorTools.addView(sep())
		if (kind != Obj.TYPEWRITER) {
			editorTools.addView(stripIcon(R.drawable.ic_image, false) { pictureSource(editorTools) { bm -> edNewPics.add(bm); fillEditorAttach(); inlineChanged() } })
			if (kind < 0) editorTools.addView(stripIcon(R.drawable.ic_attach, false) { pickNoteFile() })
			editorTools.addView(stripIcon(R.drawable.ic_link, edLink != null) { linkMenu(editorTools) })
		}
		if (inline != null) {
			if (kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) editorTools.addView(stripIcon(R.drawable.ic_more, edShowMore) { edShowMore = !edShowMore; fillEditorTools() })
			editorTools.addView(sep())
			editorTools.addView(stripIcon(R.drawable.ic_close, false) { closeEditor(false) })
			editorTools.addView(toolText("Done", true) { closeEditor(true) })
		}
		// More rows: kinds of sticky note, or (⋯) the look of a text box.
		editorExtra.removeAllViews()
		editorExtra.visibility = View.GONE
		fun row(title: String? = null): LinearLayout {
			val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			if (title != null) r.addView(Ui.text(c, title, 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 8f), 0) })
			editorExtra.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(r); setPadding(0, Ui.dp(c, 3f), 0, Ui.dp(c, 3f)) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorExtra.visibility = View.VISIBLE
			return r
		}
		if (targetIsNote(t)) {
			val r = row()
			for ((k, name) in NOTE_ICONS.withIndex()) if (k < 4) r.addView(noteChip(NOTE_ICON_RES[k], name, null, edCat.isEmpty() && edIcon == name) { edIcon = name; edCat = ""; fillEditorTools() })
			val cats = Store.noteCats(c)
			for (cat in cats) r.addView(noteChip(iconRes(cat.icon), cat.name, cat.colour, edCat == cat.name, {
				AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Delete the kind “" + cat.name + "”?")
					.setMessage("Notes of this kind stay as they are.")
					.setPositiveButton("Delete") { _, _ -> Store.setNoteCats(c, Store.noteCats(c).filter { it.name != cat.name }); if (edCat == cat.name) edCat = ""; fillEditorTools() }
					.setNegativeButton("Cancel", null).show()
			}) { edIcon = cat.icon; edCat = cat.name; edNoteColour = cat.colour; fillEditorTools() })
			r.addView(toolText("+ New", false) { newNoteKind() })
			return
		}
		val o = inline?.second
		if (inline == null || !edShowMore || o == null) return
		fun redo() { inlineChanged(); fillEditorTools() }
		val r3 = row()
		if (kind != Obj.TYPEWRITER) {
			r3.addView(stripText("See-through", !edSolid) { edSolid = false; redo() })
			r3.addView(stripText("Solid", edSolid) { edSolid = true; redo() })
			r3.addView(sep())
		}
		r3.addView(Ui.text(c, "Font", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 6f), 0) })
		for ((k, n) in listOf("Sans", "Comic", "Serif").withIndex()) r3.addView(toolText(n, edStyle.font == k) {
			edStyle.font = k; applyBase(inlineText, inlineK); redo()
		}.apply { typeface = Art.family(k) })
	}



	private fun noteChip(icon: Int, label: String, colour: Int?, on: Boolean, longClick: (() -> Unit)? = null, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 7f), Ui.dp(c, 12f), Ui.dp(c, 7f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 18f)).apply { rightMargin = Ui.dp(c, 6f) })
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 5f)) }, LinearLayout.LayoutParams(Ui.dp(c, 10f), Ui.dp(c, 10f)).apply { rightMargin = Ui.dp(c, 6f) })
			addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { click() }
			if (longClick != null) setOnLongClickListener { longClick(); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
	}

	/** "+ New": the user's own kind of sticky note (name, icon, colour), for every PDF. */
	private fun newNoteKind() {
		val c = this
		var icon = "Note"
		var colour = colours[0]
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val name = Ui.styleEditText(EditText(c)).apply { hint = "Name, e.g. Exam or Ask sir"; setSingleLine() }
		box.addView(name)
		val icons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		fun build() {
			icons.removeAllViews()
			for ((k, n) in NOTE_ICONS.withIndex()) icons.addView(ImageView(c).apply {
				setImageResource(NOTE_ICON_RES[k])
				val on = icon == n
				imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
				scaleType = ImageView.ScaleType.CENTER
				background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f)) else Ui.ripple(null, Ui.dpf(c, 10f))
				setOnClickListener { icon = n; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 40f), Ui.dp(c, 40f)))
			cols.removeAllViews()
			val list = colours.toMutableList()
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 10f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Note colour", colour) { col -> colour = col; build() } } })
		}
		build()
		box.addView(icons)
		box.addView(cols)
		AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("New kind of note").setView(box)
			.setPositiveButton("Add") { _, _ ->
				val n = name.text.toString().trim()
				if (n.isEmpty()) return@setPositiveButton
				val l = Store.noteCats(c).filter { it.name != n }.toMutableList()
				l.add(Store.NoteCat(n, icon, colour))
				Store.setNoteCats(c, l)
				edIcon = icon; edCat = n; edNoteColour = colour
				fillEditorTools()
			}
			.setNegativeButton("Cancel", null).show()
	}

	/** The text colours: black, grey, the four colours, red, blue, green, purple, your own; + adds one. */
	private fun colourPalette(anchor: View, current: Int) {
		val c = this
		val row = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f), Ui.dp(c, 8f))
		}
		val holder = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row); background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE); elevation = Ui.dpf(c, 8f) }
		val pw = android.widget.PopupWindow(holder, minOf(root.width - Ui.dp(c, 24f), Ui.dp(c, 560f)), Ui.WRAP, false).apply { isOutsideTouchable = true; elevation = Ui.dpf(c, 8f) }
		val mine = Store.textColours(c)
		val all = ArrayList<Int>()
		all.add(TEXT_COLOURS[0]); all.add(TEXT_COLOURS[1]); for (x in colours) all.add(x); for (k in 2 until TEXT_COLOURS.size) all.add(TEXT_COLOURS[k])
		for (x in mine) if (x !in all) all.add(x)
		for (col in all) row.addView(View(c).apply {
			val on = sameColour(col, current)
			background = Ui.ripple(Ui.round(col, Ui.dpf(c, 15f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 15f))
			isClickable = true
			setOnClickListener { pw.dismiss(); setAttr('c', col) }
			if (col in mine) setOnLongClickListener { Store.setTextColours(c, Store.textColours(c).filter { it != col }); pw.dismiss(); toast("Colour removed"); true }
		}, LinearLayout.LayoutParams(Ui.dp(c, 30f), Ui.dp(c, 30f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		row.addView(Ui.text(c, "+", 20f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 8f), 0)
			setOnClickListener {
				pw.dismiss()
				Sheets.pickColour(c, "Text colour", current, showOpacity = false) { col ->
					val l = Store.textColours(c).filter { it != col }.toMutableList(); l.add(col)
					Store.setTextColours(c, l.takeLast(8))
					setAttr('c', col)
				}
			}
		})
		val loc = IntArray(2)
		editor.getLocationInWindow(loc)
		val rl = IntArray(2)
		root.getLocationInWindow(rl)
		pw.showAtLocation(root, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, maxOf(0, loc[1] - Ui.dp(c, 58f)))
	}

	private fun sizeMenu(anchor: View, current: Int) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		for ((k, pt) in PT_SIZES.withIndex()) m.menu.add(0, k, k, (if (pt == current) "✓ " else "") + pt + " pt")
		m.setOnMenuItemClickListener { item -> setAttr('p', PT_SIZES[item.itemId]); true }
		m.show()
	}

	/** Link: paste a copied place link or web address, type a web address, or remove the link. */
	private fun linkMenu(anchor: View) {
		val c = this
		val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
		val clip = try { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString() } catch (_: Throwable) { null }
		val pasted = NoteLink.fromClip(clip)
		val m = PopupMenu(Ui.popupContext(c), anchor)
		if (pasted != null) m.menu.add(0, 1, 0, "Paste link: " + pasted.chip(cur?.book?.key))
		else m.menu.add(0, 9, 0, "Copy a link first (long-press → Copy link)").isEnabled = false
		m.menu.add(0, 2, 1, "Website address…")
		if (edLink != null) m.menu.add(0, 3, 2, "Remove the link")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> { edLink = pasted; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
				2 -> {
					val e = Ui.styleEditText(EditText(c)).apply { hint = "https://"; setSingleLine(); inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI; setText(if (edLink?.isWeb == true) edLink?.url else "") }
					val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
					AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Link to a website").setView(pad)
						.setPositiveButton("OK") { _, _ ->
							var u = e.text.toString().trim()
							if (u.isNotEmpty()) {
								if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
								edLink = NoteLink('u', url = u); edLinkChanged = true; fillEditorAttach(); fillEditorTools()
							}
						}
						.setNegativeButton("Cancel", null).show()
				}
				3 -> { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
			}
			true
		}
		m.show()
	}

	private fun pickNoteFile() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		noteFilePickerOpen = true
		try { startActivityForResult(i, REQ_NOTE_FILE) } catch (_: Throwable) { noteFilePickerOpen = false; toast("No file picker") }
	}

	private fun fillEditorAttach() {
		fillEditorPics()
		val c = this
		editorLinks.removeAllViews()
		fun chip(icon: Int, label: String, remove: () -> Unit) = editorLinks.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 3f), Ui.dp(c, 2f), Ui.dp(c, 3f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.INK).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 200f) })
			addView(ImageView(c).apply { setImageResource(R.drawable.ic_close_s); scaleType = ImageView.ScaleType.CENTER; setOnClickListener { remove() } }, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)))
		}, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) })
		for ((k, n) in edOldFiles.withIndex()) if (k !in edRemovedFiles) chip(R.drawable.ic_attach, n) { edRemovedFiles.add(k); fillEditorAttach() }
		for (f in edNewFiles.toList()) chip(R.drawable.ic_attach, f.second) { edNewFiles.remove(f); fillEditorAttach() }
		edLink?.let { l -> chip(R.drawable.ic_link, l.chip(cur?.book?.key)) { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() } }
		(editorLinks.parent as View).visibility = if (editorLinks.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun fillEditorPics() {
		val c = this
		editorPics.removeAllViews()
		fun thumb(bm: Bitmap?, remove: () -> Unit) {
			val f = FrameLayout(c)
			f.addView(ImageView(c).apply {
				setImageBitmap(bm); scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f)); clipToOutline = true
				if (bm != null) setOnClickListener { showViewer(listOf(bm), 0) }
			}, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			f.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_w)
				background = Ui.round(0xAA000000.toInt(), Ui.dpf(c, 10f))
				setOnClickListener { remove() }
			}, FrameLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f), Gravity.TOP or Gravity.END))
			editorPics.addView(f, LinearLayout.LayoutParams(Ui.dp(c, 60f), Ui.dp(c, 60f)).apply { rightMargin = Ui.dp(c, 8f) })
		}
		for ((k, bm) in edOldPics.withIndex()) if (k !in edRemoved) thumb(bm) { edRemoved.add(k); fillEditorPics(); inlineChanged() }
		for (bm in edNewPics.toList()) thumb(bm) { edNewPics.remove(bm); fillEditorPics(); inlineChanged() }
		(editorPics.parent as View).visibility = if (editorPics.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun closeEditor(save: Boolean) {
		if (editor.visibility != View.VISIBLE) return
		val t = editTarget
		val inl = inline
		val et = curEdit()
		val raw = et.text?.toString() ?: ""
		val text = raw.trimEnd()
		val st = TextStyle.fromSpanned(et.text ?: android.text.SpannableString(""), edStyle)
		st.spans.removeAll { it.start >= text.length }
		for (sp in st.spans) if (sp.end > text.length) sp.end = text.length
		editor.visibility = View.GONE
		editTarget = null
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
		if (inl != null) endInline()
		val d = cur
		val e = d?.engine
		val wasExisting = inlineExisting
		inlineExisting = 0
		if (d == null || e == null || !save || t == null || (inl != null && text.isBlank() && t is EditTarget.NewObj)) {
			pages.editPreview = null
			if (wasExisting != 0) applyFilter()
			updateSelBar()
			return
		}
		// The saved object replaces the preview when its page is drawn again.
		if (inl != null) {
			inl.second.text = text; inl.second.style = st
			pages.previewText = true
			pages.editPreview = inl
			if (wasExisting != 0) e.setDrawFilter(0, emptySet()) { }
		}
		Store.setLastStyle(this, styleKey(t), st)
		val pics = edNewPics.map { Art.jpeg(it) }
		val sizeNow = (t as? EditTarget.Existing)?.an?.let { if (it.isNote) Math.round(it.rect.width()) else null }
		val noteSize = if (targetIsNote(t) && (t is EditTarget.NewNote || sizeNow != edNoteSize)) edNoteSize else null
		if (targetIsNote(t)) Store.setNoteSize(this, edNoteSize)
		val ex = PdfEngine.Extras(edLink, edLinkChanged, if (targetIsNote(t)) edCat else null, edNewFiles.map { it.first }, edRemovedFiles.toList(), noteSize,
			arrow = (t as? EditTarget.NewNote)?.arrow, setArrow = (t as? EditTarget.NewNote)?.arrow != null)
		val hasContent = text.isNotEmpty() || pics.isNotEmpty() || edNewFiles.isNotEmpty() || edLink != null
		when (t) {
			is EditTarget.HighlightNote ->
				e.addMarkup(t.page, t.type, t.quads, t.colour, text.ifEmpty { null }, st, pics, ex) { list, id ->
					edited(d, t.page, list, if (hasContent) "Note added" else "Highlighted", { nid -> if (nid != 0 && hasContent) pages.selectAnnotById(t.page, nid) }, id)
				}
			is EditTarget.NewNote -> {
				if (!hasContent) return
				e.addNote(t.page, t.x, t.y, edNoteColour, text, st, edIcon, pics, ex) { list, id ->
					edited(d, t.page, list, "Note added", null, id)
				}
				if (tool == Tool.NOTE) setTool(Tool.NONE)
			}
			is EditTarget.Reply -> if (text.isNotEmpty()) e.addReply(t.page, t.parentId, text) { list, _ -> edited(d, t.page, list, "Reply added", { pages.selectAnnotById(t.page, t.parentId) }) }
			is EditTarget.NewObj -> {
				val o = inl?.second ?: t.o
				o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
				saveObjLook(o)
				e.addObj(t.page, o, pics, ex) { list, id ->
					edited(d, t.page, list, "Added", { nid -> if (nid != 0 && cur === d && inline == null && !(d === noteDoc && o.kind == Obj.TYPEWRITER)) pages.selectAnnotById(t.page, nid) }, id) }
			}
			is EditTarget.Existing -> {
				val an = t.an
				val removed = edRemoved.sortedDescending()
				fun more(id: Int) {
					for (k in removed) e.removePicture(t.page, id, k) { list, _ -> edited(d, t.page, list, null) }
					if (pics.isNotEmpty()) e.addPictures(t.page, id, pics) { list, _ -> edited(d, t.page, list, null) }
					if (!ex.empty) e.setExtras(t.page, id, ex) { list, _ -> edited(d, t.page, list, null) }
				}
				val o0 = an.obj
				if (o0 != null) {
					val o = inl?.second ?: o0.copy()
					o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
					saveObjLook(o)
					e.updateObj(t.page, an.id, o) { list, nid ->
						if (list != null && nid != 0) more(nid)
						edited(d, t.page, list, "Changed", { n -> if (n != 0) pages.selectAnnotById(t.page,n) }, nid)
					}
				} else {
					e.setText(t.page, an.id, text, st) { list, _ -> edited(d, t.page, list, "Changed") }
					if (an.isNote && (edIcon != an.icon || edNoteColour != an.color)) e.setIcon(t.page, an.id, edIcon, if (edNoteColour != an.color) edNoteColour else null) { list, _ -> edited(d, t.page, list, null) }
					more(an.id)
				}
			}
		}
	}

	/** The next text box starts with this one's look. */
	private fun saveObjLook(o: Obj) {
		Store.setLastSolid(this, if (o.kind == Obj.TYPEWRITER) "typewriter" else "textbox", o.solid)
	}

	/* ---------- PageSlider.Listener ---------- */

	override fun onSeekStart() { pages.fastMode = true }

	override fun onSeek(page: Int) {
		pages.goToPage(page)
		subView.text = "Page " + (page + 1) + " of " + (cur?.engine?.pageCount ?: 0)
	}

	override fun onSeekEnd(page: Int) {
		pages.goToPage(page)
		pages.fastMode = false
	}

	/* ---------- bars ---------- */

	private fun updateSub() {
		updateNotebookTabAction()
		val d = cur ?: return
		val e = d.engine ?: return
		if (!d.opened) return
		val p = pages.page
		var s = if (pages.pagesPerScreen == 2 && p + 1 < e.pageCount) "Pages " + (p + 1) + "–" + (p + 2) + " of " + e.pageCount else "Page " + (p + 1) + " of " + e.pageCount
		if (d.totalNotes > 0) s += " · " + d.totalNotes + (if (d.totalNotes == 1) " note" else " notes")
		if (d.saving) s += " · Saving…" else if (d.saveProblemShown) s += " · Save failed · Retry" else if (e.dirty || e.pendingEdits) s += " · Not saved yet" else if (d.savedOnce) s += " · Saved"
		if (d === noteDoc) s = "Notebook · $s"
		subView.text = s
	}

	private fun showBars(show: Boolean) {
		val changed = show != barsShown
		barsShown = show
		if (panel.visibility == View.VISIBLE) main.post { placePanel() }
		main.post { marginToolStrip() }
		placeNotebookPane()
		refreshFloatingCapture()
		applyBarGeometry(changed)
	}

	private fun applyBarGeometry(animate: Boolean = false) {
		fun place(v: View, x: Float, y: Float) {
			v.animate().cancel()
			v.visibility = View.VISIBLE
			if (animate) v.animate().translationX(x).translationY(y).setDuration(180).start()
			else { v.translationX = x; v.translationY = y }
		}
		place(topWrap, 0f, if (barsShown) 0f else -topWrap.height.toFloat())
		place(bottomBar, 0f, if (barsShown) 0f else bottomBar.height.toFloat())
		// Left-edge dock: centred between the bars, sliding off the left edge
		// with them. (placeDock() can run before undoBar exists, hence the guard.)
		if (::dock.isInitialized && dockOnLeft) {
			val lp = dock.layoutParams as? FrameLayout.LayoutParams
			if (lp != null && root.height > 0) {
				val topR = if (barsShown) topWrap.height else 0
				val botR = if (barsShown) bottomBar.height else 0
				val h = if (dock.height > 0) dock.height else Ui.dp(this, dockHeightDp)
				val tm = topR + maxOf(0, (root.height - topR - botR - h) / 2)
				if (lp.topMargin != tm) { lp.topMargin = tm; dock.layoutParams = lp }
			}
			val hideX = if (dock.width > 0) dock.width.toFloat() else Ui.dpf(this, dockWidthDp)
			place(dock, if (barsShown) 0f else -hideX, 0f)
		} else if (::dock.isInitialized) {
			dock.animate().cancel(); dock.translationX = 0f; dock.translationY = 0f
		}
		if (slider.vertical) {
			place(slider, if (barsShown) 0f else Ui.dpf(this, 48f), 0f)
			sliderMargins()
		} else { slider.animate().cancel(); slider.translationX = 0f; slider.translationY = 0f; slider.visibility = if (penBarFloats()) View.GONE else View.VISIBLE }
		if (::undoBar.isInitialized && undoBar.visibility == View.VISIBLE) undoBar.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
	}

	/** The page slider along the bottom (in the bottom bar) or down the right edge (Settings). */
	private fun placeSlider() {
		val v = Store.sliderVertical(this)
		(slider.parent as? ViewGroup)?.removeView(slider)
		slider.vertical = v
		slider.visibility = View.VISIBLE
		slider.translationX = 0f
		if (v) {
			root.addView(slider, root.indexOfChild(topWrap), FrameLayout.LayoutParams(Ui.dp(this, 140f), Ui.MATCH, Gravity.END))
			sliderMargins()
			if (!barsShown) slider.translationX = Ui.dpf(this, 48f)
		} else bottomBar.addView(slider, 1, Ui.lp(Ui.MATCH, Ui.dp(this, sliderRowDp())))
	}

	/** Vertical slider: between the top and bottom bars, beside a docked panel. */
	private fun sliderMargins() {
		val lp = slider.layoutParams as? FrameLayout.LayoutParams ?: return
		slider.visibility = if (!barsShown || panel.visibility == View.VISIBLE && !isWide()) View.INVISIBLE else View.VISIBLE
		val t = topWrap.height + Ui.dp(this, 10f)
		var b = bottomBar.height + Ui.dp(this, 10f)
		if (notesOpen() && notePlace == Store.PLACE_BOTTOM) b += noteBox.layoutParams.height
		val rm = when { notesOpen() && notePlace == Store.PLACE_RIGHT -> noteBox.layoutParams.width; panel.visibility == View.VISIBLE -> panelOccupiedWidth(); else -> 0 }
		if (lp.topMargin != t || lp.bottomMargin != b || lp.rightMargin != rm) { lp.topMargin = t; lp.bottomMargin = b; lp.rightMargin = rm; slider.layoutParams = lp }
	}

	private fun applyColourToBars() {
		// Status/navigation bars follow a Night/Black *page*; otherwise they follow the
		// app theme's ground. Dark icons only on a light bar.
		val night = colourOf(cur) >= Store.NIGHT
		val c = if (night) 0xFF1A1917.toInt() else Ui.GROUND
		window.statusBarColor = c
		window.navigationBarColor = c
		if (android.os.Build.VERSION.SDK_INT >= 23) {
			@Suppress("DEPRECATION")
			window.decorView.systemUiVisibility = if (!night && !Ui.isDark(this)) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
		}
	}

	/* ---------- the side panel ---------- */

	/** Wide screens (the Fire in landscape) keep the panel beside the pages instead of over them. */
	private fun isWide() = if (fresh()) !Ui.portrait(this) && resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 600f
		else resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 900f

	/** New layout: a bottom sheet when upright, a full-height panel at the side when sideways. */
	private fun placePanel() {
		val sheet = fresh() && Ui.portrait(this)
		val lp = panel.layoutParams as FrameLayout.LayoutParams
		lp.width = panelWidth()
		// Search fills the screen: a fixed-height bottom sheet pushed the typing box off the top
		// once the keyboard shrank the window.
		val tall = if (sheetFull) 0.92f else 0.56f
		lp.height = if (sheet && panelTab != P_SEARCH && root.height > 0) (root.height * tall).toInt() else Ui.MATCH
		lp.gravity = if (sheet) Gravity.BOTTOM else Gravity.END
		lp.topMargin = 0
		lp.bottomMargin = 0
		panel.layoutParams = lp
		(panel.background as? android.graphics.drawable.GradientDrawable)?.let { bg ->
			val r = Ui.dpf(this, 16f)
			bg.setCornerRadii(if (sheet) floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) else floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r))
		}
	}

	/** Contents, Pages, Notes in the new layout (Search opens from the header); the old order in Classic. */
	private fun orderPanelTabs() {
		val order = if (fresh()) intArrayOf(P_CONTENTS, P_PAGES, P_NOTES, P_SEARCH) else intArrayOf(P_CONTENTS, P_NOTES, P_PAGES, P_SEARCH)
		for (t in panelTabs) panelTabRow.removeView(t)
		for ((k, i) in order.withIndex()) panelTabRow.addView(panelTabs[i], k)
		panelTabs[P_SEARCH].visibility = if (!fresh() || panelTab == P_SEARCH) View.VISIBLE else View.GONE
	}

	/** Header and tab row for the layout in use and the way the device is held. */
	private fun applyLayoutStyle() {
		if (!::countBtn.isInitialized) return
		val new = fresh()
		applySlimBars()
		layoutBtn.visibility = if (new) View.GONE else View.VISIBLE
		viewBtn.visibility = if (new) View.VISIBLE else View.GONE
		val counted = new && Ui.uprightPhone(this)
		tabBar.visibility = if (counted) View.GONE else View.VISIBLE
		countBtn.visibility = if (counted && docs.size > 1) View.VISIBLE else View.GONE
		countBtn.text = docs.size.toString()
		countBtn.contentDescription = docs.size.toString() + " PDFs open"
		if (!new) matchBar.visibility = View.GONE
	}

	/** New layout on a sideways phone: shorter header, tab row, slider and lower bar. */
	private fun slim() = fresh() && Ui.flatPhone(this)

	private fun penBarFloats() = fresh() && !Ui.uprightPhone(this) && noteDoc == null && (penFamily(tool) || tool == Tool.HIGHLIGHTER)

	private fun applySlimBars() {
		val c = this
		val slim = slim()
		bookTop.minimumHeight = Ui.dp(c, if (slim) 40f else 54f)
		for (i in 0 until bookTop.childCount) {
			val v = bookTop.getChildAt(i)
			if (v is ImageView || v === viewBtn) { v.layoutParams.height = Ui.dp(c, if (slim) 38f else 44f); v.requestLayout() }
		}
		(titleView.parent as View).setPadding(Ui.dp(c, 6f), Ui.dp(c, if (slim) 1f else 6f), Ui.dp(c, 6f), Ui.dp(c, if (slim) 1f else 6f))
		subView.setPadding(0, Ui.dp(c, if (slim) 0f else 3f), 0, 0)
		tabScroll0()?.let { t -> for (i in 0 until t.childCount) { val v = t.getChildAt(i); v.layoutParams.height = Ui.dp(c, if (slim) 32f else 40f); v.requestLayout() } }
		if (!slider.vertical) slider.layoutParams?.let { it.height = Ui.dp(c, if (slim) 30f else sliderRowDp()); slider.requestLayout() }
		panelTabRow0()?.minimumHeight = Ui.dp(c, if (slim) 40f else 52f)
	}

	private fun tabScroll0(): ViewGroup? = if (::tabBar.isInitialized) tabBar as? ViewGroup else null
	private fun panelTabRow0(): View? = if (::panelTabRow.isInitialized) panelTabRow else null

	/** The open PDFs, for an upright phone where there is no tab row. */
	private fun openPdfList() {
		val c = this
		var dlg: Dialog? = null
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		for (d in docs.toList()) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			row.addView(Ui.text(c, (if (d.unsaved) "● " else "") + d.title, 15f, if (d === cur) Ui.ACCENT else Ui.INK).apply {
				setSingleLine(); ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
				minHeight = Ui.dp(c, 48f); isClickable = true
				setOnClickListener { dlg?.dismiss(); activate(d) }
			}, Ui.lp(0, Ui.WRAP, 1f))
			row.addView(Ui.icon(c, R.drawable.ic_close_s) { dlg?.dismiss(); closeTab(d) }.apply { contentDescription = "Close " + d.title })
			box.addView(row)
		}
		box.addView(Ui.line(c))
		box.addView(Sheets.row(c, R.drawable.ic_plus, "Open another PDF") { dlg?.dismiss(); plusMenu(countBtn) })
		dlg = Sheets.corner(this, "Open PDFs", ScrollView(c).apply { addView(box) })
	}

	private fun showMatch(i: Int) {
		val d = cur ?: return
		if (d.hits.isEmpty()) { matchBar.visibility = View.GONE; return }
		matchIndex = (i % d.hits.size + d.hits.size) % d.hits.size
		val h = d.hits[matchIndex]
		pages.showHit(h.page, h.quads)
		matchLabel.text = "Match " + (matchIndex + 1) + " of " + d.hits.size + " · page " + (h.page + 1)
		matchBar.visibility = View.VISIBLE
		showBars(true)
	}

	/**
	 * The same button opens and closes: tapping it while its own tab is showing closes the panel;
	 * tapping it while another tab is showing switches to its tab.
	 */
	private fun togglePanel(t: Int) {
		val mine = if (t == P_SEARCH) panelTab == P_SEARCH else panelTab != P_SEARCH
		if (panel.visibility == View.VISIBLE && mine) closePanel() else openPanel(t)
	}

	private fun openPanel(t: Int) {
		if (cur?.opened != true) return
		// The panel stays in front of the notebook: docked panes (right or
		// below) are never hidden by it — it overlays them temporarily.
		panel.visibility = View.VISIBLE
		panel.bringToFront()
		sheetFull = false
		panelTab = t
		placePanel()
		// Decisively in front of the notebook pane (4dp): high elevation AND
		// translationZ (Z = elevation + translationZ), set on every open —
		// a marginal 6dp-vs-4dp difference did not win on device.
		panel.elevation = Ui.dpf(this, 12f)
		panel.translationZ = Ui.dpf(this, 12f)
		placeNotebookPane()
		showBars(true)
		showPanelTab(t)
	}

	private fun closePanel() {
		panel.visibility = View.GONE
		hideKeyboard()
		placeNotebookPane()
	}

	private fun showPanelTab(t: Int) {
		panelTab = t
		if (t != P_SEARCH) lastSideTab = t
		orderPanelTabs()
		placePanel()
		for ((i, v) in panelTabs.withIndex()) {
			v.setTextColor(if (i == t) Ui.ACCENT else Ui.MUTED)
			v.paintFlags = if (i == t) v.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG else v.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
		}
		panelBody.removeAllViews()
		val d = cur ?: return
		if (!d.opened) return
		when (t) {
			P_CONTENTS -> showOutline(d)
			P_NOTES -> showNotes(d)
			P_PAGES -> showPages(d)
			else -> showSearch(d)
		}
	}

	private fun padded(s: String) = Ui.text(this, s, 14f, Ui.MUTED).apply { setPadding(Ui.dp(context, 20f), Ui.dp(context, 20f), Ui.dp(context, 20f), 0) }

	private fun jumpTo(page: Int) {
		pages.goToPage(page)
		// Selecting a chapter/page/note closes the panel in every orientation: in wide
		// (landscape) the panel docks beside the pages for browsing, but navigating
		// from it should reveal the page, not leave the panel covering its share.
		closePanel()
	}

	private fun showOutline(d: Doc) {
		val items = d.outline
		if (items == null) {
			panelBody.addView(padded("Loading contents…"))
			d.engine?.outline { list ->
				d.outline = list
				if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_CONTENTS) showPanelTab(P_CONTENTS)
			}
			return
		}
		if (items.isEmpty()) { panelBody.addView(padded("This PDF has no contents list.")); return }
		val cx = this
		// The chapter you are in: the last entry at or before the current page.
		val here = items.indexOfLast { it.page in 0..pages.page }
		fun hasKids(i: Int) = i + 1 < items.size && items[i + 1].depth > items[i].depth
		// At first only chapters show, plus the way down to where you are; ▸ opens the parts of a chapter.
		if (!d.openSet) {
			d.openSet = true
			if (here >= 0) { var dep = items[here].depth; for (k in here downTo 0) if (items[k].depth < dep) { d.open.add(k); dep = items[k].depth } }
		}
		val vis = ArrayList<Int>()
		fun rebuild() {
			vis.clear()
			var hide = -1
			for (i in items.indices) {
				val dp = items[i].depth
				if (hide >= 0 && dp > hide) continue
				hide = -1
				vis.add(i)
				if (hasKids(i) && i !in d.open) hide = dp
			}
		}
		rebuild()
		val lv = ListView(cx).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = vis.size
			override fun getItem(p: Int) = vis[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val i = vis[p]
				val it = items[i]
				val row = (cv as? LinearLayout) ?: LinearLayout(cx).apply {
					orientation = LinearLayout.HORIZONTAL
					gravity = Gravity.CENTER_VERTICAL
					minimumHeight = Ui.dp(cx, 44f)
					addView(ImageView(cx).apply { scaleType = ImageView.ScaleType.CENTER; background = Ui.ripple(null, Ui.dpf(cx, 16f)) }, LinearLayout.LayoutParams(Ui.dp(cx, 32f), Ui.dp(cx, 32f)).apply { rightMargin = Ui.dp(cx, 4f) })
					addView(Ui.text(cx, "", 14.5f), Ui.lp(0, Ui.WRAP, 1f))
					addView(Ui.text(cx, "", 12.5f, Ui.MUTED))
				}
				val chev = row.getChildAt(0) as ImageView
				if (hasKids(i)) {
					chev.setImageResource(if (i in d.open) R.drawable.ic_chev_d else R.drawable.ic_chev_r)
					chev.visibility = View.VISIBLE
					chev.setOnClickListener { if (!d.open.remove(i)) d.open.add(i); rebuild(); notifyDataSetChanged() }
				} else { chev.setImageDrawable(null); chev.visibility = View.INVISIBLE; chev.setOnClickListener(null) }
				val t = row.getChildAt(1) as TextView
				t.text = it.title
				t.typeface = if (it.depth == 0) Ui.SANS_MEDIUM else Ui.SANS
				t.setTextColor(if (i == here) Ui.ACCENT else Ui.INK)
				row.setBackgroundColor(if (i == here) Ui.ACCENT_SOFT else Color.TRANSPARENT)
				(row.getChildAt(2) as TextView).text = if (it.page >= 0) (it.page + 1).toString() else ""
				row.setPadding(Ui.dp(cx, 8f + 16f * minOf(it.depth, 5)), Ui.dp(cx, 6f), Ui.dp(cx, 20f), Ui.dp(cx, 6f))
				return row
			}
		}
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val i = vis[p]
			val it = items[i]
			if (it.page >= 0) jumpTo(it.page)
			else if (hasKids(i)) { if (!d.open.remove(i)) d.open.add(i); rebuild(); ad.notifyDataSetChanged() }
		}
		lv.setOnItemLongClickListener { v, _, p, _ ->
			chapterMenu(v, d, vis[p])
			true
		}
		val box = LinearLayout(cx).apply { orientation = LinearLayout.VERTICAL }
		box.addView(Ui.text(cx, "Long-press a chapter to select its pages in Pages, then extract them there.", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(cx, 20f), Ui.dp(cx, 12f), Ui.dp(cx, 20f), Ui.dp(cx, 4f)) })
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		val pos = vis.indexOf(here)
		if (pos > 3) lv.setSelection(pos - 3)
	}

	/* ----- Notes ----- */

	private fun noteMatches(it: PdfEngine.NoteItem): Boolean {
		val a = it.annot
		return when (notesFilter) {
			0 -> true
			in 1..4 -> sameColour(a.color, colours[notesFilter - 1])
			5 -> a.isNote || (a.isMarkup && a.contents.isNotBlank()) || (a.obj?.isText == true)
			6 -> a.isMarkup
			7 -> a.isInk || a.isShape
			8 -> a.pics > 0 || a.isPicture
			9 -> a.isAttachment
			in 100..199 -> a.obj?.tag == tagList.getOrNull(notesFilter - 100)?.name
			else -> true
		}
	}

	private fun kindLabel(a: PdfEngine.Annot) = when {
		a.isAttachment -> "File: " + a.fileName
		a.isPicture -> "Picture"
		a.obj?.kind == Obj.STAMP -> "Stamp: " + (a.obj?.label ?: "")
		a.obj?.kind == Obj.TEXTBOX -> "Text box"
		a.obj?.kind == Obj.TYPEWRITER -> "Typewriter"
		a.isShape -> "Shape"
		a.type == PDFAnnotation.TYPE_STRIKE_OUT -> "Strike-out"
		a.type == PDFAnnotation.TYPE_SQUIGGLY -> "Squiggly"
		a.isNote -> "Note"
		a.isInk -> "Pen"
		a.type == PDFAnnotation.TYPE_UNDERLINE -> "Underline"
		a.type == PDFAnnotation.TYPE_HIGHLIGHT -> "Highlight"
		else -> "Mark"
	}

	private fun showNotes(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Filters.
		val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 6f)) }
		val names = Store.colourNames(c)
		fun chip(label: String?, colour: Int?, idx: Int): View = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			val on = notesFilter == idx
			background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 5f), Ui.dp(c, 10f), Ui.dp(c, 5f))
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 6f)) }, LinearLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f)).apply { if (!label.isNullOrEmpty()) rightMargin = Ui.dp(c, 6f) })
			if (!label.isNullOrEmpty()) addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { notesFilter = idx; showPanelTab(P_NOTES) }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
		chips.addView(chip("All", null, 0))
		for (i in 0..3) chips.addView(chip(names[i], colours[i], i + 1))
		chips.addView(chip("With notes", null, 5))
		chips.addView(chip("Highlights", null, 6))
		chips.addView(chip("Pen & shapes", null, 7))
		chips.addView(chip("Pictures", null, 8))
		chips.addView(chip("Files", null, 9))
		// Labels used in this PDF.
		tagList = Store.tags(c)
		val used = d.notes?.mapNotNull { it.annot.obj?.tag?.takeIf { t -> t.isNotEmpty() } }?.toSet() ?: emptySet()
		for ((k, tg) in tagList.withIndex()) if (tg.name in used || notesFilter == 100 + k) chips.addView(chip(tg.name, tg.colour, 100 + k))
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(chips) })
		// Actions.
		val acts = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 8f), 0) }
		val status = Ui.text(c, "", 12.5f, Ui.MUTED)
		notesStatus = status
		acts.addView(status, Ui.lp(0, Ui.WRAP, 1f))
		acts.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 40f) { copy(notesText(d)) })
		acts.addView(Ui.icon(c, R.drawable.ic_share, Ui.INK, 40f) { Images.shareText(this, notesText(d), d.title) })
		box.addView(acts)
		box.addView(Ui.line(c))
		// List: "CHAPTER · PAGE n" headers and notes.
		val rows = ArrayList<Any>()
		if (d.outline == null) d.engine?.outline { l -> d.outline = l; if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES) }
		fun rebuild() {
			rows.clear()
			val list = d.notes ?: emptyList<PdfEngine.NoteItem>()
			var lastPage = -1
			for (it in list) if (noteMatches(it)) {
				if (it.page != lastPage) { rows.add(it.page); lastPage = it.page }
				rows.add(it)
			}
			val shown = rows.count { it is PdfEngine.NoteItem }
			status.text = when {
				!d.notesDone -> "Loading notes… $shown"
				list.isEmpty() -> "No notes yet. Highlight text or add a note."
				else -> "$shown of " + list.size
			}
		}
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = rows.size
			override fun getItem(p: Int) = rows[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getViewTypeCount() = 2
			override fun getItemViewType(p: Int) = if (rows[p] is Int) 0 else 1
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val r = rows[p]
				if (r is Int) {
					val tv = (cv as? TextView) ?: Ui.text(c, "", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 14f), Ui.dp(c, 20f), Ui.dp(c, 4f)) }
					val ch = d.outline?.lastOrNull { o -> o.page in 0..r }?.title?.trim()
					tv.text = (if (ch.isNullOrEmpty()) "" else ch.uppercase() + " · ") + "PAGE " + (r + 1)
					return tv
				}
				val it = r as PdfEngine.NoteItem
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.HORIZONTAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), Ui.dp(c, 8f))
					addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 4f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 12f) })
					val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
					col.addView(Ui.text(c, "", 14f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
					col.addView(Ui.text(c, "", 14f, Ui.ACCENT).apply { maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 4f), 0, 0) })
					addView(col, Ui.lp(0, Ui.WRAP, 1f))
				}
				row.getChildAt(0).background = Ui.round(it.annot.color, Ui.dpf(c, 2f))
				val col = row.getChildAt(1) as LinearLayout
				val q = col.getChildAt(0) as TextView
				val note = col.getChildAt(1) as TextView
				val a = it.annot
				if (it.quote.isNotEmpty()) { q.text = "“" + it.quote + "”"; q.setTypeface(Ui.SERIF, Typeface.ITALIC); q.setTextColor(Ui.INK) }
				else { q.text = kindLabel(a); q.typeface = Ui.SANS_MEDIUM; q.setTextColor(Ui.MUTED) }
				val nt = a.text
				note.text = nt
				note.visibility = if (nt.isBlank() || (it.quote.isEmpty() && a.isInk)) View.GONE else View.VISIBLE
				return row
			}
		}
		notesAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val r = rows[p]
			if (r is Int) jumpTo(r)
			else if (r is PdfEngine.NoteItem) { jumpTo(r.page); pages.selectAnnotById(r.page, r.annot.id) }
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.notes == null) {
			d.notes = ArrayList()
			d.notesDone = false
			d.notesToken?.stopped = true
			d.notesToken = d.engine?.allNotes({ _, items ->
				d.notes?.addAll(items)
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			}, {
				d.notesDone = true
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			})
		}
		rebuild()
		ad.notifyDataSetChanged()
	}

	/** All notes as text, for copying or sending (WhatsApp, email…). */
	private fun notesText(d: Doc): String {
		val sb = StringBuilder()
		sb.append("# ").append(d.title).append("\n")
		var last = -1
		for (it in d.notes ?: emptyList<PdfEngine.NoteItem>()) {
			if (!noteMatches(it)) continue
			val a = it.annot
			val nt = a.text.trim()
			if (it.quote.isEmpty() && nt.isEmpty()) continue
			if (it.page != last) {
				val ch = d.outline?.lastOrNull { o -> o.page in 0..it.page }?.title?.trim()
				sb.append("\n## ").append(if (ch.isNullOrEmpty()) "" else "$ch · ").append("Page ").append(it.page + 1).append("\n"); last = it.page
			}
			if (it.quote.isNotEmpty()) sb.append("> ").append(it.quote.replace("\n", " ")).append("\n")
			if (nt.isNotEmpty()) sb.append(if (it.quote.isNotEmpty()) "  " else "- ").append(nt).append("\n")
		}
		return sb.toString()
	}

	/* ----- Pages ----- */

	/**
	 * The Pages panel: thumbnails to jump around, plus a copy-out editor.
	 * In select mode, taps tick pages (range and current-chapter presets included)
	 * and the action row offers Extract / Copy / Notebook.
	 * Nothing here writes to a book; on a notebook, Delete/Paste/Drag rewrite the notebook file only.
	 */
	private fun showPages(d: Doc) {
		val e = d.engine ?: return
		val c = this
		val n = e.pageCount
		if (pagesSelUri != d.uri) { pageSelection.clear(); pagesSelecting = false; pagesSelUri = d.uri }
		pageSelection.removeAll { it < 0 || it >= n }
		if (pagesOrderUri != d.uri || pagesOrder.size != n) { pagesOrder.clear(); for (i in 0 until n) pagesOrder.add(i); pagesOrderUri = d.uri }
		val isNotebookDoc = d === noteDoc || d.notebookId != null || d.notebookTabId != null
		val thumbW = Ui.dp(c, 96f)
		val previewView = if (d === noteDoc) notePages else mainPages
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }

		// Header: one merged selection toolbar — Browse|Select segment + count pill,
		// and (in Select mode) a labelled From→To strip with a single apply path.
		val headCount = Ui.text(c, "", 12.5f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			background = Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 12f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			visibility = View.GONE
		}
		val head = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 4f))
		}
		val seg = Sheets.segment(c, arrayOf("Browse", "Select"), if (pagesSelecting) 1 else 0) { i ->
			pagesSelecting = i == 1
			if (!pagesSelecting) pageSelection.clear()
			showPanelTab(P_PAGES)
		}
		head.addView(seg, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { rightMargin = Ui.dp(c, 8f) })
		head.addView(headCount)
		val hint = if (isNotebookDoc) "Notebook pages: tick to extract, delete or paste; long-press a tile and drag to reorder. The book it belongs to stays untouched."
			else "Original PDF stays untouched — actions copy pages out. Long-press a tile for one page; long-press a chapter in Contents to select its pages here."
		// New layout: the hint sits behind "?" so the page pictures get the room.
		if (fresh()) head.addView(Ui.text(c, "?", 15f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; isClickable = true; contentDescription = "About the Pages panel"
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 16f))
			setOnClickListener { AlertDialog.Builder(c, Ui.dialogStyle(c)).setMessage(hint).setPositiveButton("OK", null).show() }
		}, LinearLayout.LayoutParams(Ui.dp(c, 32f), Ui.dp(c, 32f)).apply { leftMargin = Ui.dp(c, 8f) })
		box.addView(head)
		// Sideways phone: the options scroll in a short area of their own so the page pictures stay visible.
		val opts = if (!slim()) box else LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }.also { inner ->
			box.addView(object : ScrollView(c) {
				override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(Ui.dp(context, 104f), View.MeasureSpec.AT_MOST))
			}.apply { isVerticalFadingEdgeEnabled = true; addView(inner) }, Ui.lp(Ui.MATCH, Ui.WRAP))
		}
		/** A button that shares its row equally, so nothing needs swiping sideways. */
		fun fitted(row: LinearLayout, label: String, click: () -> Unit): TextView = Ui.button(c, label, false) { click() }.apply {
			textSize = 13f; setSingleLine(); ellipsize = TextUtils.TruncateAt.END
			minHeight = Ui.dp(c, 40f); setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			row.addView(this, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) })
		}

		fun numBox(v: Int): EditText = EditText(c).apply {
			setText(v.toString())
			inputType = android.text.InputType.TYPE_CLASS_NUMBER
			textSize = 14f
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f))
			background = Ui.round(Ui.CARD, Ui.dpf(c, 8f), Ui.dp(c, 1f), Ui.LINE)
			layoutParams = LinearLayout.LayoutParams(Ui.dp(c, 56f), Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
		/** The one range-apply path (✓ button and keyboard Go): 1-based display positions → actual pages. */
		fun applyRange(a1: Int, b1: Int) {
			var a = a1.coerceIn(1, n); var b = b1.coerceIn(1, n)
			if (b < a) { val t = a; a = b; b = t }
			pageSelection.clear()
			for (p in a - 1..b - 1) pageSelection.add(pagesOrder.getOrElse(p) { p })
			pagesSelecting = true
			pagesGridAdapter?.notifyDataSetChanged()
			pagesHeadRefresh?.invoke()
		}
		if (pagesSelecting) {
			val rangeFrom = numBox(pages.page + 1)
			val rangeTo = numBox(minOf(n, pages.page + 4))
			fun applyTyped() = applyRange(rangeFrom.text.toString().toIntOrNull() ?: 1, rangeTo.text.toString().toIntOrNull() ?: 1)
			listOf(rangeFrom, rangeTo).forEach { et -> et.setOnEditorActionListener { _, _, _ -> applyTyped(); true } }
			fun cap(s: String) = Ui.text(c, s, 10.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 2f), 0) }
			val strip = LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 2f), Ui.dp(c, 12f), Ui.dp(c, 2f))
			}
			strip.addView(cap("From")); strip.addView(rangeFrom)
			strip.addView(Ui.text(c, "→", 13f, Ui.MUTED))
			strip.addView(cap("To")); strip.addView(rangeTo)
			strip.addView(Ui.button(c, "✓", true) { applyTyped() }.apply { contentDescription = "Apply range" })
			strip.addView(Ui.button(c, "Clear", false) {
				pageSelection.clear()
				pagesGridAdapter?.notifyDataSetChanged()
				pagesHeadRefresh?.invoke()
			}.apply { contentDescription = "Clear selection" })
			opts.addView(strip)
		}

		// Chapter shortcut (from the contents outline), loaded like the Notes tab loads it.
		if (d.outline == null) {
			e.outline { list ->
				d.outline = list
				if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES)
			}
		}
		val chapter = chapterRangeOf(d, n)
		if (chapter != null) {
			val (title, first, last) = chapter
			val pagesOfChapter = (first..last).toList()
			// Title on its own line, actions on a scrollable row under it: on a
			// phone-width panel one shared row would squeeze the chapter name away.
			val chBox = LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 4f), Ui.dp(c, 12f), Ui.dp(c, 2f))
			}
			chBox.addView(Ui.text(c, title + " · pp. " + (first + 1) + "–" + (last + 1), 12.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
			// Compact (phone sheet): buttons stack full-width so "Extract chapter…" can never clip off the panel edge.
			val compactPanel = !fresh() && resources.displayMetrics.widthPixels < Ui.dp(c, 480f)
			val chBtns = LinearLayout(c).apply { orientation = if (compactPanel) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 4f), 0, 0) }
			fun chAct(label: String, click: () -> Unit) {
				if (fresh()) { fitted(chBtns, label, click); return }
				chBtns.addView(Ui.button(c, label, false) { click() }.apply {
					setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
					layoutParams = if (compactPanel) LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) }
					else LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
				})
			}
			// Preset only: selects the CURRENT chapter (range above). Extracting any chapter is the picker below.
			chAct(if (fresh()) "Chapter" else "◎ Select current chapter") {
				pageSelection.clear(); pageSelection.addAll(pagesOfChapter)
				if (!pagesSelecting) { pagesSelecting = true; showPanelTab(P_PAGES) }
				else { pagesGridAdapter?.notifyDataSetChanged(); pagesHeadRefresh?.invoke() }
			}
			chAct(if (fresh()) "Extract" else "Extract chapter…") { showChapterPicker(d) }
			chAct(if (fresh()) "Notebook" else "Notebook…") { showPageTargetPopup("notebook", d.uri, pagesOfChapter) }
			if (compactPanel || fresh()) chBox.addView(chBtns, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
			else chBox.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(chBtns) })
			opts.addView(chBox)
		}
		if (!fresh()) box.addView(Ui.text(c, hint, 11.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 12f), Ui.dp(c, 2f), Ui.dp(c, 12f), Ui.dp(c, 6f)) })

		// Action row (rebuilt by refreshHead as the selection/clipboard changes).
		val actions = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(Ui.dp(c, 12f), Ui.dp(c, 4f), Ui.dp(c, 12f), Ui.dp(c, 10f)) }
		if (fresh()) opts.addView(actions)
		else box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; addView(actions) })

		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 104f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 12f)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f))
			clipToPadding = false
			selector = Ui.ripple(null)
		}
		val asked = HashSet<Int>()
		val ad = object : BaseAdapter() {
			override fun getCount() = pagesOrder.size
			override fun getItem(p: Int) = pagesOrder[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val cell = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					gravity = Gravity.CENTER_HORIZONTAL
					val f = FrameLayout(c)
					f.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
					f.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 5f), Ui.dp(c, 2f), Color.WHITE) },
						FrameLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 4f), Ui.dp(c, 4f), 0) })
					f.addView(TextView(c).apply {
						text = "✓"; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
						background = Ui.round(Ui.ACCENT_FILL, Ui.dpf(c, 12f)); visibility = View.GONE
					}, FrameLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f), Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(c, 5f), Ui.dp(c, 5f), 0, 0) })
					addView(f, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 128f)))
					addView(Ui.text(c, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, 0) })
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
				}
				val page = pagesOrder[p]
				cell.translationX = 0f; cell.translationY = 0f; cell.elevation = 0f
				val f = cell.getChildAt(0) as FrameLayout
				val img = f.getChildAt(0) as ImageView
				val here = page == pages.page
				val sel = pageSelection.contains(page)
				f.background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), Ui.dp(c, if (sel || here) 2f else 1f), if (sel || here) Ui.ACCENT else Ui.LINE)
				f.getChildAt(1).visibility = if (page < d.noteCounts.size && d.noteCounts[page] > 0) View.VISIBLE else View.GONE
				val chk = f.getChildAt(2) as TextView
				chk.visibility = if (pagesSelecting) View.VISIBLE else View.GONE
				chk.text = if (sel) "✓" else ""
				val lbl = cell.getChildAt(1) as TextView
				lbl.text = (p + 1).toString()
				lbl.setTextColor(if (here || sel) Ui.ACCENT else Ui.MUTED)
				img.tag = page
				val bm = d.pageThumbs.get(page) ?: previewView.copyPreview(page, thumbW)?.also { d.pageThumbs.put(page, it) }
				img.setImageBitmap(bm)
				if (bm == null && asked.add(page)) {
					val revision = d.thumbRevision
					e.post(e.RenderJob(page, thumbW, null, PdfEngine.P_PREFETCH) { _, b ->
						asked.remove(page)
						if (b == null) return@RenderJob
						if (d.engine !== e || revision != d.thumbRevision) { b.recycle(); return@RenderJob }
						d.pageThumbs.put(page, b)
						if (img.tag == page) img.setImageBitmap(b)
					})
				}
				return cell
			}
		}
		grid.adapter = ad
		pagesGridAdapter = ad
		fun refreshHead() {
			val nc = pageSelection.size
			headCount.text = if (nc > 0) nc.toString() + " selected" else ""
			headCount.visibility = if (nc > 0) View.VISIBLE else View.GONE
			actions.removeAllViews()
			fun act(label: String, click: () -> Unit) {
				if (fresh()) { fitted(actions, label.removeSuffix("…"), click); return }
				actions.addView(Ui.button(c, label, false) { click() }.apply {
					setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
					layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
				})
			}
			if (pageSelection.isNotEmpty()) {
				val sel = ArrayList(pageSelection)
				act("Extract…") { launchPageExport(d.uri, sel) }
				act("Copy") { copyPages(d.uri, sel) }
				act("Notebook…") { showPageTargetPopup("notebook", d.uri, sel) }
				if (isNotebookDoc && fresh()) fitted(actions, "Delete") { deleteSelectedPages(d) }.setTextColor(0xFFC0392B.toInt())
				else if (isNotebookDoc) actions.addView(Ui.button(c, "Delete…", false) { deleteSelectedPages(d) }.apply {
					setTextColor(0xFFC0392B.toInt())
					setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
					layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
				})
			}
			pageClipboard?.let { clip ->
				if (isNotebookDoc) act("Paste…") { pasteIntoNotebookFromPages(d, clip) }
				else act("Paste…") { showPageTargetPopup("paste", clip.uri, clip.pages) }
			}
		}
		pagesHeadRefresh = { refreshHead() }
		grid.setOnItemClickListener { _, _, p, _ ->
			val page = pagesOrder[p]
			if (pagesSelecting) {
				val i = pageSelection.indexOf(page)
				if (i >= 0) pageSelection.removeAt(i) else pageSelection.add(page)
				ad.notifyDataSetChanged()
				refreshHead()
			} else jumpTo(page)
		}
		// Notebook drag-reorder: long-press a tile, drag it, drop rebuilds the notebook file in the new order.
		var dragPos = -1; var dragTarget = -1; var dragX0 = 0f; var dragY0 = 0f; var downX = 0f; var downY = 0f; var dragView: View? = null
		fun endDrag(commit: Boolean) {
			val from = dragPos; val to = dragTarget
			dragView?.translationX = 0f; dragView?.translationY = 0f; dragView?.elevation = 0f
			dragView = null; dragPos = -1; dragTarget = -1
			ad.notifyDataSetChanged()
			if (!commit || from < 0 || to < 0 || to == from) return
			val nb = notebookRecordFor(d) ?: return
			val newOrder = pagesOrder.toMutableList().apply { val pg = removeAt(from); add(to, pg) }
			mutateNotebook(nb, { f -> PageOps.rebuild(applicationContext, f, listOf(Uri.fromFile(f) to newOrder)) }, {
				toast("Pages reordered")
				val remapped = pageSelection.map { newOrder.indexOf(it) }.filter { it >= 0 }
				pageSelection.clear(); pageSelection.addAll(remapped)
				pagesOrder.clear(); for (i in newOrder.indices) pagesOrder.add(i)
				d.thumbRevision++; d.outline = null; d.notes = null; d.noteCounts = IntArray(0)
				if (panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES) else pagesHeadRefresh?.invoke()
			})
		}
		grid.setOnTouchListener { _, ev ->
			when (ev.actionMasked) {
				MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y }
				MotionEvent.ACTION_MOVE -> if (dragPos >= 0) {
					dragView?.translationX = ev.x - dragX0
					dragView?.translationY = ev.y - dragY0
					val tp = grid.pointToPosition(ev.x.toInt(), ev.y.toInt())
					if (tp != android.widget.AdapterView.INVALID_POSITION) dragTarget = tp.coerceIn(0, pagesOrder.size - 1)
					return@setOnTouchListener true
				}
				MotionEvent.ACTION_UP -> if (dragPos >= 0) { endDrag(true); return@setOnTouchListener true }
				MotionEvent.ACTION_CANCEL -> if (dragPos >= 0) { endDrag(false); return@setOnTouchListener true }
			}
			false
		}
		grid.setOnItemLongClickListener { v, _, p, _ ->
			if (isNotebookDoc) {
				dragPos = p; dragTarget = p; dragX0 = downX; dragY0 = downY; dragView = v
				v.elevation = Ui.dpf(c, 8f)
				true
			} else { pageMenu(v, d, pagesOrder[p]); true }
		}
		box.addView(grid, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		refreshHead()
		grid.setSelection(maxOf(0, pages.page - 3))
	}

	/**
	 * The page range of outline entry [idx], as (title, first, last) 0-based pages:
	 * from its page to just before the next entry at its depth or shallower.
	 * An entry without a page of its own (a part heading) starts at its first
	 * sub-entry that has one. Null when no page can be found for it.
	 */
	private fun chapterRangeAt(items: List<PdfEngine.OItem>, idx: Int, n: Int): Triple<String, Int, Int>? {
		val entry = items.getOrNull(idx) ?: return null
		var startIdx = idx
		if (entry.page < 0) {
			startIdx = (idx + 1 until items.size).firstOrNull { items[it].page >= 0 && items[it].depth > entry.depth } ?: return null
		}
		val first = items[startIdx].page
		var end = n - 1
		for (j in idx + 1 until items.size) {
			val o = items[j]
			if (o.depth <= entry.depth) { if (o.page >= 0) end = o.page - 1; break }
		}
		return Triple(entry.title.trim(), first, end.coerceIn(first, n - 1))
	}

	/**
	 * The chapter the current page is in, as (title, first, last) 0-based pages.
	 * Before the first listed page it falls back to the first chapter — the
	 * shallowest entry that has a range (a heading without a page of its own
	 * still counts, via its first sub-entry) — so the Pages panel's chapter
	 * row is there from the first page on, naming a chapter, not a sub-section.
	 */
	private fun chapterRangeOf(d: Doc, n: Int): Triple<String, Int, Int>? {
		val items = d.outline ?: return null
		var here = items.indexOfLast { it.page in 0..pages.page }
		if (here < 0) {
			here = items.indices.filter { chapterRangeAt(items, it, n) != null }
				.minWithOrNull(compareBy({ items[it].depth }, { it })) ?: return null
		}
		return chapterRangeAt(items, here, n)
	}

	/**
	 * Chapter prompt from Contents (long-press a chapter): extraction lives in
	 * Pages, so this only hands the chapter's pages to the Pages selection.
	 */
	private fun chapterMenu(anchor: View, d: Doc, idx: Int) {
		val items = d.outline ?: return
		val n = d.engine?.pageCount ?: return
		val range = chapterRangeAt(items, idx, n)
		if (range == null) { toast("This entry has no pages listed"); return }
		val (title, first, last) = range
		val pagesOfChapter = (first..last).toList()
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 0, 0, title.ifBlank { "Chapter" } + " · pp. " + (first + 1) + "–" + (last + 1)).isEnabled = false
		m.menu.add(0, 1, 0, "Select chapter pages in Pages")
		m.setOnMenuItemClickListener {
			pageSelection.clear(); pageSelection.addAll(pagesOfChapter)
			pagesSelecting = true; pagesSelUri = d.uri
			openPanel(P_PAGES)
			true
		}
		m.show()
	}

	/**
	 * "Extract chapter" from Pages: opens the contents in a window so the
	 * chapter is picked there first, then its pages are extracted.
	 */
	private fun showChapterPicker(d: Doc) {
		val c = this
		val e = d.engine ?: return
		val n = e.pageCount
		fun show(items: List<PdfEngine.OItem>) {
			val rows = items.indices.mapNotNull { i -> chapterRangeAt(items, i, n)?.let { r -> Triple(items[i], r, (r.second..r.third).toList()) } }
			if (rows.isEmpty()) { toast("This PDF has no contents list."); return }
			val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
			lv.adapter = object : BaseAdapter() {
				override fun getCount() = rows.size
				override fun getItem(p: Int) = rows[p]
				override fun getItemId(p: Int) = p.toLong()
				override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
					val (it, r) = rows[p]
					return LinearLayout(c).apply {
						orientation = LinearLayout.VERTICAL
						minimumHeight = Ui.dp(c, 48f)
						setPadding(Ui.dp(c, 12f + 16f * minOf(it.depth, 5)), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
						addView(Ui.text(c, it.title.ifBlank { "Chapter" }, 14.5f, Ui.INK, if (it.depth == 0) Ui.SANS_MEDIUM else Ui.SANS))
						addView(Ui.text(c, "pp. " + (r.second + 1) + "–" + (r.third + 1), 12f, Ui.MUTED))
					}
				}
			}
			val dlg = AlertDialog.Builder(c, Ui.dialogStyle(c))
				.setTitle("Extract chapter")
				.setView(lv)
				.setNegativeButton("Cancel", null)
				.create()
			lv.setOnItemClickListener { _, _, p, _ ->
				dlg.dismiss()
				launchPageExport(d.uri, rows[p].third)
			}
			dlg.show()
		}
		val items = d.outline
		if (items == null) {
			toast("Loading contents…")
			e.outline { list ->
				d.outline = list
				if (cur === d) show(list)
			}
			return
		}
		show(items)
	}

	/** One page's actions (long-press a tile): extract, copy, or send whole to a notebook. */
	private fun pageMenu(anchor: View, d: Doc, page: Int) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Extract this page…")
		m.menu.add(0, 2, 0, "Copy page")
		m.menu.add(0, 3, 0, "To notebook…")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> launchPageExport(d.uri, listOf(page))
				2 -> copyPages(d.uri, listOf(page))
				3 -> showPageTargetPopup("notebook", d.uri, listOf(page))
			}
			true
		}
		m.show()
	}

	private fun nameOfUri(u: Uri): String =
		docs.firstOrNull { it.uri == u }?.book?.name
			?: noteDoc?.takeIf { it.uri == u }?.book?.name
			?: Store.findByUri(this, u.toString())?.name
			?: Files.meta(this, u).name

	private fun bookForUri(u: Uri): Book? =
		docs.firstOrNull { it.uri == u }?.book ?: noteDoc?.takeIf { it.uri == u }?.book ?: Store.findByUri(this, u.toString())

	/** "pp. 12–15" for a contiguous run, else "pages 12, 14, 15" (1-based, for file names and toasts). */
	private fun pageRangeLabel(pages: List<Int>): String {
		val s = pages.sorted()
		if (s.isEmpty()) return ""
		val contiguous = s.zipWithNext().all { (a, b) -> b == a + 1 }
		return if (s.size > 1 && contiguous) "pp. " + (s.first() + 1) + "–" + (s.last() + 1)
		else "pages " + s.joinToString(", ") { (it + 1).toString() }
	}

	/** Copies page references to the session clipboard. Nothing is written anywhere. */
	private fun copyPages(src: Uri, pages: List<Int>) {
		pageClipboard = PageClipboard(src, nameOfUri(src), Files.meta(this, src).size, ArrayList(pages))
		pageSelection.clear(); pagesSelecting = false
		toast("Copied " + pages.size + " page" + (if (pages.size == 1) "" else "s") + " — paste into a Notebook")
		if (panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES) else pagesHeadRefresh?.invoke()
	}

	/** Extract: Save-As a brand-new PDF holding copies of [pages] of [src]. The source is never written. */
	private fun launchPageExport(src: Uri, pages: List<Int>) {
		if (pages.isEmpty()) return
		val name = Files.prettyName(nameOfUri(src)) + " (" + pageRangeLabel(pages) + ").pdf"
		pendingPageExport = Pair(src, ArrayList(pages))
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_PAGE_EXPORT) } catch (t: Throwable) { pendingPageExport = null; toast("No app can save files here") }
	}

	/**
	 * Where copied pages may go: a notebook or a brand-new PDF.
	 * There is deliberately no "paste into a book" row — no existing PDF is
	 * ever a paste target, and the source book is untouched by copy-outs.
	 */
	private fun showPageTargetPopup(kind: String, src: Uri, pages: List<Int>) {
		val c = this
		var dlg: AlertDialog? = null
		val fromName = Files.prettyName(nameOfUri(src))
		val title = when (kind) { "notebook" -> "To notebook…"; else -> "Paste pages…" }
		val headIcon = when (kind) { "paste" -> R.drawable.ic_pages; else -> R.drawable.ic_notebook }
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 14f), Ui.dp(c, 18f), Ui.dp(c, 10f))
		}
		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		head.addView(ImageView(c).apply { setImageResource(headIcon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 12f) })
		head.addView(Ui.text(c, title, 17f, Ui.INK, Ui.SERIF))
		head.addView(View(c), Ui.lp(0, 1, 1f))
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.MUTED, 36f) { dlg?.dismiss() })
		card.addView(head)
		card.addView(Ui.text(c, pages.size.toString() + " page" + (if (pages.size == 1) "" else "s") + " · " + pageRangeLabel(pages) + " · from " + fromName + "\nThe original PDF is not changed.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 12f)) })
		val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var rowCount = 0
		fun row(title: String, sub: String, icon: Int, highlight: Boolean = false, click: () -> Unit) {
			rowCount++
			list.addView(LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
				minimumHeight = Ui.dp(c, 54f)
				background = Ui.ripple(if (highlight) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
				isClickable = true
				setOnClickListener { dlg?.dismiss(); click() }
				addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				addView(LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					addView(Ui.text(c, title, 14.5f, Ui.INK, Ui.SANS_MEDIUM))
					addView(Ui.text(c, sub, 12f, if (highlight) Ui.ACCENT else Ui.MUTED))
				}, Ui.lp(0, Ui.WRAP, 1f))
			}, Ui.lp(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		fun nbSub(nb: Store.Notebook): String {
			if (nb.subject) return "Subject notebook · shared"
			val forBook = Files.prettyName(nb.bookKey.substringBeforeLast('|'))
			return if (forBook.isBlank()) "Notebook" else "For " + forBook
		}
		when (kind) {
			"paste" -> {
				row("To notebook…", "Paste into a notebook", R.drawable.ic_notebook) { showPageTargetPopup("notebook", src, pages) }
				row("New PDF…", "Extract the copied pages to a new PDF", R.drawable.ic_doc) { launchPageExport(src, pages) }
			}
			"notebook" -> {
				val origId = Store.findByUri(c, src.toString())?.let { notebookForBook(it)?.id }
				notebookCandidatesFor(src).forEach { nb ->
					row(nb.name, nbSub(nb), if (nb.subject) R.drawable.ic_folder else R.drawable.ic_notebook, nb.id == origId) {
						pastePagesToNotebook(nb, src, pages)
					}
				}
				row("New notebook", "Create one, then add these pages", R.drawable.ic_plus) {
					val b = bookForUri(src)
					if (b == null) { toast("Open that book first to make a notebook for it"); return@row }
					askText("New notebook", "Name", uniqueNotebookName()) { name ->
						createNotebook(b, name, false, "") {
							val t = noteNb
							if (t != null) pastePagesToNotebook(t, src, pages) else toast("Notebook is not open — try again")
						}
					}
				}
			}
		}
		val listHeight = minOf((resources.displayMetrics.heightPixels * 0.66f).toInt(), Ui.dp(c, 58f) * maxOf(1, rowCount) + Ui.dp(c, 12f))
		card.addView(ScrollView(c).apply { addView(list) }, Ui.lp(Ui.MATCH, listHeight))
		card.addView(Ui.text(c, "CLOSE", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.END; minHeight = Ui.dp(c, 40f); setPadding(0, Ui.dp(c, 8f), 0, 0); isClickable = true
			setOnClickListener { dlg?.dismiss() }
		})
		dlg = AlertDialog.Builder(c, Ui.dialogStyle(c)).setView(card).create()
		dlg?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
		dlg?.show()
	}

	/** Notebooks whole pages can go to: the source book's own first, then the pane, then tabs, then the rest. */
	private fun notebookCandidatesFor(src: Uri): List<Store.Notebook> {
		val out = ArrayList<Store.Notebook>(); val seen = HashSet<String>()
		fun add(nb: Store.Notebook?) { if (nb != null && seen.add(nb.id)) out.add(nb) }
		Store.findByUri(this, src.toString())?.let { add(notebookForBook(it)) }
		add(noteNb)
		for (d in docs) if (d.notebookTabId != null) add(Store.notebooks(this).firstOrNull { it.id == d.notebookTabId })
		add(lastOpenedNotebook())
		Store.notebooks(this).sortedBy { it.name.lowercase() }.forEach { add(it) }
		return out
	}

	private fun finishPageAction() {
		pageSelection.clear(); pagesSelecting = false
		if (panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES) else pagesHeadRefresh?.invoke()
	}

	/** The notebook record behind a Pages doc (pane, tab, or the open pane's notebook). */
	private fun notebookRecordFor(d: Doc): Store.Notebook? {
		val id = d.notebookId ?: d.notebookTabId ?: return if (d === noteDoc) noteNb else null
		return Store.notebooks(this).firstOrNull { it.id == id } ?: noteNb?.takeIf { it.id == id }
	}

	/**
	 * Runs a whole-file rewrite of notebook [nb] safely: its pane/tab engine is shut
	 * first, [work] runs on a background thread while the file is closed (the public
	 * copy is queued after), then the notebook reopens and [onDone] runs on the main
	 * thread. Books are never written by [work] callers.
	 */
	private fun mutateNotebook(nb: Store.Notebook, work: (java.io.File) -> Int, onDone: () -> Unit, failMsg: String = "Could not update the notebook") {
		val f = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { toast("Could not locate this notebook: " + (t.message ?: t)); return }
		if (!f.isFile || f.length() <= 0L) { toast("This notebook file is missing or empty"); return }
		fun runClosed(reopen: () -> Unit) {
			Thread {
				val err = try { work(f); Notebooks.queueClosedSnapshot(applicationContext, nb.id); null } catch (t: Throwable) { t.message ?: t.toString() }
				main.post {
					if (err != null) toast(failMsg + ": $err") else reopen()
				}
			}.start()
		}
		val paneDoc = noteDoc?.takeIf { it.notebookId == nb.id && it.opened }
		val tabDoc = tabDocForNotebook(nb)
		when {
			paneDoc != null -> {
				val go = noteNb?.page ?: 0
				shutNotebook { runClosed { showNotebook(nb, null, go); onDone() } }
			}
			tabDoc != null -> {
				saveDoc(tabDoc, force = true, compact = true) { err ->
					if (err != null) { toast(failMsg + ": $err"); return@saveDoc }
					val oe = tabDoc.engine; tabDoc.engine = null; tabDoc.opened = false
					fun reopen() {
						runClosed {
							ensureTabEngine(tabDoc) { ok ->
								if (ok) {
									if (tabDoc.engine?.isPdf == true) rescanNotes(tabDoc)
									if (cur === tabDoc) { showDoc(tabDoc); if (panel.visibility == View.VISIBLE && panelTab == P_PAGES) showPanelTab(P_PAGES) }
									onDone()
								}
							}
						}
					}
					if (oe == null) reopen() else oe.close { reopen() }
				}
			}
			else -> runClosed { onDone() }
		}
	}

	/**
	 * Grafts copies of [pages] of [src] into notebook [nb] — appended at the end, or
	 * spliced after page [insertAfter] when given. The notebook file is only touched
	 * while closed (see [mutateNotebook]); the source PDF is never written.
	 */
	private fun pastePagesToNotebook(nb: Store.Notebook, src: Uri, pages: List<Int>, insertAfter: Int? = null) {
		toast("Adding pages to " + nb.name + "…")
		mutateNotebook(nb, { f ->
			if (insertAfter == null) {
				Notebooks.appendSourcePages(applicationContext, nb.id, src, pages); 0
			} else {
				val count = PageOps.pageCountOf(f)
				val at = insertAfter.coerceIn(-1, count - 1)
				val nbUri = Uri.fromFile(f)
				val segs = ArrayList<Pair<Uri, List<Int>>>()
				if (at >= 0) segs.add(nbUri to (0..at).toList())
				segs.add(src to pages)
				if (at + 1 < count) segs.add(nbUri to (at + 1 until count).toList())
				PageOps.rebuild(applicationContext, f, segs)
			}
		}, {
			toast("Added " + pages.size + " page" + (if (pages.size == 1) "" else "s") + " to " + nb.name)
			finishPageAction()
		}, "Could not add the pages")
	}

	/** Pages-panel Paste on a notebook: into this notebook, after the last selected page (end if none). */
	private fun pasteIntoNotebookFromPages(d: Doc, clip: PageClipboard) {
		val nb = notebookRecordFor(d) ?: return
		pastePagesToNotebook(nb, clip.uri, clip.pages, pageSelection.maxOrNull())
	}

	/** Pages-panel Delete on a notebook: removes the selected pages from the notebook file only. */
	private fun deleteSelectedPages(d: Doc) {
		val nb = notebookRecordFor(d) ?: return
		val sel = ArrayList(pageSelection)
		if (sel.isEmpty()) return
		val n = d.engine?.pageCount ?: return
		if (sel.size >= n) { toast("A notebook keeps at least one page"); return }
		android.app.AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Delete pages?")
			.setMessage("Remove " + sel.size + " page" + (if (sel.size == 1) "" else "s") + " from “" + nb.name + "”? The book it belongs to is not changed.")
			.setPositiveButton("Delete") { _, _ ->
				mutateNotebook(nb, { f ->
					val count = PageOps.pageCountOf(f)
					val keep = (0 until count).filter { it !in sel }
					PageOps.rebuild(applicationContext, f, listOf(Uri.fromFile(f) to keep))
				}, {
					toast("Deleted " + sel.size + " page" + (if (sel.size == 1) "" else "s"))
					d.thumbRevision++; d.outline = null; d.notes = null
					finishPageAction()
				})
			}
			.setNegativeButton("Cancel", null).show()
	}

	/* ----- Search ----- */

	private fun showSearch(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val e = Ui.styleEditText(EditText(c)).apply {
			hint = "Search in this PDF"
			setSingleLine()
			imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
			background = Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setText(d.query)
			setSelection(text.length)
			setOnEditorActionListener { _, action, ev ->
				if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { main.removeCallbacks(searchDebounce); runSearch(text.toString(), true); true } else false
			}
		}
		searchBox = e
		// Live search (N4): debounce typing into runSearch (which keeps the keyboard up) instead
		// of waiting for the IME Search action; the spinner + status text show progress.
		e.addTextChangedListener(object : android.text.TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: android.text.Editable?) {
				main.removeCallbacks(searchDebounce)
				main.postDelayed(searchDebounce, 450)
			}
		})
		box.addView(e, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 6f)) })
		val status = Ui.text(c, if (d.hits.isEmpty()) "" else d.hits.size.toString() + " results", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 4f), Ui.dp(c, 20f), Ui.dp(c, 8f)) }
		searchStatus = status
		val srow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		srow.addView(status, Ui.lp(0, Ui.WRAP, 1f))
		val spin = android.widget.ProgressBar(c).apply {
			visibility = View.GONE
			layoutParams = LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 16f) }
		}
		searchSpin = spin
		srow.addView(spin)
		box.addView(srow)
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = d.hits.size
			override fun getItem(p: Int) = d.hits[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val h = d.hits[p]
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 10f), Ui.dp(c, 20f), Ui.dp(c, 10f))
					addView(Ui.text(c, "", 12f, Ui.ACCENT, Ui.SANS_MEDIUM))
					addView(Ui.text(c, "", 14f).apply { setPadding(0, Ui.dp(c, 4f), 0, 0); maxLines = 3 })
				}
				(row.getChildAt(0) as TextView).text = "Page " + (h.page + 1)
				(row.getChildAt(1) as TextView).text = marked(h.snippet.ifEmpty { "…" }, d.query)
				return row
			}
		}
		hitsAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val h = d.hits[p]
			if (fresh()) { if (!isWide()) closePanel(); showMatch(p) }
			else { pages.showHit(h.page, h.quads); if (!isWide()) closePanel() }
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.query.isEmpty()) {
			e.requestFocus()
			e.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(e, 0) }, 150)
		}
	}

	private fun marked(s: String, q: String): CharSequence {
		val sp = SpannableString(s)
		if (q.isEmpty()) return sp
		var i = s.indexOf(q, 0, true)
		while (i >= 0) {
			sp.setSpan(BackgroundColorSpan(0x66F2B33D), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			sp.setSpan(StyleSpan(Typeface.BOLD), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			i = s.indexOf(q, i + q.length, true)
		}
		return sp
	}

	private fun runSearch(q0: String, hideKb: Boolean = true) {
		val d = cur ?: return
		val e = d.engine ?: return
		val q = q0.trim()
		d.token?.stopped = true
		d.hits.clear()
		matchBar.visibility = View.GONE
		hitsAdapter?.notifyDataSetChanged()
		pages.clearHits()
		slider.setHits(BooleanArray(0))
		d.query = q
		searchBox?.let { if (it.text.toString() != q) it.setText(q) }
		if (hideKb) hideKeyboard()
		if (q.isEmpty()) { searchStatus?.text = ""; searchSpin?.visibility = View.GONE; return }
		searchStatus?.text = "Searching…"
		searchSpin?.visibility = View.VISIBLE
		val from = pages.page
		d.token = e.search(q, from,
			{ h -> d.hits.add(h); if (cur === d) { hitsAdapter?.notifyDataSetChanged(); if (d.hits.size % 20 == 1) slider.setHits(sliderHits(d)) } },
			{ done, n -> if (cur === d) searchStatus?.text = "Searching… " + done + " / " + n + " pages · " + d.hits.size + " found" },
			{ found -> searchSpin?.visibility = View.GONE; if (cur === d) { slider.setHits(sliderHits(d)); searchStatus?.text = if (found == 0) "No results" else found.toString() + (if (found == 1) " result" else " results") + " (from page " + (from + 1) + ")" } })
	}

	private fun hideKeyboard() {
		val e = searchBox ?: return
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(e.windowToken, 0)
	}

	/* ---------- View, Go to page, More ---------- */


	/** Layout of the PDF that is open now (the button at the top). */
	private fun layoutSheet() {
		val d = cur ?: return
		if (!d.opened) return
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val opts = listOf(Triple("Scroll", "Pages one below the other", Store.SCROLL), Triple("Single page", "One page at a time, swipe sideways", Store.SINGLE), Triple("Two pages", "Two pages side by side", Store.TWO))
		var dlg: Dialog? = null
		val small = fresh() && !Ui.uprightPhone(this)
		fun across() = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; box.addView(this, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 6f) }) }
		fun little(row: LinearLayout, label: String, on: Boolean, click: () -> Unit) {
			row.addView(Ui.button(c, label, on) { click() }.apply {
				textSize = 13f; setSingleLine(); ellipsize = TextUtils.TruncateAt.END
				minHeight = Ui.dp(c, 40f); setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			}, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) })
		}
		fun choose(mode: Int) {
			d.book?.layout = mode
			d.book?.let { Store.put(c, it) }
			pages.setLayout(mode, d.book?.crop == true)
			updateSub()
			dlg?.dismiss()
		}
		if (small) across().let { r -> for ((name, _, mode) in opts) little(r, name, d.layout == mode) { choose(mode) } }
		else for ((name, sub, mode) in opts) {
			val on = d.layout == mode
			box.addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
				background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 12f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 12f))
				addView(Ui.text(c, name, 15f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM))
				addView(Ui.text(c, sub, 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
				isClickable = true
				setOnClickListener { choose(mode) }
			}, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		box.addView(Sheets.switchRow(c, "Crop margins", d.book?.crop == true) { v ->
			d.book?.crop = v
			d.book?.let { Store.put(c, it) }
			pages.setLayout(d.layout, v)
		})
		fun resetCrop() {
			d.book?.let { b -> b.oddManualCrop = ""; b.evenManualCrop = ""; b.evenCrop = false; b.cropPages = ""; b.crop = false; Store.put(c,b); pages.setManualCrop("",""); pages.setLayout(d.layout,false,false,null) }
			dlg?.dismiss()
		}
		if (small) across().let { r ->
			little(r, "Crop odd", false) { dlg?.dismiss(); manualCrop(d, false) }
			little(r, "Crop even", false) { dlg?.dismiss(); manualCrop(d, true) }
			little(r, "Reset", false) { resetCrop() }
		} else {
			box.addView(Sheets.row(c, R.drawable.ic_crop, "Manual crop · odd pages") { dlg?.dismiss(); manualCrop(d, false) })
			box.addView(Sheets.row(c, R.drawable.ic_crop, "Manual crop · even pages") { dlg?.dismiss(); manualCrop(d, true) })
			box.addView(Sheets.row(c, R.drawable.ic_crop, "Reset manual crop") { resetCrop() })
		}

		// Page colour (this PDF).
		box.addView(Ui.text(c, "Page colour", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		val names = arrayOf("Day", "Sepia", "Night", "Black")
		val paper = intArrayOf(0xFFFFFFFF.toInt(), 0xFFF5E6C7.toInt(), 0xFF2B2A27.toInt(), 0xFF000000.toInt())
		val inkc = intArrayOf(0xFF1C1B19.toInt(), 0xFF4A3B22.toInt(), 0xFFD8D4CC.toInt(), 0xFFCDCDCD.toInt())
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val tiles = ArrayList<TextView>()
		for (i in 0..3) {
			val t = Ui.text(c, "Aa\n" + names[i], 13f, inkc[i], Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER; setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f)); setLineSpacing(Ui.dpf(c, 3f), 1f); isClickable = true
			}
			tiles.add(t)
			row.addView(t, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		}
		fun mark(sel: Int) { for (i in 0..3) tiles[i].background = Ui.round(paper[i], Ui.dpf(c, 12f), Ui.dp(c, if (i == sel) 2f else 1f), if (i == sel) Ui.ACCENT else Ui.LINE) }
		mark(colourOf(d))
		for (i in 0..3) tiles[i].setOnClickListener {
			d.book?.colour = i
			d.book?.let { Store.put(c, it) }
			pages.setPageColour(i)
			applyColourToBars()
			mark(i)
		}
		box.addView(row)
		val sv = ScrollView(c).apply { addView(box) }
		dlg = if (!fresh()) Sheets.bottom(this, "Layout", sv) else if (Ui.uprightPhone(this)) Sheets.bottom(this, "View", sv) else Sheets.corner(this, "View", sv)
	}

	private fun cropSet(b: Book): Set<Int>? = if (b.cropPages.isBlank()) null else b.cropPages.split(',').mapNotNull { it.toIntOrNull() }.filter { it >= 0 }.toSet()

	private fun manualCrop(d: Doc, even: Boolean) {
		val b = d.book ?: return
		val e = d.engine ?: return
		val parity = if (even) 1 else 0
		val current = pages.page
		val page = if (current % 2 == parity) current else if (current+1 < e.pageCount) current+1 else current-1
		if (page !in 0 until e.pageCount || page % 2 != parity) { toast("No matching page in this PDF"); return }
		e.post(e.RenderJob(page, 700, null, PdfEngine.P_VISIBLE) { _, bm ->
			if (bm == null) { toast("Could not render crop preview"); return@RenderJob }
			if (cur !== d || isFinishing) { bm.recycle(); return@RenderJob }
			val editor = CropEditor(this,bm,if (even) b.evenManualCrop else b.oddManualCrop)
			val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(Ui.text(this@ReaderActivity,"Drag the crop edges or corners. Applies to all ${if (even) "even" else "odd"} pages.",13f,Ui.MUTED)); addView(editor,Ui.lp(Ui.MATCH,(resources.displayMetrics.heightPixels*.52f).toInt())) }
			val dlg = AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Manual crop · page ${page+1}").setView(holder)
				.setPositiveButton("Apply") { _,_ ->
					if (even) b.evenManualCrop = editor.value() else b.oddManualCrop = editor.value()
					b.crop=true; b.evenCrop=false; b.cropPages=""; Store.put(this,b)
					pages.setManualCrop(b.oddManualCrop,b.evenManualCrop)
				}.setNeutralButton("Reset",null).setNegativeButton("Cancel",null).create()
			dlg.setOnDismissListener { bm.recycle() }; dlg.show()
			dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { editor.reset() }
		})
	}

	private fun goToDialog() {
		val e = cur?.engine ?: return
		if (cur?.opened != true) return
		Sheets.askNumber(this, "Go to page", "1 – " + e.pageCount) { p -> pages.goToPage(p - 1) }
	}

	private fun moreSheet() {
		val c = this
		val d = cur
		// The sheet is at most 560dp wide. Scale its contents to the width actually available:
		// bigger icons and labels on tablet-sized screens, fewer tile columns on narrow ones.
		val flat = slim()
		val sheetDp = minOf(if (flat) 760f else 560f, c.resources.displayMetrics.widthPixels / c.resources.displayMetrics.density)
		val big = sheetDp >= 360f && !flat
		val cols = when { flat -> 7; sheetDp >= 520f -> 4; sheetDp >= 380f -> 3; else -> 2 }
		val iconDp = if (flat) 20f else if (big) 32f else 26f
		val gapDp = if (big) 18f else 14f
		fun bigRow(icon: Int, label: String, run: () -> Unit): View {
			val v = Sheets.row(c, icon, label, run) as LinearLayout
			v.minimumHeight = Ui.dp(c, if (flat) 38f else if (big) 60f else 50f)
			(v.getChildAt(0) as? ImageView)?.layoutParams =
				LinearLayout.LayoutParams(Ui.dp(c, iconDp), Ui.dp(c, iconDp)).apply { rightMargin = Ui.dp(c, gapDp) }
			(v.getChildAt(1) as? TextView)?.apply {
				textSize = if (flat) 13f else if (big) 18f else 15f
				layoutParams = LinearLayout.LayoutParams(0, Ui.WRAP, 1f)
			}
			return v
		}
		fun bigTile(icon: Int, label: String, run: () -> Unit): View {
			val v = Ui.tile(c, icon, label) { run() } as LinearLayout
			(v.getChildAt(0) as? ImageView)?.layoutParams =
				LinearLayout.LayoutParams(Ui.dp(c, iconDp), Ui.dp(c, iconDp))
			// Sheet tiles are wide (2–4 per row), so keep the explicit size
			// there instead of the dock label's auto-shrink range.
			(v.getChildAt(1) as? TextView)?.apply {
				if (android.os.Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeWithDefaults(android.widget.TextView.AUTO_SIZE_TEXT_TYPE_NONE)
				textSize = if (big) 14f else if (flat) 11f else 11.5f
			}
			val padDp = if (flat) 3f else if (big) 14f else 8f
			v.setPadding(0, Ui.dp(c, padDp), 0, Ui.dp(c, padDp))
			return v
		}
		fun bigButton(label: String, filled: Boolean, run: () -> Unit): TextView =
			Ui.button(c, label, filled) { run() }.apply {
				textSize = if (big) 16f else 14.5f
				minHeight = Ui.dp(c, if (flat) 40f else if (big) 52f else 44f)
				setPadding(Ui.dp(c, if (big) 10f else 18f), 0, Ui.dp(c, if (big) 10f else 18f), 0)
			}
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var dlg: Dialog? = null
		fun run(f: () -> Unit) { dlg?.dismiss(); f() }
		// Everything that is not in the bottom bar, grouped: things added to the page, then page actions and Settings.
		val bar = Store.mainBar(c)
		val adds = setOf("note", "textbox", "typewriter", "picture", "stamp", "file", "capture")
		val addTiles = ArrayList<Triple<Int, String, () -> Unit>>()
		val tiles = ArrayList<Triple<Int, String, () -> Unit>>()
		for (id in Store.BAR_ITEMS) if (id !in bar && id !in setOf("contents", "goto", "search")) (if (id in adds) addTiles else tiles).add(Triple(Store.itemIcon(id), Store.itemLabel(id)) { run { runItem(id, null) } })
		tiles.add(Triple(R.drawable.ic_settings, "Settings") { run { startActivity(Intent(c, SettingsActivity::class.java)) } })
		fun group(title: String, items: List<Triple<Int, String, () -> Unit>>, per: Int) = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			addView(Ui.text(c, title, 12f, Ui.MUTED).apply { setPadding(Ui.dp(c, 6f), Ui.dp(c, 4f), 0, 0) })
			var r: LinearLayout? = null
			for ((k, t) in items.withIndex()) {
				if (k % per == 0) { r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; addView(r) }
				r!!.addView(bigTile(t.first, t.second) { t.third() }, Ui.lp(0, Ui.WRAP, 1f))
			}
			for (k in 0 until (per - items.size % per) % per) r?.addView(View(c), Ui.lp(0, 1, 1f))
		}
		// A sideways phone puts the two groups side by side so the menu fits without scrolling.
		if (flat && addTiles.isNotEmpty()) box.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			addView(group("Add to page", addTiles, 4), Ui.lp(0, Ui.WRAP, 4f))
			addView(group("Page", tiles, 3), Ui.lp(0, Ui.WRAP, 3f))
		}) else {
			if (addTiles.isNotEmpty()) box.addView(group("Add to page", addTiles, cols))
			box.addView(group("Page", tiles, cols))
		}
		box.addView(Ui.line(c))
		val rows = ArrayList<View>()
		if (d != null && d.engine != null) {
			if (d.engine?.isPdf == true) rows.add(bigRow(R.drawable.ic_doc, "Save to this file now") {
				run {
					val e = d.engine
					if (e == null || (d !== noteDoc && !e.dirty && !e.pendingEdits && !d.saving)) toast("Everything is already saved in the file")
					else { d.saveProblemShown = false; saveDoc(d, force = d === noteDoc) { err -> if (err == null) toast("Saved in the file ✓") } }
				}
			})
			rows.add(bigRow(R.drawable.ic_doc, "Save a copy…") { run { saveCopy() } })
			rows.add(bigRow(R.drawable.ic_share, "Share this PDF") {
				run {
					val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, d.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
					try { startActivity(Intent.createChooser(i, "Share PDF")) } catch (t: Throwable) { toast("No app to share with") }
				}
			})
			rows.add(bigRow(R.drawable.ic_outline, "Open log") { run { Sheets.textDialog(c, "Open log", d.engine?.logText() ?: "") } })
		}
		if (fresh() && Ui.uprightPhone(c)) rows.add(bigRow(R.drawable.ic_plus, "Open another PDF") { run { plusMenu(subView) } })
		// A sideways phone puts these three across so the menu fits without scrolling.
		if (!flat) rows.forEach { box.addView(it) }
		else for (line in rows.chunked(3)) box.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			for (v in line) addView(v, Ui.lp(0, Ui.WRAP, 1f))
			repeat(3 - line.size) { addView(View(c), Ui.lp(0, 1, 1f)) }
		})
		box.addView(Ui.line(c))
		// Compact (phone) sheets stack the close actions full-width with bottom padding instead of squeezing three across.
		val compactSheet = resources.displayMetrics.widthPixels < Ui.dp(c, 480f)
		val closes = LinearLayout(c).apply { orientation = if (compactSheet) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, if (flat) 4f else 12f), 0, if (flat) 0 else Ui.dp(c, 16f)) }
		if (compactSheet) {
			closes.addView(bigButton("Close PDF", false) { run { cur?.let { closeTab(it) } } }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
			closes.addView(bigButton("Close all tabs", false) { run { closeAllTabs() } }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
			closes.addView(bigButton("Close Indexium", true) { run { closeIndexium() } }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
		} else {
			closes.addView(bigButton("Close PDF", false) { run { cur?.let { closeTab(it) } } }, Ui.lp(0, Ui.WRAP, 1f))
			closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
			closes.addView(bigButton("Close all tabs", false) { run { closeAllTabs() } }, Ui.lp(0, Ui.WRAP, 1f))
			closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
			closes.addView(bigButton("Close Indexium", true) { run { closeIndexium() } }, Ui.lp(0, Ui.WRAP, 1f))
		}
		box.addView(closes)
		val sv = ScrollView(c).apply { addView(box) }
		dlg = Sheets.bottom(this, "More", sv, flat)
	}

	/* ---------- floating capture button (Settings › Tools) ---------- */

	private fun wakeCaptureBtn() {
		if (!::captureBtn.isInitialized) return
		captureBtn.removeCallbacks(captureFadeNow)
		captureBtn.animate().cancel()
		captureBtn.alpha = 1f
		captureBtn.postDelayed(captureFadeNow, 2500)
	}

	/** Position from the saved root fractions (or the default bottom-right spot, clear
	 *  of the vertical slider strip), clamped inside the root. Mirrors placeNotebookPane. */
	private fun placeFloatingCapture() {
		if (!::captureBtn.isInitialized || captureBtnDragging) return
		val w = root.width; val h = root.height
		if (w <= 0 || h <= 0) return
		val size = Ui.dpf(this, 56f); val ins = Ui.dpf(this, 12f)
		val fx = Store.captureBtnX(this); val fy = Store.captureBtnY(this)
		var x: Float; var y: Float
		if (fx.isNaN() || fy.isNaN()) {
			val sliderW = if (::slider.isInitialized && slider.vertical) Ui.dpf(this, 140f) else 0f
			x = w - sliderW - size - Ui.dpf(this, 16f)
			y = h - bottomBar.height - size - Ui.dpf(this, 24f)
		} else { x = fx * w; y = fy * h }
		captureBtn.translationX = x.coerceIn(ins, maxOf(ins, w - size - ins))
		captureBtn.translationY = y.coerceIn(ins, maxOf(ins, h - size - ins))
	}

	/** Visible only when switched on in Settings, and not while a capture/editor overlay owns the screen. */
	private fun refreshFloatingCapture() {
		if (!::captureBtn.isInitialized) return
		val editorVisible = ::editor.isInitialized && editor.visibility == View.VISIBLE
		val show = Store.floatingCapture(this) && overlay == null && !editorVisible
		captureBtn.visibility = if (show) View.VISIBLE else View.GONE
		if (show) { placeFloatingCapture(); wakeCaptureBtn() }
		else captureBtn.removeCallbacks(captureFadeNow)
	}

	private fun buildFloatingCapture() {
		val c = this
		var lx = 0f; var ly = 0f; var stx = 0f; var sty = 0f; var moved = false
		captureBtn = ImageView(c).apply {
			setImageResource(R.drawable.ic_crop)
			imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
			scaleType = ImageView.ScaleType.CENTER
			background = Ui.ripple(Ui.round(Ui.DARK_BAR, Ui.dpf(c, 28f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 28f))
			elevation = Ui.dpf(c, 6f)
			isClickable = true
			contentDescription = "Capture"
			visibility = View.GONE
			setOnTouchListener { v, ev ->
				when (ev.actionMasked) {
					MotionEvent.ACTION_DOWN -> {
						lx = ev.rawX; ly = ev.rawY; stx = v.translationX; sty = v.translationY; moved = false
						captureBtnDragging = false
						wakeCaptureBtn()
						v.parent?.requestDisallowInterceptTouchEvent(true)
					}
					MotionEvent.ACTION_MOVE -> {
						val dx = ev.rawX - lx; val dy = ev.rawY - ly
						if (!moved && Math.hypot(dx.toDouble(), dy.toDouble()) > Ui.dpf(c, 8f)) moved = true
						if (moved) {
							captureBtnDragging = true
							val w = maxOf(1, root.width); val h = maxOf(1, root.height); val ins = Ui.dpf(c, 12f)
							v.translationX = (stx + dx).coerceIn(ins, maxOf(ins, w - v.width - ins))
							v.translationY = (sty + dy).coerceIn(ins, maxOf(ins, h - v.height - ins))
						}
					}
					MotionEvent.ACTION_UP -> {
						captureBtnDragging = false
						if (moved) {
							val w = maxOf(1, root.width); val h = maxOf(1, root.height)
							Store.setCaptureBtnPosition(c, v.translationX / w, v.translationY / h)
						} else {
							capture()
						}
						wakeCaptureBtn()
					}
					MotionEvent.ACTION_CANCEL -> { captureBtnDragging = false; wakeCaptureBtn() }
				}
				true
			}
		}
		root.addView(captureBtn, FrameLayout.LayoutParams(Ui.dp(c, 56f), Ui.dp(c, 56f), Gravity.TOP or Gravity.START))
		root.post { placeFloatingCapture(); refreshFloatingCapture() }
	}

	/* ---------- Capture ---------- */

	private fun capture(preset: RectF? = null) {
		val local = preset?.let { RectF(it).apply { offset(-pages.screenDx, -pages.screenDy) } }
		pages.clearSelection()
		val bm = pages.snapshot() ?: run { toast("Not enough memory"); return }
		val c = this
		val holder = FrameLayout(c).apply { setBackgroundColor(Color.BLACK); isClickable = true }
		val cv = CaptureView(c, bm, local)
		holder.addView(cv, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		val bar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 24f))
			setPadding(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0)
		}
		fun done(): Bitmap { val b = cv.cropped(); lastCapture = b; Clips.add(this, b); root.removeView(holder); overlay = null; refreshFloatingCapture(); return b }
		bar.addView(barTextButton("Copy", R.drawable.ic_copy) { Images.copy(this, done()) })
		bar.addView(barTextButton("Note", R.drawable.ic_note_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			edNewPics.clear()
			openEditor(EditTarget.NewNote(pt.first, pt.second, pt.third, colourFor("note")), "")
			edNewPics.add(b)
			fillEditorPics()
		})
		bar.addView(barTextButton("Picture", R.drawable.ic_image_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			addPictureAt(pt.first, pt.second - 50f, pt.third - 40f, b)
		})
		if (pages === mainPages) bar.addView(barTextButton("Notebook", R.drawable.ic_tonote_w) {
			val region = pages.captureRegion(cv.bitmapRegion())
			val b = done()
			sendToNotebook("", b, region?.first ?: pages.page, region?.second)
		})
		bar.addView(barTextButton("Share", R.drawable.ic_share_w) { Images.share(this, done()) })
		bar.addView(barTextButton("Save", R.drawable.ic_camera_w) { savePicture(done()) })
		bar.addView(barIcon(R.drawable.ic_close_w) { root.removeView(holder); overlay = null; refreshFloatingCapture() })
		holder.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(bar) },
			FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 50f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 24f) })
		holder.addView(Ui.text(c, "Drag the frame to choose a part", 13f, Color.WHITE).apply {
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 14f)); setPadding(Ui.dp(c, 14f), Ui.dp(c, 6f), Ui.dp(c, 14f), Ui.dp(c, 6f))
		}, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = Ui.dp(c, 16f) })
		root.addView(holder, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		overlay = holder
		refreshFloatingCapture()
	}

	/* ---------- notebooks (Study notes beside the book) ---------- */

	private lateinit var notePages: PageScrollView
	private lateinit var noteBox: LinearLayout
	private lateinit var noteHead: LinearLayout
	private lateinit var noteGrip: View
	/** Top-edge grip of a bottom-docked notebook: drag to resize the split. */
	private lateinit var noteBottomGrip: View
	private var noteDoc: Doc? = null
	private var noteNb: Store.Notebook? = null
	/** The book's tab while the notebook is the active side. */
	private var mainCur: Doc? = null
	private var notesActive = false
	private var notePlace = Store.PLACE_FLOAT
	private var defaultNotePlace = Store.PLACE_FLOAT
	/** Floating vs docked (either side) — most call sites only care about that distinction. */
	private val noteFloat: Boolean get() = notePlace == Store.PLACE_FLOAT
	private var notebookClosing = false
	/** Intents queued while a notebook is closing/saving, drained when the close finishes. */
	private val afterNotebookClosed = ArrayList<() -> Unit>()
	private var notebookSaveToastShown = false
	/** Notebook tab chip to highlight briefly (it is already open as a tab). */
	private var highlightedTabId: String? = null
	private var floatX = Float.NaN
	private var floatY = Float.NaN
	private lateinit var noteResize: View
	private val NOTE_COLOUR = 0xFF2F6F6A.toInt()

	/** The book shown on the left (also while the notebook is active). */
	private fun bookDoc(): Doc? = if (notesActive) mainCur else cur

	private fun notesOpen() = noteBox.visibility == View.VISIBLE && noteDoc != null

	private fun buildNotebookPane() {
		val c = this
		defaultNotePlace = Store.notebookPlacement(c); notePlace = defaultNotePlace
		noteBox = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			// One rounded window: subtle 1 dp border, soft shadow, children clipped to the corners.
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
			clipToOutline = true
			visibility = View.GONE
			elevation = Ui.dpf(c, 4f)
			isClickable = true
		}
		// The grip on the notebook's edge: drag it to make the notebook wider or narrower.
		val grip = FrameLayout(c).apply {
			setBackgroundColor(Ui.GROUND)
			addView(View(c).apply { background = Ui.round(0xFFB9B4AA.toInt(), Ui.dpf(c, 2f)) }, FrameLayout.LayoutParams(Ui.dp(c, 4f), Ui.dp(c, 40f), Gravity.CENTER))
			setOnTouchListener { _, ev ->
				if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
					val loc = IntArray(2); root.getLocationOnScreen(loc)
					val w = root.width - (ev.rawX - loc[0])
					val f = (w / root.width.toFloat()).coerceIn(0.28f, 0.72f)
					Store.setNotebookWidth(c, f)
					placeNotebookPane()
				}
				true
			}
		}
		noteGrip = grip
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		noteHead = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), 0, Ui.dp(c, 2f), 0)
			minimumHeight = Ui.dp(c, 44f)
		}
		// The one notebook bar, inside the pane: switcher chip · hide (conditional) · menu.
		// Direct typing has no button here; it is governed by Settings → Notebooks.
		val chip = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 18f)), Ui.dpf(c, 18f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			minimumHeight = Ui.dp(c, 44f)
			isClickable = true
			contentDescription = "Switch notebook"
			setOnClickListener { switchNotebook() }
		}
		chip.addView(ImageView(c).apply { setImageResource(R.drawable.ic_notebook); imageTintList = ColorStateList.valueOf(NOTE_COLOUR) },
			LinearLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f)).apply { rightMargin = Ui.dp(c, 8f) })
		nbChipName = Ui.text(c, "Notebook", 15f, Ui.INK, Ui.SANS_MEDIUM).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, if (c.resources.displayMetrics.widthPixels < Ui.dp(c, 480f)) 96f else 170f) }
		chip.addView(nbChipName, Ui.lp(Ui.WRAP, Ui.WRAP))
		chip.addView(Ui.text(c, "▾", 13f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 6f), 0, 0, 0) })
		noteHead.addView(chip, Ui.lp(Ui.WRAP, Ui.WRAP))
		noteHead.addView(View(c), Ui.lp(0, 1, 1f))
		nbPlaceBtn = Ui.icon(c, placeIconRes(notePlace), Ui.INK, 44f, placeDesc(notePlace)) { applyNotebookPlacement(nextNotebookPlacement()) }
		nbPlaceBtn.setOnLongClickListener { v -> showPlacementPicker(v); true }
		noteHead.addView(nbPlaceBtn)
		val nbMinBtn = Ui.text(c, "▬", 14f, Ui.INK).apply {
			gravity = Gravity.CENTER; minimumWidth = Ui.dp(c, 44f); minimumHeight = Ui.dp(c, 44f)
			contentDescription = "Minimize notebook"; isClickable = true
			background = Ui.ripple(null, Ui.dpf(c, 22f))
			setOnClickListener { noteBox.visibility = View.GONE; nbBubble?.visibility = View.VISIBLE }
		}
		noteHead.addView(nbMinBtn)
		nbHideBtn = Ui.icon(c, R.drawable.ic_chev_d, Ui.INK, 44f, "Hide notebook") { hideNotebook() }
		noteHead.addView(nbHideBtn)
		noteHead.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 44f, "Close notebook") { closeNotebook() })
		noteHead.addView(Ui.icon(c, R.drawable.ic_more, Ui.INK, 44f, "Notebook menu") { v -> notebookMenu(v) })
		// Floating: drag the notebook by its header background/spacer only.
		// The chip and buttons keep plain, immediate taps (no slop-gated drag
		// competing with them) — with short notebook names the spacer between
		// chip and buttons is wide enough to grab. Position is committed to
		// prefs once on release, not on every move.
		var dx = 0f; var dy = 0f
		fun moveFloat(rawX: Float, rawY: Float) {
			val edge = Ui.dpf(c, 12f)
			floatX = (rawX + dx).coerceIn(edge, maxOf(edge, root.width - noteBox.width.toFloat() - edge))
			floatY = (rawY + dy).coerceIn(edge, maxOf(edge, root.height - noteBox.height.toFloat() - edge))
			noteBox.translationX = floatX; noteBox.translationY = floatY
			placeNotebookPane()
		}
		fun commitFloatPos() {
			if (floatX.isNaN()) return
			Store.setFloatPosition(c, floatX / maxOf(1, root.width), floatY / maxOf(1, root.height))
		}
		val dragHeader = View.OnTouchListener { v, ev ->
			if (!noteFloat) return@OnTouchListener false
			if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN && v is ViewGroup) {
				val loc = IntArray(2); v.getLocationOnScreen(loc)
				val x = ev.rawX - loc[0]; val y = ev.rawY - loc[1]
				for (i in 0 until v.childCount) {
					val ch = v.getChildAt(i)
					if (ch.isClickable && x >= ch.left && x <= ch.right && y >= ch.top && y <= ch.bottom) return@OnTouchListener false
				}
			}
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = noteBox.translationX - ev.rawX; dy = noteBox.translationY - ev.rawY }
				android.view.MotionEvent.ACTION_MOVE -> moveFloat(ev.rawX, ev.rawY)
				android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> commitFloatPos()
			}
			true
		}
		noteHead.setOnTouchListener(dragHeader)
		notePages = PageScrollView(c)
		notePages.notebookSelectFirstTap = true
		notePages.listener = Router(notePages)
		notePages.onTouchStart = { focusPane(true) }
		notePages.onBlankTap = { page, x, y ->
			if (!notesActive || notebookClosing || !Store.directTyping(this) || noteDoc?.opened != true) false
			else {
				if (editor.visibility == View.VISIBLE) closeEditor(true)
				val area = notePages.pageArea(page)
				if (area == null || area.width() < 48f || area.height() < 30f) false else {
					val left = x.coerceIn(area.left + 2f, area.right - 44f)
					val top = y.coerceIn(area.top + 2f, area.bottom - 24f)
					val style = Store.lastStyle(this, "typewriter") ?: TextStyle(Art.INK, false, false, 11)
					// Start at the tap and run to the right margin: typing wraps at
					// the margin (startInline keeps this span, see inlineFullWidth).
					val obj = Obj(Obj.TYPEWRITER, RectF(left, top, area.right - 6f, top + 20f), color = Art.INK, style = style)
					openEditor(EditTarget.NewObj(page, obj), ""); true
				}
			}
		}
		notePages.onFrame = { if (inline != null && pages === notePages) layoutInline() }
		notePages.onBackChip = { _, an -> an.link?.let { openLink(it) } ?: toast("This piece has no link") }
		// Top-edge grip of the bottom-docked notebook: drag to resize the split.
		noteBottomGrip = FrameLayout(c).apply {
			setBackgroundColor(Ui.GROUND)
			visibility = View.GONE
			addView(View(c).apply { background = Ui.round(0xFFB9B4AA.toInt(), Ui.dpf(c, 2f)) }, FrameLayout.LayoutParams(Ui.dp(c, 40f), Ui.dp(c, 4f), Gravity.CENTER))
			setOnTouchListener { _, ev ->
				if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE && notePlace == Store.PLACE_BOTTOM) {
					val loc = IntArray(2); root.getLocationOnScreen(loc)
					val topBar = if (barsShown) topWrap.height else 0
					val botBar = if (barsShown) bottomBar.height else 0
					val avail = maxOf(1, root.height - topBar - botBar)
					val dockH = (root.height - botBar) - (ev.rawY - loc[1])
					Store.setDockBottomHeight(c, (dockH / avail.toFloat()).coerceIn(0.28f, 0.7f))
					placeNotebookPane()
				}
				true
			}
		}
		col.addView(noteBottomGrip, Ui.lp(Ui.MATCH, Ui.dp(c, 14f)))
		col.addView(noteHead, Ui.lp(Ui.MATCH, Ui.WRAP))
		col.addView(Ui.line(c))
		col.addView(notePages, Ui.lp(Ui.MATCH, 0, 1f))
		// Lower bar: pager · add page beside it · silent corner resize grip.
		val foot = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 2f), 0)
			minimumHeight = Ui.dp(c, 32f)
		}
		nbPrevBtn = Ui.text(c, "‹", 20f, Ui.INK).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 2f), Ui.dp(c, 8f), Ui.dp(c, 2f))
			background = Ui.ripple(null, Ui.dpf(c, 12f))
			contentDescription = "Previous page"
			isClickable = true
			setOnClickListener { if (notesOpen()) notePages.pageBy(-1) }
		}
		nbPageLabel = Ui.text(c, "Notebook", 12.5f, Ui.MUTED).apply {
			setSingleLine(); setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 2f), 0)
		}
		nbNextBtn = Ui.text(c, "›", 20f, Ui.INK).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 2f), Ui.dp(c, 8f), Ui.dp(c, 2f))
			background = Ui.ripple(null, Ui.dpf(c, 12f))
			contentDescription = "Next page"
			isClickable = true
			setOnClickListener { if (notesOpen()) notePages.pageBy(1) }
		}
		foot.addView(nbPrevBtn)
		foot.addView(nbPageLabel)
		foot.addView(nbNextBtn)
		foot.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 32f, "Add page after current page") { addNotebookPage() })
		foot.addView(View(c), Ui.lp(0, 1, 1f))
		noteResize = Ui.text(c, "↘", 13f, Ui.MUTED).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f))
			contentDescription = "Resize notebook"
		}
		var sx = 0f; var sy = 0f; var sw = 0; var sh = 0
		noteResize.setOnTouchListener { _, ev ->
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; sw = noteBox.width; sh = noteBox.height }
				android.view.MotionEvent.ACTION_MOVE -> {
					// Never let the floating window (header/footer included) grow past the window edge.
					val maxW = (root.width - (if (floatX.isNaN()) 0f else floatX) - Ui.dpf(c, 12f)).coerceAtLeast(minOf(Ui.dpf(c, 240f), root.width.toFloat()))
					val maxH = (root.height - (if (floatY.isNaN()) 0f else floatY) - Ui.dpf(c, 12f)).coerceAtLeast(minOf(Ui.dpf(c, 200f), root.height.toFloat()))
					val w = (sw + ev.rawX - sx).coerceIn(minOf(Ui.dpf(c, 240f), root.width.toFloat()), maxW)
					val h = (sh + ev.rawY - sy).coerceIn(minOf(Ui.dpf(c, 200f), root.height.toFloat()), maxH)
					Store.setFloatSize(c, w / maxOf(1, root.width), h / maxOf(1, root.height))
					placeNotebookPane()
				}
			}; true
		}
		foot.addView(noteResize)
		col.addView(Ui.line(c))
		col.addView(foot, Ui.lp(Ui.MATCH, Ui.WRAP))
		noteBox.addView(grip, Ui.lp(Ui.dp(c, 14f), Ui.MATCH))
		noteBox.addView(col, Ui.lp(0, Ui.MATCH, 1f))
		root.addView(noteBox, FrameLayout.LayoutParams(Ui.dp(c, 320f), Ui.MATCH, Gravity.END))
		// Minimized-notebook bubble (U7): tap to bring the notebook pane back.
		val bub = Ui.text(c, "▤ Notebook", 13f, Color.WHITE, Ui.SANS_MEDIUM).apply {
			background = Ui.round(Ui.ACCENT_FILL, Ui.dpf(c, 20f)); elevation = Ui.dpf(c, 4f)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			visibility = View.GONE; isClickable = true; contentDescription = "Show notebook"
			setOnClickListener { visibility = View.GONE; showNotebookPane() }
		}
		nbBubble = bub
		root.addView(bub, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.END).apply { rightMargin = Ui.dp(c, 14f); bottomMargin = Ui.dp(c, 76f) })
	}

	/** Puts the notebook over the book (floating), beside it (docked right), or below it (docked bottom), between the top and bottom bars. Docked modes reflow the book area; they never cover it. */
	private fun placeNotebookPane() {
		if (!::noteBox.isInitialized || root.width <= 0 || root.height <= 0) return
		val open = noteBox.visibility == View.VISIBLE
		val top = if (barsShown) topWrap.height else 0
		val bottom = if (barsShown) bottomBar.height else 0
		val lp = noteBox.layoutParams as FrameLayout.LayoutParams
		val mlp = mainPages.layoutParams as FrameLayout.LayoutParams
		var right = if (panel.visibility == View.VISIBLE && isWide()) panelOccupiedWidth() else 0
		var bookBottom = 0
		// A left-edge tool dock reflows the book area like a docked pane does.
		val left = if (dockOnLeft && barsShown) Ui.dp(this, dockWidthDp) else 0
		when {
			open && notePlace == Store.PLACE_BOTTOM -> {
				val avail = maxOf(1, root.height - top - bottom)
				val h = (avail * Store.dockBottomHeight(this)).toInt()
				if (lp.width != root.width || lp.height != h || lp.gravity != Gravity.BOTTOM || lp.topMargin != 0 || lp.bottomMargin != bottom) {
					lp.width = root.width; lp.height = h; lp.gravity = Gravity.BOTTOM; lp.topMargin = 0; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
				}
				noteBox.translationX = 0f; noteBox.translationY = 0f
				bookBottom = h
				noteGrip.visibility = View.GONE
				noteBottomGrip.visibility = View.VISIBLE
				noteResize.visibility = View.GONE
			}
			open && !noteFloat -> {
				val w = (root.width * Store.notebookWidth(this)).toInt()
				if (lp.width != w || lp.topMargin != top || lp.bottomMargin != bottom || lp.gravity != Gravity.END || lp.height != Ui.MATCH) {
					lp.width = w; lp.height = Ui.MATCH; lp.gravity = Gravity.END; lp.topMargin = top; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
				}
				noteBox.translationX = 0f; noteBox.translationY = 0f
				right = maxOf(right, w)
				noteGrip.visibility = View.VISIBLE
				noteBottomGrip.visibility = View.GONE
				noteResize.visibility = View.GONE
			}
			open -> {
			val w = minOf(root.width, maxOf(Ui.dp(this, 260f), (root.width * Store.floatWidth(this)).toInt())); val h = minOf(root.height, maxOf(Ui.dp(this, 200f), (root.height * Store.floatHeight(this)).toInt()))
			if (lp.width != w || lp.height != h || lp.gravity != (Gravity.TOP or Gravity.START) || lp.topMargin != 0) {
				lp.width = w; lp.height = h; lp.gravity = Gravity.TOP or Gravity.START; lp.topMargin = 0; lp.bottomMargin = 0
				noteBox.layoutParams = lp
			}
			if (floatX.isNaN()) { floatX = Store.floatX(this).let { if (it.isNaN()) root.width - w - Ui.dpf(this, 16f) else it * root.width }; floatY = Store.floatY(this).let { if (it.isNaN()) top + Ui.dpf(this, 12f) else it * root.height } }
			val edge = Ui.dpf(this, 12f)
			floatX = floatX.coerceIn(edge, maxOf(edge, root.width - w.toFloat() - edge)); floatY = floatY.coerceIn(edge, maxOf(edge, root.height - h.toFloat() - edge))
			noteBox.translationX = floatX; noteBox.translationY = floatY
			noteGrip.visibility = View.GONE
			noteBottomGrip.visibility = View.GONE
			noteResize.visibility = View.VISIBLE
			}
		}
		if (barsShown && slider.vertical && (panel.visibility != View.VISIBLE || isWide())) right += Ui.dp(this, 44f)
		if (mlp.rightMargin != right || mlp.leftMargin != left || mlp.bottomMargin != bookBottom) { mlp.rightMargin = right; mlp.leftMargin = left; mlp.bottomMargin = bookBottom; mainPages.layoutParams = mlp }
		if (slider.vertical) sliderMargins()
		// Where the notebook's pages are on the reader screen (their own lift for the keyboard not counted).
		if (open) {
			val a = IntArray(2); val b = IntArray(2)
			root.getLocationInWindow(a); notePages.getLocationInWindow(b)
			notePages.screenDx = (b[0] - a[0]).toFloat() - notePages.translationX
			notePages.screenDy = (b[1] - a[1]).toFloat() - notePages.translationY
		}
	}

	/** Makes the book (false) or the notebook (true) the side the tools and bars work on. */
	private fun focusPane(notes: Boolean) {
		if (notesActive == notes) return
		closePopup()
		if (notes && (notebookClosing || !notesOpen() || noteDoc?.opened != true)) return
		if (editor.visibility == View.VISIBLE) closeEditor(true)
		emptyPress = null
		pages.clearSelection()
		hideSelBar()
		val t = tool
		pages.setTool(Tool.NONE, 0, 1f)
		if (notes) { mainCur = cur; cur = noteDoc; pages = notePages }
		else { cur = mainCur ?: cur; mainCur = null; pages = mainPages }
		notesActive = notes
		updateNotebookBar()
		if (t != Tool.NONE) setTool(t, keep = true)
		markNotebookFocus()
		val d = cur ?: return
		val e = d.engine ?: return
		titleView.text = d.title
		slider.count = e.pageCount
		slider.page = pages.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		updateSub()
		renderTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	/**
	 * The book bar never swaps: the notebook's only bar is inside the pane header.
	 * Refreshes the switcher chip and the lower-bar pager. The ⌄ hide button
	 * shows only when docked — a floating notebook hides when the main PDF is
	 * touched (auto-hide), the dock tile toggles it, and × closes it.
	 */
	private fun updateNotebookBar() {
		if (!::nbChipName.isInitialized) return
		if (::bookTop.isInitialized) bookTop.visibility = View.VISIBLE
		// Icon-only on compact widths so the header title keeps its room; label stays as the content description.
		if (::nbOriginalBtn.isInitialized) (nbOriginalBtn as? TextView)?.text = if (resources.displayMetrics.widthPixels < Ui.dp(this, 480f)) "⇄" else "Original PDF"
		nbChipName.text = noteNb?.name ?: "Notebook"
		if (::nbHideBtn.isInitialized) nbHideBtn.visibility = if (!noteFloat) View.VISIBLE else View.GONE
		updateNotebookFoot()
		updateNotebookTabAction()
	}

	/** Lower-bar pager label: current notebook page beside the add-page button. */
	private fun updateNotebookFoot() {
		if (!::nbPageLabel.isInitialized) return
		val n = noteDoc?.engine?.pageCount ?: 0
		nbPageLabel.text = if (n > 0) "Page ${notePages.page + 1} of $n" else "Notebook"
		if (::nbPrevBtn.isInitialized) {
			nbPrevBtn.isEnabled = n > 0 && notePages.page > 0
			nbPrevBtn.alpha = if (nbPrevBtn.isEnabled) 1f else 0.35f
		}
		if (::nbNextBtn.isInitialized) {
			nbNextBtn.isEnabled = n > 0 && notePages.page < n - 1
			nbNextBtn.alpha = if (nbNextBtn.isEnabled) 1f else 0.35f
		}
	}

	/** Opening a notebook makes it the active side at once, so its bar and actions are available. */
	private fun activateNotebook() {
		if (!notesActive && notesOpen() && noteDoc?.opened == true) focusPane(true)
	}

	/** The notebook chip opens the picker that “Use another notebook” used to open from ⋮. */
	private fun switchNotebook() {
		val b = bookDoc()?.book
		if (b == null) toast("Open a PDF first") else chooseNotebook(b, null)
	}

	private fun markNotebookFocus() {
		noteHead.background = if (notesActive)
			Ui.round(Ui.ACCENT_SOFT, Ui.dpf(this, 12f), Ui.dp(this, 1f), Ui.ACCENT)
		else Ui.round(Color.TRANSPARENT, Ui.dpf(this, 12f))
		if (::nbChipName.isInitialized) nbChipName.setTextColor(if (notesActive) Ui.ACCENT else Ui.INK)
	}

	private fun hideNotebook() {
		if (notesActive) focusPane(false)
		noteBox.animate().cancel()
		noteBox.visibility = View.GONE
		nbBubble?.visibility = View.GONE
		noteBox.alpha = 1f
		notePages.trim()
		placeNotebookPane()
		updateNotebookBar()
		noteDoc?.let { d ->
			val e = d.engine
			if (e != null && d.opened) saveDoc(d, force = true) { err -> if (err != null) toast("Notebook not saved: $err") }
		}
	}
	/** Dock tile toggles the notebook in either mode: closed → open, open → hide. */
	private fun toggleNotebook() { if (notesOpen()) hideNotebook() else openNotebook(null) }

	/** The notebook mapped to [b]: by key, then by name (the key changes when the PDF is saved), then by book notebook records. */
	private fun notebookForBook(b: Book): Store.Notebook? {
		val id = Store.notebookFor(this, b.key) ?: Store.notebookFor(this, b.name)
			?: Store.notebooks(this).firstOrNull { !it.subject && it.bookKey.isNotBlank() && it.bookKey.substringBeforeLast('|') == b.name }?.id
		return id?.let { x -> Store.notebooks(this).firstOrNull { it.id == x } }
	}

	/** The most recently opened notebook that still exists on disk, if any. */
	private fun lastOpenedNotebook(): Store.Notebook? {
		val id = Store.lastNotebookId(this) ?: return null
		val nb = Store.notebooks(this).firstOrNull { it.id == id } ?: return null
		val f = try { Notebooks.file(this, id) } catch (_: Throwable) { return null }
		return if (f.isFile && f.length() > 0L) nb else null
	}

	/** The book a notebook belongs to: its mapped book, else a book mapped to it, else a recent book in its subject. */
	private fun originalBookForNotebook(nb: Store.Notebook): Book? {
		if (nb.bookKey.isNotBlank()) {
			Store.find(this, nb.bookKey)?.let { return it }
			val nm = nb.bookKey.substringBeforeLast('|')
			Store.books(this).firstOrNull { it.name == nm }?.let { return it }
		}
		Store.books(this).firstOrNull { Store.notebookFor(this, it.key) == nb.id || Store.notebookFor(this, it.name) == nb.id }?.let { return it }
		val subs = Store.subjects(this); val lw = Store.learnedWords(this); val al = Store.subjectAliases(this)
		Store.recent(this).firstOrNull { !it.isMissing && (!nb.subject || Shelf.subjectOf(it, subs, lw, al, Store.subjectsOn(this)).equals(nb.folder.ifBlank { nb.name }, true)) }?.let { return it }
		return Store.recent(this).firstOrNull { !it.isMissing }
	}

	/** Title-bar action for a notebook opened as a regular tab: open its original PDF (as a tab). */
	private fun openOriginalForNotebookTab() {
		val id = cur?.notebookTabId ?: noteDoc?.notebookTabId ?: return
		val nb = Store.notebooks(this).firstOrNull { it.id == id } ?: return
		val orig = originalBookForNotebook(nb)
		if (orig == null) { toast("Original PDF not found"); return }
		openTab(Uri.parse(orig.uri))
	}

	/** Show the "Open original PDF" title-bar button only while a notebook-as-tab is current. */
	private fun updateNotebookTabAction() {
		if (!::nbOriginalBtn.isInitialized) return
		val isNbTab = cur?.notebookTabId != null || (notesActive && noteDoc?.notebookTabId != null)
		nbOriginalBtn.visibility = if (isNbTab) View.VISIBLE else View.GONE
	}

	/** Opens the notebook of the book on screen (asks which one the first time). */
	private fun openNotebook(then: (() -> Unit)?) {
		val d = bookDoc() ?: run { toast("Open a PDF first"); return }
		val b = d.book ?: return
		val nb = notebookForBook(b)
		if (nb != null) {
			val existing = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { toast("Could not locate this notebook: ${t.message}"); return }
			if (!existing.isFile || existing.length() <= 0L) { toast("This notebook file is missing or empty. Indexium did not create a replacement."); return }
			// Legacy notebooks were auto-named with the long book filename; shorten once.
			if (!nb.subject && nb.name == Files.prettyName(b.name)) { nb.name = uniqueNotebookName(); Store.putNotebook(this, nb) }
			showNotebook(nb, then)
		} else chooseNotebook(b, then)
	}

	/** Creates a notebook file for [b], maps it to the book, opens it, then runs [then]. */
	/** A notebook creation waiting on the first-time storage-location choice. */
	private var pendingNbBook: Book? = null
	private var pendingNbName = ""
	private var pendingNbSubj = false
	private var pendingNbFolder = ""
	private var pendingNbThen: (() -> Unit)? = null

	/** First creation asks where notebooks are saved (this device vs a chosen shared folder). Existing libraries and already-chosen public folders are never asked. */
	private fun createNotebook(b: Book, name: String, subj: Boolean, folderName: String, then: (() -> Unit)?) {
		if (Store.notebookStorageAsked(this) || Store.notebooks(this).isNotEmpty() || Notebooks.hasPublicFolder(this)) {
			Store.setNotebookStorageAsked(this, true)
			createNotebookNow(b, name, subj, folderName, then)
			return
		}
		pendingNbBook = b; pendingNbName = name; pendingNbSubj = subj; pendingNbFolder = folderName; pendingNbThen = then
		android.app.AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Where should notebooks be saved?")
			.setMessage("Notebooks are kept in Indexium’s private folder on this device (inside the app’s own storage, where they edit safely — they show in Indexium’s Notebooks tab, not in Files). You can also keep a copy in a folder you choose (SD card or shared storage) — Indexium syncs a copy there whenever a notebook closes. You can change this anytime in Settings → Notebooks.")
			.setPositiveButton("Indexium's folder") { _, _ ->
				Store.setNotebookStorageAsked(this@ReaderActivity, true)
				resumePendingNotebook()
			}
			.setNeutralButton("Choose a folder…") { _, _ -> pickNotebookFolder() }
			.setNegativeButton("Cancel") { _, _ -> pendingNbBook = null; pendingNbThen = null }
			.show()
	}

	private fun pickNotebookFolder() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_NB_STORAGE) } catch (t: Throwable) {
			toast("This device can't pick folders — notebooks will stay in Indexium's folder")
			Store.setNotebookStorageAsked(this, true)
			resumePendingNotebook()
		}
	}

	private fun resumePendingNotebook() {
		val b = pendingNbBook
		val name = pendingNbName; val subj = pendingNbSubj; val folder = pendingNbFolder; val then = pendingNbThen
		pendingNbBook = null; pendingNbThen = null
		if (b != null) createNotebookNow(b, name, subj, folder, then)
	}

	private fun createNotebookNow(b: Book, name: String, subj: Boolean, folderName: String, then: (() -> Unit)?) {
		val c = this
		val chosen = if (subj) name.ifBlank { "Notebook" } else {
			val base = name.trim().ifBlank { uniqueNotebookName() }
			val taken = Store.notebooks(c).filter { !it.subject }.map { it.name }.toSet()
			if (base !in taken) base else { var k = 2; var cand = "$base $k"; while (cand in taken) { k++; cand = "$base $k" }; cand }
		}
		val nb = Store.Notebook(Notebooks.newId(), chosen, subj, folder = folderName, bookKey = if (subj) "" else b.key)
		Store.putNotebook(c, nb)
		try { Notebooks.create(c, nb.id, Store.paper(c)) } catch (t: Throwable) { Store.setNotebooks(c, Store.notebooks(c).filter { it.id != nb.id }); toast("Could not make the notebook: " + (t.message ?: t)); return }
		val fresh = Store.notebooks(c).firstOrNull { it.id == nb.id } ?: nb
		if (!subj) fresh.bookKey = b.key
		Store.putNotebook(c, fresh); Store.setNotebookFor(c, b.key, fresh.id); Store.setNotebookFor(c, b.name, fresh.id)
		showNotebook(fresh, then)
	}

	/**
	 * Short, stable, unique default name for a book notebook: "Notebook", "Notebook 2", …
	 * The long book filename belongs in the picker subtitle ("For …"), not in the
	 * notebook's own name — positional "Book 1/Book 2" labels renumbered on delete
	 * and crowded the pane header. Suffixes are never reused/renumbered.
	 */
	private fun uniqueNotebookName(): String {
		val names = Store.notebooks(this).filter { !it.subject }.map { it.name }.toSet()
		if ("Notebook" !in names) return "Notebook"
		var n = 2; while ("Notebook $n" in names) n++
		return "Notebook $n"
	}

	/** The notebook picker: one rounded card, the current notebook checked, creation by book or subject. */
	private fun chooseNotebook(b: Book, then: (() -> Unit)?, forSend: Boolean = false) {
		val c = this
		val bookName = Files.prettyName(b.name)
		val subject = Shelf.subjectOf(b, Store.subjects(c), Store.learnedWords(c), Store.subjectAliases(c), Store.subjectsOn(c)).let { if (Shelf.canonicalSubject(it, Store.subjectAliases(c)) == Shelf.OTHER) "" else it }
		val stored = Store.notebooks(c)
		val mapped = Store.notebookFor(c, b.key) ?: Store.notebookFor(c, b.name)
		fun mine(k: String) = k == b.key || (k.isNotBlank() && k.substringBeforeLast('|') == b.name)
		// Older versions only remembered the last selected notebook. Attach that record to this book
		// so new notebooks can be numbered together without changing their stable IDs.
		stored.filter { !it.subject && it.bookKey.isBlank() && it.name.equals(bookName, ignoreCase = true) }.forEach { it.bookKey = b.key; Store.putNotebook(c, it) }
		stored.firstOrNull { it.id == mapped && it.bookKey.isBlank() }?.let { it.bookKey = b.key; Store.putNotebook(c, it) }
		// Migrate legacy auto-names (the long book filename) to short stable names.
		Store.notebooks(c).filter { !it.subject && mine(it.bookKey) && it.name == bookName }.forEach { it.name = uniqueNotebookName(); Store.putNotebook(c, it) }
		val all = Store.notebooks(c).filter { nb ->
			try { val f = Notebooks.file(c, nb.id); f.isFile && f.length() > 0L } catch (_: Throwable) { false }
		}.filter { mine(it.bookKey) || it.subject || it.bookKey.isBlank() }
		// Notebooks belonging to other books: offered below so a previous notebook can be opened
		// in this book without creating a new one (and without taking it from its own book).
		val others = Store.notebooks(c).filter { nb ->
			!nb.subject && nb.bookKey.isNotBlank() && !mine(nb.bookKey) &&
				try { val f = Notebooks.file(c, nb.id); f.isFile && f.length() > 0L } catch (_: Throwable) { false }
		}.sortedWith(compareBy({ it.bookKey.substringBeforeLast('|').lowercase() }, { it.name.lowercase() }))
		fun use(nb: Store.Notebook) { if (!nb.subject) nb.bookKey = b.key; Store.putNotebook(c, nb); Store.setNotebookFor(c, b.key, nb.id); Store.setNotebookFor(c, b.name, nb.id); showNotebook(nb, then) }
		/** Opens another book's notebook here: it stays with its original book, this book only gains a mapping to it. */
		fun openHere(nb: Store.Notebook) {
			Store.setNotebookFor(c, b.key, nb.id); Store.setNotebookFor(c, b.name, nb.id)
			showNotebook(nb, then)
		}
		fun make(name: String, subj: Boolean, folderName: String = if (subj) name else "") {
			createNotebook(b, name, subj, folderName, then)
		}
		var picker: AlertDialog? = null
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 12f), Ui.dp(c, 18f), Ui.dp(c, 12f))
		}
		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		head.addView(ImageView(c).apply { setImageResource(R.drawable.ic_notebook); imageTintList = ColorStateList.valueOf(Ui.ACCENT) },
			LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 12f) })
		head.addView(Ui.text(c, "Notebooks", 17f, Ui.INK, Ui.SERIF))
		head.addView(View(c), Ui.lp(0, 1, 1f))
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.MUTED, 36f) { picker?.dismiss() })
		card.addView(head)
		card.addView(Ui.text(c, "Choose a notebook for this book", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 14f)) })

		val rows = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		fun action(label: String, icon: Int, click: () -> Unit) {
			rows.addView(LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				minimumHeight = Ui.dp(c, 50f)
				background = Ui.ripple(Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 6f), Ui.dp(c, 12f), Ui.dp(c, 6f))
				isClickable = true
				setOnClickListener { picker?.dismiss(); click() }
				addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) },
					LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				addView(Ui.text(c, label, 14.5f, Ui.INK, Ui.SANS_MEDIUM), Ui.lp(0, Ui.WRAP, 1f))
			}, Ui.lp(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		fun rowFor(nb: Store.Notebook, sub: String, selected: Boolean, click: () -> Unit) {
			rows.addView(LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				minimumHeight = Ui.dp(c, 56f)
				background = Ui.ripple(if (selected) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 6f), Ui.dp(c, 8f), Ui.dp(c, 6f))
				isClickable = true
				setOnClickListener { picker?.dismiss(); click() }
				addView(ImageView(c).apply {
					setImageResource(if (nb.subject) R.drawable.ic_folder else R.drawable.ic_notebook)
					imageTintList = ColorStateList.valueOf(if (selected) Ui.ACCENT else Ui.INK)
				}, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				addView(LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					addView(Ui.text(c, nb.name, 14.5f, Ui.INK, Ui.SANS_MEDIUM))
					addView(Ui.text(c, sub, 12f, if (selected) Ui.ACCENT else Ui.MUTED))
				}, Ui.lp(0, Ui.WRAP, 1f))
				if (selected) addView(Ui.text(c, "✓", 17f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 6f), 0) })
				else addView(Ui.icon(c, R.drawable.ic_more, Ui.MUTED, 36f) { v -> notebookRowMenu(v, nb, picker) })
			}, Ui.lp(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		all.forEach { nb ->
			val selected = nb.id == (mapped ?: noteNb?.id)
			val sub = if (selected) (if (forSend) "Suggested for this book" else "Current notebook") else if (nb.subject) "Subject notebook · shared" else "For " + bookName
			rowFor(nb, sub, selected) { use(nb) }
		}
		if (others.isNotEmpty()) {
			rows.addView(Ui.text(c, "FROM OTHER BOOKS", 11.5f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), Ui.dp(c, 10f), 0, Ui.dp(c, 2f)) })
			rows.addView(Ui.text(c, "Opens here · stays with its book", 12f, Ui.MUTED).apply { setPadding(Ui.dp(c, 2f), 0, 0, Ui.dp(c, 8f)) })
			others.forEach { nb ->
				val selected = nb.id == (mapped ?: noteNb?.id)
				val forBook = Files.prettyName(nb.bookKey.substringBeforeLast('|'))
				val folderLabel = notebookFolderLabel(nb)
				val sub = if (selected) (if (forSend) "Suggested for this book" else "Current notebook") else "For " + forBook + if (folderLabel.isNotBlank()) " · " + folderLabel else ""
				rowFor(nb, sub, selected) { openHere(nb) }
			}
		}
		val subjectFirst = Store.subjectNotebooks(c)
		val creations = if (subjectFirst) listOf("Create notebook in subject…" to true, "Create new notebook" to false)
		else listOf("Create new notebook" to false, "Create notebook in subject…" to true)
		creations.forEach { (label, subj) -> action(label, if (subj) R.drawable.ic_folder else R.drawable.ic_plus) {
			if (subj) askText("Subject notebook", "Name, e.g. Surgery", subject) { make(it, true) }
			else askText("New notebook", "Name", uniqueNotebookName()) { make(it, false) }
		} }
		action("New notebook in a subject folder…", R.drawable.ic_folder) { askText("Subject folder", "Name, e.g. ENT", subject) { folder -> askText("New notebook", "Name", uniqueNotebookName()) { make(it, false, folder) } } }
		val listHeight = minOf((resources.displayMetrics.heightPixels * 0.66f).toInt(), Ui.dp(c, 58f) * (all.size + others.size + 3) + Ui.dp(c, if (others.isNotEmpty()) 92f else 40f))
		card.addView(ScrollView(c).apply { addView(rows) }, Ui.lp(Ui.MATCH, listHeight))
		card.addView(Ui.text(c, "CLOSE", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.END
			minHeight = Ui.dp(c, 40f)
			setPadding(0, Ui.dp(c, 8f), 0, 0)
			isClickable = true
			setOnClickListener { picker?.dismiss() }
		})
		picker = AlertDialog.Builder(c, Ui.dialogStyle(c)).setView(card).create()
		picker?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
		picker?.show()
	}

	/** Rename or delete one notebook directly from its row in the picker. */
	private fun notebookRowMenu(anchor: View, nb: Store.Notebook, picker: AlertDialog?) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Rename notebook…")
		m.menu.add(0, 2, 1, "Delete notebook…")
		m.setOnMenuItemClickListener { item ->
			picker?.dismiss()
			when (item.itemId) {
				1 -> askText("Rename notebook", "Name", nb.name) { renameNotebook(nb, it) }
				2 -> deleteNotebook(nb)
			}
			true
		}
		m.show()
	}

	private fun askText(title: String, hint: String, value: String, ok: (String) -> Unit) {
		val c = this
		val e = Ui.styleEditText(EditText(c)).apply { this.hint = hint; setText(value); setSingleLine(); setSelection(text.length) }
		val pad = LinearLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle(title).setView(pad)
			.setPositiveButton("OK") { _, _ -> val s = e.text.toString().trim(); if (s.isNotEmpty()) ok(s) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Shows notebook [nb] (opens its file if another notebook, or none, was open). */
	private fun showNotebook(nb: Store.Notebook, then: (() -> Unit)? = null, page: Int = -1) {
		if (notebookClosing) {
			afterNotebookClosed.add { showNotebook(nb, then, page) }
			if (!notebookSaveToastShown) { notebookSaveToastShown = true; toast("Saving notebook…") }
			return
		}
		Store.setLastNotebookId(this, nb.id)
		Thread { Notebooks.sweepStale(applicationContext) }.start()
		val have = noteDoc
		if (have != null && noteNb?.id == nb.id && have.engine != null) {
			showNotebookPane()
			if (page >= 0) notePages.goToPage(page)
			if (have.opened) { activateNotebook(); then?.invoke() }
			return
		}
		val tabDoc = tabDocForNotebook(nb)
		if (tabDoc != null) { promptNotebookAlreadyInTab(nb, tabDoc, then, page); return }
		// Second line of defence: the file's engine lock is held (its tab wasn't recognised
		// above) — prompt the same way instead of showing a pane that waits on the lock (black).
		val nbFile = try { Notebooks.file(this, nb.id) } catch (_: Throwable) { null }
		if (nbFile != null && PdfEngine.notebookOpenElsewhere(nbFile)) { promptNotebookAlreadyInTab(nb, null, then, page); return }
		shutNotebook {
			val f = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { toast("Could not locate this notebook: ${t.message}"); return@shutNotebook }
			if (!f.isFile || f.length() <= 0L) { toast("Notebook file is missing or empty; it was not replaced"); return@shutNotebook }
			val u = Uri.fromFile(f)
			val d = Doc(u)
			d.notebookId = nb.id
			if (page >= 0) nb.page = page
			d.book = Book(f.name + "|" + f.length(), u.toString(), f.name, f.length(), page = nb.page)
			noteDoc = d
			noteNb = nb
			if (::nbChipName.isInitialized) nbChipName.text = nb.name
			val e = PdfEngine(applicationContext)
			d.engine = e
			showNotebookPane()
			e.open(u) { r ->
				if (d.engine !== e) return@open
				if (destroying || isFinishing) return@open
				if (!r.ok) { toast("Could not open the notebook: " + (r.error ?: "")); closeNotebook(); return@open }
				d.opened = true
				val b = d.book ?: return@open
				b.pages = r.pages
				if (b.page >= r.pages) b.page = r.pages - 1
				notePages.setPageColour(Color.WHITE)
				notePages.show(e, maxOf(0, b.page), 0f, null, Store.SCROLL, false)
				updateNotebookFoot()
				activateNotebook()
				then?.invoke()
			}
		}
	}

	/** Highlights a notebook's tab chip briefly and scrolls it into view. */
	private fun highlightNotebookTab(d: Doc) {
		highlightedTabId = d.notebookTabId
		renderTabs()
		val idx = docs.indexOf(d)
		if (idx >= 0) tabRow.post { tabRow.getChildAt(idx)?.let { tabScroll.requestChildRectangleOnScreen(tabRow, android.graphics.Rect(it.left, it.top, it.right, it.bottom), false) } }
		main.postDelayed({ if (highlightedTabId == d.notebookTabId) { highlightedTabId = null; renderTabs() } }, 1800)
	}

	/** The tab Doc showing notebook [nb], if any — by its detected notebook id, or by file path
	 * (a tab opened via a non-file URI misses the id detection in [Doc.init]). Never the pane doc. */
	private fun tabDocForNotebook(nb: Store.Notebook): Doc? {
		val target = try { Notebooks.file(this, nb.id).canonicalPath } catch (_: Throwable) { null }
		return docs.firstOrNull { d ->
			d !== noteDoc && (d.notebookTabId == nb.id || (target != null && d.uri.scheme == "file" && try { java.io.File(d.uri.path ?: "").canonicalPath == target } catch (_: Throwable) { false }))
		}
	}

	/** The notebook to open floating is already open as a tab: prompt instead of starting a second engine for the same file. */
	private fun promptNotebookAlreadyInTab(nb: Store.Notebook, tabDoc: Doc?, then: (() -> Unit)?, page: Int) {
		if (tabDoc != null) highlightNotebookTab(tabDoc)
		val items = ArrayList<String>()
		if (tabDoc != null) { items.add("Switch to tab"); items.add("Revert to floating") }
		items.add("Open new notebook…")
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle(nb.name + " is already open in a tab")
			.setMessage(if (tabDoc != null) "Opening it here as well can't work while its tab is open. Switch to its tab, revert to floating (closes the tab first), or open a new notebook instead."
				else "This notebook is already open elsewhere, so opening it here as well can't work. Open a new notebook instead, or close its tab and try again.")
			.setItems(items.toTypedArray()) { _, w ->
				when (items[w]) {
					"Switch to tab" -> {
						if (tabDoc != null) {
							if (page >= 0) tabDoc.book?.page = page
							then?.invoke()
							activate(tabDoc)
						}
					}
					"Revert to floating" -> if (tabDoc != null) revertNotebookTabToFloating(nb, tabDoc, then, page)
					else -> {
						val b = bookDoc()?.book
						if (b == null) toast("Open a PDF first") else chooseNotebook(b, null)
					}
				}
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** "Revert to floating": save the notebook's tab, close it, then open the notebook in the pane. */
	private fun revertNotebookTabToFloating(nb: Store.Notebook, tabDoc: Doc, then: (() -> Unit)?, page: Int) {
		if (docs.size <= 1) { toast("Open a book tab first, then revert to floating"); return }
		saveDoc(tabDoc, force = true) { err ->
			if (err != null) { toast("Notebook not closed: $err"); return@saveDoc }
			closeTab(tabDoc)
			showNotebook(nb, then, page)
		}
	}

	private fun showNotebookPane() {
		closePopup()
		nbBubble?.visibility = View.GONE
		// Opening a notebook suspends transient tool modes/strips so nothing stays live underneath it.
		if (tool != Tool.NONE) setTool(Tool.NONE)
		if (!noteFloat && panel.visibility == View.VISIBLE) closePanel()
		notePages.resumePreviews()
		if (noteBox.visibility != View.VISIBLE) {
			noteBox.visibility = View.VISIBLE
			noteBox.alpha = 0f
			noteBox.translationX = if (noteFloat) noteBox.translationX else 0f
			NotebookMotion.reveal(this, noteBox, 220)
		}
		updateNotebookBar()
		markNotebookFocus()
		root.post { placeNotebookPane() }
		showBars(true)
	}

	/** Saves and closes the open notebook file (the pane stays), then runs [then]. */
	/** Runs intents queued while a notebook was closing (after the current close's own callback). */
	private fun drainAfterNotebookClosed() {
		notebookSaveToastShown = false
		if (afterNotebookClosed.isEmpty()) return
		val pending = afterNotebookClosed.toList(); afterNotebookClosed.clear()
		pending.forEach { it() }
	}

	private fun shutNotebook(then: () -> Unit) {
		if (notebookClosing) { afterNotebookClosed.add(then); return }
		if (notebookExportPreparing) { toast("Preparing notebook export; try again shortly"); return }
		val d = noteDoc
		if (d == null) { then(); return }
		if (notesActive) focusPane(false)
		val nb = noteNb
		if (nb != null && d.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) }
		val e = d.engine
		main.removeCallbacks(d.autosave)
		fun finishClose() {
			notePages.clearAll()
			noteDoc = null; noteNb = null
			d.engine = null
			fun closed() { notebookClosing = false; notePages.readOnly = false; if (!destroying) { then(); drainAfterNotebookClosed() } }
			if (e == null) closed() else e.close { closed() }
		}
		notebookClosing = true
		if (e == null || !d.opened) { finishClose(); return }
		notePages.readOnly = true
		// A normal-priority save runs after already queued text edits, even before dirty reaches UI.
		saveDoc(d, force = true, compact = true) { err ->
			if (err != null) {
				notebookClosing = false; notePages.readOnly = false
				e.log("notebook save failed: $err"); toast("Notebook not closed: $err"); showNotebookPane()
				if (!destroying) drainAfterNotebookClosed()
			} else finishClose()
		}
	}

	private fun closeNotebook() {
		if (notebookExportPreparing) { toast("Preparing notebook export; try again shortly"); return }
		if (notesActive) focusPane(false)
		hideSelBar()
		shutNotebook { }
		noteBox.visibility = View.GONE
		nbBubble?.visibility = View.GONE
		noteBox.alpha = 1f
		placeNotebookPane()
		updateNotebookBar()
	}

	/* ----- the notebook's menu ----- */

	private fun syncNotebookPublic(id: String, snapshot: java.io.File) {
		Notebooks.enqueueSync(applicationContext,id,snapshot) { error ->
			main.post { if (!destroying && !isFinishing && error != null) toast("Notebook saved locally; folder sync failed: $error") }
		}
	}

	/** Applies a placement from the header icon or Settings sync and persists it — one pref, no session-only state. */
	private fun applyNotebookPlacement(v: Int) {
		notePlace = v; defaultNotePlace = v
		Store.setNotebookPlacement(this, v)
		placeNotebookPane(); updateNotebookBar()
		if (::nbPlaceBtn.isInitialized) { nbPlaceBtn.setImageResource(placeIconRes(v)); nbPlaceBtn.contentDescription = placeDesc(v) }
		toast(when (v) { Store.PLACE_BOTTOM -> "Docked below the book"; Store.PLACE_RIGHT -> "Docked beside the book"; else -> "Floating over the book" })
	}

	private fun placeIconRes(v: Int) = when (v) {
		Store.PLACE_RIGHT -> R.drawable.ic_place_right
		Store.PLACE_BOTTOM -> R.drawable.ic_place_below
		else -> R.drawable.ic_place_float
	}

	private fun placeDesc(v: Int) = when (v) {
		Store.PLACE_RIGHT -> "Notebook docked right — tap to dock below, long-press to choose"
		Store.PLACE_BOTTOM -> "Notebook docked below — tap to float, long-press to choose"
		else -> "Notebook floating — tap to dock right, long-press to choose"
	}

	/** Next placement for the header icon's tap cycle (dock-right skipped on phone widths). */
	private fun nextNotebookPlacement(): Int {
		val canRight = resources.displayMetrics.widthPixels >= Ui.dp(this, 480f)
		return when (notePlace) {
			Store.PLACE_FLOAT -> if (canRight) Store.PLACE_RIGHT else Store.PLACE_BOTTOM
			Store.PLACE_RIGHT -> Store.PLACE_BOTTOM
			else -> Store.PLACE_FLOAT
		}
	}

	/** Long-press picker for the placement icon: three icon rows, current one ticked. */
	private fun showPlacementPicker(anchor: View) {
		val c = this
		var dlg: android.app.AlertDialog? = null
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 14f), Ui.dp(c, 18f), Ui.dp(c, 10f))
		}
		card.addView(Ui.text(c, "Notebook placement", 17f, Ui.INK, Ui.SERIF).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		val canRight = resources.displayMetrics.widthPixels >= Ui.dp(c, 480f)
		val opts = ArrayList<Triple<Int, String, Int>>()
		opts.add(Triple(Store.PLACE_FLOAT, "Float over book", R.drawable.ic_place_float))
		if (canRight) opts.add(Triple(Store.PLACE_RIGHT, "Dock right", R.drawable.ic_place_right))
		opts.add(Triple(Store.PLACE_BOTTOM, "Dock below", R.drawable.ic_place_below))
		for ((v, label, icon) in opts) {
			val on = v == notePlace
			card.addView(LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
				minimumHeight = Ui.dp(c, 54f)
				background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
				isClickable = true
				setOnClickListener { dlg?.dismiss(); applyNotebookPlacement(v) }
				addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.INK) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				addView(Ui.text(c, label, 14.5f, Ui.INK, Ui.SANS_MEDIUM), Ui.lp(0, Ui.WRAP, 1f))
				if (on) addView(Ui.text(c, "✓", 15f, Ui.ACCENT, Ui.SANS_MEDIUM))
			}, Ui.lp(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		dlg = android.app.AlertDialog.Builder(c, Ui.dialogStyle(c)).setView(card).create()
		dlg?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
		dlg?.show()
	}

	/**
	 * Deliberately short: notebooks autosave continuously (no Save/close or Export
	 * copy), and storage folder/direct typing live in Settings. Placement lives on
	 * the header icon (same pref as Settings). Layout/Panel stay in the book
	 * bar, which never swaps away — at any width.
	 */
	private fun notebookMenu(anchor: View) {
		val nb = noteNb ?: return
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 9, 0, "Rename notebook…")
		m.menu.add(0, 12, 1, "Delete notebook…")
		m.menu.add(0, 2, 2, "Delete this page")
		m.menu.add(0, 6, 3, "Share PDF")
		m.menu.add(0, 21, 4, "Paste pages…").isEnabled = pageClipboard != null
		m.menu.add(0, 22, 5, "Pages…")
		m.menu.add(0, 20, 6, "Open in main tab")
		m.menu.add(0, 13, 7, "Notebook settings")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				2 -> deleteNotebookPage()
				6 -> notebookReady { snapshot -> sharePdf(nb,snapshot) }
				9 -> askText("Rename notebook", "Name", nb.name) { s -> renameNotebook(nb, s) }
				12 -> deleteNotebook(nb)
				13 -> startActivity(Intent(this, SettingsActivity::class.java).putExtra("notebook_section", true))
				21 -> pageClipboard?.let { clip -> showPageTargetPopup("paste", clip.uri, clip.pages) }
				22 -> { focusPane(true); pagesSelecting = true; openPanel(P_PAGES) }
				20 -> {
					val f = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { toast("Could not locate this notebook: ${t.message}"); null }
					if (f != null) {
						val u = Uri.fromFile(f)
						shutNotebook {
							noteBox.visibility = View.GONE; noteBox.alpha = 1f
							placeNotebookPane(); updateNotebookBar()
							openTab(u)
						}
					}
				}
			}
			true
		}
		m.show()
	}

	/** Deletes a notebook after confirmation: close/save first, then remove local and shared copies. */
	private fun deleteNotebook(nb: Store.Notebook) {
		val c = this
		val usedBy = Store.notebooks(c).count { it.id != nb.id && it.bookKey.isNotBlank() && Store.notebookFor(c, it.bookKey) == nb.id }
		val message = if (nb.subject || usedBy > 1)
			"This subject notebook is used by several books. Its notes and its copy in Indexium Notebooks will be removed."
		else "Its notes and its copy in Indexium Notebooks will be removed."
		AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Delete “${nb.name}”?")
			.setMessage(message)
			.setPositiveButton("Delete") { _, _ ->
				val wasOpen = noteNb?.id == nb.id
				fun remove() {
					Thread {
						var err: String? = null
						try {
							val app = applicationContext
							val f = try { Notebooks.file(app, nb.id) } catch (_: Throwable) { null }
							if (f != null && f.isFile && !f.delete()) throw java.io.IOException("Could not delete the notebook file")
							val np = app.getSharedPreferences("notebook_public", MODE_PRIVATE)
							val uri = np.getString("file:" + nb.id, null)?.let { Uri.parse(it) }
							if (uri != null) try { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) } catch (_: Throwable) { }
							np.edit().remove("file:" + nb.id).apply()
							Store.setNotebooks(app, Store.notebooks(app).filter { it.id != nb.id })
							val prefs = app.getSharedPreferences("margin", MODE_PRIVATE)
							for (k in prefs.all.filter { it.key.startsWith("nbFor:") && it.value == nb.id }.map { it.key }) prefs.edit().remove(k).apply()
							Store.dropMarksFor(app, nb.id)
						} catch (t: Throwable) { err = t.message ?: t.toString() }
						main.post {
							if (err != null) toast("Could not delete notebook: $err")
							else {
								toast("Notebook deleted")
								if (wasOpen) closeNotebook()
							}
						}
					}.start()
				}
				if (wasOpen) shutNotebook { remove() } else remove()
			}
			.setNegativeButton("Cancel", null).show()
	}

	/**
	 * Save and close MuPDF before changing the actual PDF filename; then reopen
	 * the same ID — but only if it was the open notebook. Renaming from the
	 * picker must not switch notebooks or pop one open, and the async result
	 * must never touch views if the activity has moved on meanwhile.
	 */
	private fun renameNotebook(nb: Store.Notebook, newName: String) {
		val wasOpen = noteNb?.id == nb.id
		shutNotebook {
			Thread {
				var err: String? = null
				try { Notebooks.rename(applicationContext, nb.id, newName); Notebooks.queueClosedSnapshot(applicationContext,nb.id) }
				catch (t: Throwable) { err = t.message ?: t.toString() }
				main.post {
					if (!destroying && !isFinishing) {
						if (err != null) toast("Could not rename notebook: $err")
						else toast("Notebook renamed")
						val fresh = Store.notebooks(this).firstOrNull { it.id == nb.id }
						if (fresh != null && ::nbChipName.isInitialized) nbChipName.text = fresh.name
						if (notesActive && fresh != null) titleView.text = fresh.name
						if (wasOpen) showNotebook(fresh ?: nb)
						else updateNotebookBar()
					}
				}
			}.start()
		}
	}

	/** Saves the notebook file, then runs [then]. */
	private fun notebookReady(then: (java.io.File) -> Unit) {
		val d = noteDoc ?: return
		val e = d.engine ?: return
		if (notebookExportPreparing || notebookClosing) { toast("Notebook is busy"); return }
		notebookExportPreparing = true
		if (notesActive && editor.visibility == View.VISIBLE) closeEditor(true)
		saveDoc(d, force = true) { err ->
			if (err != null) { notebookExportPreparing = false; toast("Could not save the notebook: $err") }
			else e.snapshotSaved { snapshot,error ->
				notebookExportPreparing = false
				if (snapshot == null) toast("Could not create PDF snapshot: $error")
				else if (destroying) snapshot.delete()
				else then(snapshot)
			}
		}
	}

	private fun notebookText(nb: Store.Notebook, done: (String) -> Unit) {
		Thread {
			val t = try { Notebooks.text(applicationContext, nb.id, nb.name) } catch (e: Throwable) { null }
			main.post { if (t == null) toast("Could not read the notebook") else done(t) }
		}.start()
	}

	private fun sharePdf(nb: Store.Notebook, snapshot: java.io.File) {
		try {
			val dir = ShareProvider.dir(this)
			dir.listFiles()?.filter { it.name.startsWith("notebook-share-") && System.currentTimeMillis()-it.lastModified() > 24L*60*60*1000 }?.forEach { it.delete() }
			val f = java.io.File.createTempFile("notebook-share-", ".pdf", dir)
			snapshot.copyTo(f,true); Notebooks.verifyPdf(f)
			val u = ShareProvider.uriFor(this, f)
			val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			startActivity(Intent.createChooser(i, "Share " + nb.name))
		} catch (t: Throwable) { toast("Could not share: " + (t.message ?: t)) }
		finally { snapshot.delete() }
	}

	/** What the file pickers for saving the notebook returned. */
	private fun notebookSaved(req: Int, u: Uri) {
		val nb = noteNb ?: return
		val app = applicationContext
		toast("Saving…")
		Thread {
			var err: String? = null
			try {
				when (req) {
					REQ_NB_TEXT -> contentResolver.openOutputStream(u, "wt")?.use { it.write(Notebooks.text(app, nb.id, nb.name).toByteArray()) } ?: throw java.io.IOException("can't write there")
					REQ_NB_PNG -> {
						val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(u, android.provider.DocumentsContract.getTreeDocumentId(u))
						val base = nb.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
						Notebooks.renderPages(app, nb.id, 1240) { i, bm ->
							val f = android.provider.DocumentsContract.createDocument(contentResolver, dir, "image/png", base + "-p" + (i + 1) + ".png") ?: throw java.io.IOException("can't write there")
							contentResolver.openOutputStream(f)?.use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
						}
					}
				}
			} catch (t: Throwable) { err = t.message ?: t.toString() }
			main.post { toast(if (err == null) "Saved ✓" else "Could not save: $err") }
		}.start()
	}

	/* ----- pages ----- */

	private fun addNotebookPage() = changeNotebookPages(after = notePages.page)

	private fun deleteNotebookPage() {
		val d = noteDoc ?: return
		if ((d.engine?.pageCount ?: 0) <= 1) { toast("A notebook keeps at least one page"); return }
		val p = notePages.page
		AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Delete page " + (p + 1) + "?")
			.setMessage("Everything on this page goes too.")
			.setPositiveButton("Delete") { _, _ -> changeNotebookPages(delete = p) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Adds or deletes a page: the notebook is saved, changed and opened again. */
	private fun changeNotebookPages(after: Int = -1, delete: Int = -1, then: (() -> Unit)? = null) {
		val nb = noteNb ?: return
		val go = if (delete >= 0) maxOf(0, delete - 1) else after + 1
		shutNotebook {
			Thread {
				val err = try { Notebooks.changePages(applicationContext, nb.id, Store.paper(this), after, delete); Notebooks.queueClosedSnapshot(applicationContext,nb.id); null } catch (t: Throwable) { t.message ?: t.toString() }
				main.post {
					if (err != null) toast("Could not change the pages: $err")
					showNotebook(nb, then, go)
				}
			}.start()
		}
	}

	/* ----- taking things into the notebook ----- */

	/** A place in notebook engine [e] for a new piece [h] points tall: under what is on [anchorPage]. */
	private fun nextPlaceFor(e: PdfEngine, anchorPage: Int, h: Float, gap: Float = 12f, done: (Triple<Int, Float, Float>) -> Unit) {
		val p = anchorPage.coerceIn(0, e.pageCount - 1)
		e.annots(p) { list ->
			val bottom = list.filter { !it.hidden && it.type != PDFAnnotation.TYPE_POPUP }.maxOfOrNull { it.rect.bottom } ?: 0f
			val y = maxOf(56f, bottom + gap)
			// No room: on a new page.
			done(if (y + h > Notebooks.H - 40f && bottom > 0f) Triple(-1, 48f, 56f) else Triple(p, 48f, y))
		}
	}

	/** A place in the notebook for a new piece [h] points tall: under what is on the page on screen. */
	private fun nextPlace(h: Float, gap: Float = 12f, done: (Triple<Int, Float, Float>) -> Unit) {
		val e = noteDoc?.engine ?: return
		nextPlaceFor(e, notePages.page, h, gap) { if (noteDoc?.engine === e) done(it) }
	}

	/** Stacking gap under existing pieces: plain lines sit tight. */
	private fun sendGap() = 6f

	/** A notebook's subject-folder label: where it was filed, else its book's subject (Library's grouping); "" when neither is known. */
	private fun notebookFolderLabel(nb: Store.Notebook): String {
		val subs = Store.subjects(this); val learnedWords = Store.learnedWords(this); val aliases = Store.subjectAliases(this); val subjectsOn = Store.subjectsOn(this)
		return nb.folder.ifBlank {
			val origBook = Store.find(this, nb.bookKey) ?: Store.books(this).firstOrNull { it.name == nb.bookKey.substringBeforeLast('|') }
			origBook?.let { Shelf.subjectOf(it, subs, learnedWords, aliases, subjectsOn) }
				?.takeIf { Shelf.canonicalSubject(it, aliases) != Shelf.OTHER } ?: ""
		}
	}

	/** Where a sent piece can go: [doc] null = closed (opens as pane); [inTab] = an open notebook tab. */
	private inner class SendTarget(val nb: Store.Notebook, val doc: Doc?, val inTab: Boolean)

	/** Send candidates for [b], de-duplicated by notebook id: original first, then pane, then tabs; recent only fills an empty list. */
	private fun sendTargets(b: Book): List<SendTarget> {
		val out = ArrayList<SendTarget>(); val seen = HashSet<String>()
		fun add(nb: Store.Notebook?, doc: Doc?, inTab: Boolean) {
			if (nb == null || !seen.add(nb.id)) return
			out.add(SendTarget(nb, doc, inTab))
		}
		val paneDoc = noteDoc?.takeIf { it.opened }
		val paneNb = if (paneDoc != null) noteNb else null
		val tabDocs = docs.filter { it.notebookTabId != null && it !== noteDoc }
		val original = notebookForBook(b)
		if (original != null) {
			val asTab = tabDocs.firstOrNull { it.notebookTabId == original.id }
			if (paneNb?.id == original.id) add(original, paneDoc, false)
			else if (asTab != null) add(original, asTab, true)
			else add(original, null, false)
		}
		add(paneNb, paneDoc, false)
		for (d in tabDocs) add(Store.notebooks(this).firstOrNull { it.id == d.notebookTabId }, d, true)
		if (out.isEmpty()) add(lastOpenedNotebook(), null, false)
		return out
	}

	/** Opens a tab's engine in the background (never startOpen/showLoading: those repaint the shared pages view). */
	private fun ensureTabEngine(d: Doc, attempt: Int = 0, then: (Boolean) -> Unit) {
		val cur = d.engine
		if (cur != null && d.opened) { then(true); return }
		if (cur != null) {
			if (attempt >= 8) { then(false); return }
			main.postDelayed({ ensureTabEngine(d, attempt + 1, then) }, 350); return
		}
		val ne = PdfEngine(applicationContext); d.engine = ne
		ne.open(d.uri) { r ->
			if (d.engine !== ne) { then(false); return@open }
			if (!r.ok || destroying || isFinishing) { d.engine = null; then(false); return@open }
			d.opened = true
			val bk = d.book; bk?.pages = r.pages
			if (bk != null && bk.page >= r.pages) bk.page = r.pages - 1
			d.lastUsed = System.currentTimeMillis()
			then(true)
		}
	}

	/** Places a sent piece into [target] (pane or tab), adding a notebook page first when there is no room. */
	private fun placeInTarget(text: String, pic: Bitmap?, page: Int, rect: RectF?, target: SendTarget, src: Doc, b: Book,
		link: NoteLink, label: String, ex: PdfEngine.Extras, w: Float, est: Float) {
		val d = target.doc ?: return; val nb = target.nb
		fun put(place: Triple<Int, Float, Float>) {
			val e = d.engine ?: return
			if (target.inTab) {
				d.parked?.let { recycle(it) }; d.parked = null
				d.lastUsed = System.currentTimeMillis()
			}
			putInNotebook(d, e, nb, b, text, pic, page, rect, place, label, ex, w)
		}
		val e = d.engine ?: return
		val anchor = if (target.inTab) (d.book?.page ?: nb.page) else notePages.page
		nextPlaceFor(e, anchor, est, sendGap()) { pl ->
			if (d.engine !== e) return@nextPlaceFor
			if (pl.first >= 0) { put(pl); return@nextPlaceFor }
			if (target.inTab) {
				val after = e.pageCount - 1
				// Save and close the tab engine first (pane's shutNotebook pattern), then change
				// pages on the closed file, reopen in the background, and deliver.
				saveDoc(d, force = true, compact = true) { err ->
					if (err != null) { toast("Could not add a page: $err"); return@saveDoc }
					val oe = d.engine; d.engine = null; d.opened = false
					fun reopen() {
						Thread {
							val err2 = try { Notebooks.changePages(applicationContext, nb.id, Store.paper(this), after, -1); Notebooks.queueClosedSnapshot(applicationContext, nb.id); null } catch (t: Throwable) { t.message ?: t.toString() }
							main.post {
								if (err2 != null) { toast("Could not add a page: $err2"); return@post }
								ensureTabEngine(d) { ok ->
									val e2 = d.engine
									if (!ok || e2 == null) return@ensureTabEngine
									nextPlaceFor(e2, e2.pageCount - 1, est, sendGap()) { pl2 -> if (d.engine === e2 && pl2.first >= 0) put(pl2) }
								}
							}
						}.start()
					}
					if (oe == null) reopen() else oe.close { reopen() }
				}
			} else {
				changeNotebookPages(after = e.pageCount - 1) { sendToNotebook(text, pic, page, rect, null, nb.id) }
			}
		}
	}

	/**
	 * The visible source label of a sent piece. Copies always land as plain lines,
	 * so the label stays tiny: page only for the book's own notebook, short book
	 * name for subject/other notebooks. The back-link itself ([NoteLink]) is unchanged.
	 */
	private fun sourceLabel(nb: Store.Notebook, b: Book, page: Int, pic: Boolean): String {
		return if (notebookForBook(b)?.id == nb.id) "↩ p." + (page + 1)
			else "↩ " + Files.prettyName(b.name).substringBefore(' ').take(24) + " · p." + (page + 1)
	}

	/** Delivers a tapped/chosen piece into [target]: a tab in place, the pane in place, or a closed notebook opened as pane. */
	private fun sendToTarget(text: String, pic: Bitmap?, page: Int, rect: RectF?, target: SendTarget) {
		val src = bookDoc() ?: return
		val b = src.book ?: return
		val nb = target.nb
		val link = NoteLink('p', key = b.key, name = b.name, page = page, y = rect?.top ?: 0f, label = placeLabel(src, page), uri = b.uri)
		val label = sourceLabel(nb, b, page, pic != null)
		val ex = PdfEngine.Extras(link, true, null, emptyList(), emptyList(), null)
		val w = Notebooks.W - 72f
		val est = if (pic != null) minOf(300f, w) * pic.height / maxOf(1, pic.width) + 16f else 18f + text.length / 90f * 14f
		fun openAsPane() { showNotebook(nb, then = { sendToNotebook(text, pic, page, rect, null, nb.id) }) }
		val d = target.doc
		if (d == null) { openAsPane(); return }
		if (target.inTab) {
			ensureTabEngine(d) { ok ->
				if (!ok) { toast("Could not open " + nb.name + " (tab) — opened it here instead"); openAsPane() }
				else placeInTarget(text, pic, page, rect, target, src, b, link, label, ex, w, est)
			}
		} else if (!notesOpen()) {
			openAsPane()
		} else {
			placeInTarget(text, pic, page, rect, target, src, b, link, label, ex, w, est)
		}
	}

	/** Chooser listing every send candidate (original first, then pane, then tabs), or make a new one. */
	private fun showSendTargetPopup(b: Book, targets: List<SendTarget>, text: String, pic: Bitmap?, page: Int, rect: RectF?) {
		val c = this
		var dlg: AlertDialog? = null
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 14f), Ui.dp(c, 18f), Ui.dp(c, 10f))
		}
		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		head.addView(ImageView(c).apply { setImageResource(R.drawable.ic_notebook); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 12f) })
		head.addView(Ui.text(c, "Send to notebook", 17f, Ui.INK, Ui.SERIF))
		head.addView(View(c), Ui.lp(0, 1, 1f))
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.MUTED, 36f) { dlg?.dismiss() })
		card.addView(head)
		card.addView(Ui.text(c, "Where should this go?", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 12f)) })
		val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		fun row(title: String, sub: String, icon: Int, highlight: Boolean = false, click: () -> Unit) {
			list.addView(LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
				minimumHeight = Ui.dp(c, 54f)
				background = Ui.ripple(if (highlight) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.round(Ui.CARD, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
				setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
				isClickable = true
				setOnClickListener { dlg?.dismiss(); click() }
				addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				addView(LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					addView(Ui.text(c, title, 14.5f, Ui.INK, Ui.SANS_MEDIUM))
					addView(Ui.text(c, sub, 12f, if (highlight) Ui.ACCENT else Ui.MUTED))
				}, Ui.lp(0, Ui.WRAP, 1f))
			}, Ui.lp(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		fun forSub(nb: Store.Notebook): String {
			if (nb.subject) return "Subject notebook · shared"
			val forBook = Files.prettyName(nb.bookKey.substringBeforeLast('|'))
			val fl = notebookFolderLabel(nb)
			return "For " + forBook + if (fl.isNotBlank()) " · " + fl else ""
		}
		val originalId = notebookForBook(b)?.id
		targets.forEach { t ->
			val nb = t.nb
			val isOriginal = nb.id == originalId
			val sub = when {
				isOriginal && t.inTab -> "Original · For " + Files.prettyName(b.name) + " · open in tab"
				isOriginal && t.doc != null -> "Original · For " + Files.prettyName(b.name) + " · open here"
				isOriginal -> "Original · For " + Files.prettyName(b.name)
				t.inTab -> "Open in tab · " + forSub(nb)
				t.doc != null -> "Open in pane · " + forSub(nb)
				else -> "Opened recently"
			}
			row(nb.name, sub, if (nb.subject) R.drawable.ic_folder else R.drawable.ic_notebook, isOriginal) {
				sendToTarget(text, pic, page, rect, t)
			}
		}
		row("New notebook", "Create one for this book", R.drawable.ic_plus) {
			askText("New notebook", "Name", uniqueNotebookName()) { name -> createNotebook(b, name, false, "") { sendToNotebook(text, pic, page, rect, null, noteNb?.id) } }
		}
		val listHeight = minOf((resources.displayMetrics.heightPixels * 0.66f).toInt(), Ui.dp(c, 58f) * (targets.size + 1) + Ui.dp(c, 12f))
		card.addView(ScrollView(c).apply { addView(list) }, Ui.lp(Ui.MATCH, listHeight))
		card.addView(Ui.text(c, "CLOSE", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.END; minHeight = Ui.dp(c, 40f); setPadding(0, Ui.dp(c, 8f), 0, 0); isClickable = true
			setOnClickListener { dlg?.dismiss() }
		})
		dlg = AlertDialog.Builder(c, Ui.dialogStyle(c)).setView(card).create()
		dlg?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
		dlg?.show()
	}

	/**
	 * Puts a piece from the book into the notebook: [text] (an excerpt) or [pic] (a picture), with a
	 * link back to page [page] (place [rect]) of the book. [at]: where it was dropped (screen), or null.
	 */
	private fun sendToNotebook(text: String, pic: Bitmap?, page: Int, rect: RectF?, at: Pair<Float, Float>? = null, forceTargetId: String? = null) {
		val src = bookDoc() ?: return
		val b = src.book ?: return
		// Target resolution for a tap (at == null). An explicit drop onto the pane
		// (at != null) is itself the choice and never asks. Candidates are the
		// original notebook for this book first, then the pane notebook, then
		// notebooks open as tabs (see sendTargets). Exactly one open candidate
		// — and it is the original, or no original is mapped — sends straight
		// there (pane or tab); otherwise the popup asks, original first.
		if (at == null && forceTargetId == null) {
			val targets = sendTargets(b)
			val original = notebookForBook(b)
			val open = targets.filter { it.doc != null }
			val direct = open.singleOrNull()
			if (direct != null && (original == null || original.id == direct.nb.id)) {
				sendToTarget(text, pic, page, rect, direct); return
			}
			showSendTargetPopup(b, targets, text, pic, page, rect); return
		}
		if (forceTargetId != null && noteNb?.id != forceTargetId) {
			val tabDoc = Store.notebooks(this).firstOrNull { n -> n.id == forceTargetId }?.let { tabDocForNotebook(it) }
			val tabNb = tabDoc?.let { Store.notebooks(this).firstOrNull { n -> n.id == forceTargetId } }
			if (tabDoc != null && tabNb != null) { sendToTarget(text, pic, page, rect, SendTarget(tabNb, tabDoc, true)); return }
		}
		if (!notesOpen() || noteDoc?.opened != true) {
			if (forceTargetId != null) {
				val target = Store.notebooks(this).firstOrNull { it.id == forceTargetId }
				if (target != null) { showNotebook(target, { sendToNotebook(text, pic, page, rect, null, forceTargetId) }); return }
			}
			openNotebook { sendToNotebook(text, pic, page, rect, null, forceTargetId) }; return
		}
		val d = noteDoc ?: return
		val e = d.engine ?: return
		val nb = noteNb ?: return
		val link = NoteLink('p', key = b.key, name = b.name, page = page, y = rect?.top ?: 0f, label = placeLabel(src, page), uri = b.uri)
		val label = sourceLabel(nb, b, page, pic != null)
		val ex = PdfEngine.Extras(link, true, null, emptyList(), emptyList(), null)
		val w = Notebooks.W - 72f
		val est = if (pic != null) minOf(300f, w) * pic.height / maxOf(1, pic.width) + 16f else 18f + text.length / 90f * 14f
		val dropped = at?.let { notePages.pointAtScreen(it.first, it.second) }?.let { (p, x, y) -> Triple(p, x.coerceIn(20f, Notebooks.W - 120f), y.coerceIn(20f, Notebooks.H - 40f)) }
		if (dropped == null) {
			nextPlace(est, sendGap()) { pl ->
				if (pl.first < 0) changeNotebookPages(after = e.pageCount - 1) { sendToNotebook(text, pic, page, rect, null, forceTargetId) }
				else putInNotebook(d, e, nb, b, text, pic, page, rect, pl, label, ex, w)
			}
			return
		}
		putInNotebook(d, e, nb, b, text, pic, page, rect, dropped, label, ex, w)
	}

	private fun putInNotebook(d: Doc, e: PdfEngine, nb: Store.Notebook, b: Book, text: String, pic: Bitmap?, page: Int, rect: RectF?,
		place: Triple<Int, Float, Float>, label: String, ex: PdfEngine.Extras, w: Float) {
		val (np, x, y) = place
		fun done(list: List<PdfEngine.Annot>?, id: Int) {
			edited(d, np, list, "Added to " + nb.name, { nid ->
				if (nid != 0) {
					val fy = ((y - 40f) / Notebooks.H).coerceIn(0f, 0.9f)
					if (d === noteDoc) notePages.goToPage(np, fy)
					else if (d === cur) mainPages.goToPage(np, fy)
					else { d.book?.page = np; nb.page = np }
				}
			}, id)
			if (list != null && rect != null) {
				Store.addMark(this, b.name, Store.Mark(page, rect, nb.id, np, y))
				loadMarks()
			}
		}
		// Copies always land as plain lines with a tiny source line.
		if (pic != null) {
			val long = if (pic.width >= pic.height) minOf(300f, Notebooks.W - x - 30f) else minOf(260f, Notebooks.H - y - 40f)
			e.addPicture(np, x, y, Art.jpeg(pic), pic.width, pic.height, long, label, ex, Art.PLAIN_SRC) { list, id -> done(list, id) }
		} else {
			// Auto-size the excerpt to the notebook page width (36pt margins) from wherever it lands.
			val effW = (Notebooks.W - 36f - x).coerceAtLeast(90f)
			val o = Obj(Obj.TEXTBOX, RectF(x, y, minOf(Notebooks.W - 36f, x + effW), y + 20f), color = NOTE_COLOUR, design = Art.PLAIN_SRC, label = label)
			o.style = TextStyle(Art.INK, false, false, 11)
			o.text = text.trim()
			e.addObj(np, o, emptyList(), ex) { list, id -> done(list, id) }
		}
	}

	/** The corner marks on the book's pages: places taken into a notebook. */
	private fun loadMarks() {
		val b = bookDoc()?.book
		if (b == null) { mainPages.marks = emptyList(); return }
		val ms = Store.marks(this, b.name)
		mainPages.marks = ms.map { Pair(it.page, it.rect) }
		mainPages.onMarkTap = { i ->
			val m = Store.marks(this, b.name).getOrNull(i)
			val nb = m?.let { x -> Store.notebooks(this).firstOrNull { it.id == x.nb } }
			if (m != null && nb != null && Notebooks.file(this, nb.id).exists()) {
				showNotebook(nb, { notePages.goToPage(m.nbPage, ((m.nbY - 40f) / Notebooks.H).coerceIn(0f, 0.9f)) }, m.nbPage)
			} else toast("That notebook is gone")
		}
	}

	/* ----- dragging a piece to the notebook ----- */

	private var dragCard: View? = null

	/**
	 * A bar button that can be tapped (the piece goes under what is in the notebook) or dragged
	 * onto the notebook (it goes where the finger lets go). [preview] makes the card shown while dragging.
	 */
	private fun dragButton(res: Int, preview: () -> View?, drop: (Pair<Float, Float>?) -> Unit): View {
		val v = ImageView(this).apply {
			setImageResource(res)
			scaleType = ImageView.ScaleType.CENTER
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		}
		var x0 = 0f; var y0 = 0f; var dragging = false
		val slop = Ui.dpf(this, 10f)
		v.setOnTouchListener { _, ev ->
			val loc = IntArray(2); root.getLocationOnScreen(loc)
			val x = ev.rawX - loc[0]; val y = ev.rawY - loc[1]
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { x0 = x; y0 = y; dragging = false; v.isPressed = true; v.parent?.requestDisallowInterceptTouchEvent(true) }
				android.view.MotionEvent.ACTION_MOVE -> {
					if (!dragging && Math.hypot((x - x0).toDouble(), (y - y0).toDouble()) > slop) {
						val card = preview()
						if (card != null) {
							dragging = true
							dragCard = card
							card.alpha = 0.95f
							root.addView(card, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
							selScroll.visibility = View.INVISIBLE
						}
					}
					if (dragging) {
						val card = dragCard ?: return@setOnTouchListener true
						card.translationX = x - Ui.dpf(this, 24f); card.translationY = y - Ui.dpf(this, 20f)
						dropHint(overNotebook(x, y))
					}
				}
				android.view.MotionEvent.ACTION_UP -> {
					v.parent?.requestDisallowInterceptTouchEvent(false)
					v.isPressed = false
					if (dragging) {
						dragCard?.let { root.removeView(it) }; dragCard = null
						dropHint(false)
						if (notesOpen() && overNotebook(x, y)) drop(Pair(x, y))
						else { selScroll.visibility = View.VISIBLE; toast(if (notesOpen()) "Let go over the notebook" else "Tap to send it to the notebook") }
					} else drop(null)
				}
				android.view.MotionEvent.ACTION_CANCEL -> { v.parent?.requestDisallowInterceptTouchEvent(false); v.isPressed = false; dragCard?.let { root.removeView(it) }; dragCard = null; dropHint(false); selScroll.visibility = View.VISIBLE }
			}
			true
		}
		return v
	}

	private fun overNotebook(x: Float, y: Float): Boolean {
		if (!notesOpen()) return false
		val r = RectF(notePages.screenDx, notePages.screenDy, notePages.screenDx + notePages.width, notePages.screenDy + notePages.height)
		return r.contains(x, y)
	}

	private fun dropHint(on: Boolean) {
		if (!::noteBox.isInitialized) return
		if (android.os.Build.VERSION.SDK_INT >= 23) noteBox.foreground = if (on) Ui.round(Color.TRANSPARENT, 0f, Ui.dp(this, 3f), Ui.ACCENT) else null
	}

	/** The card that follows the finger: the first words (or a small picture) with a bar down its side. */
	private fun pieceCard(text: String, pic: Bitmap?): View {
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			background = Ui.round(Ui.CARD, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE)
			elevation = Ui.dpf(c, 8f)
			setPadding(Ui.dp(c, 5f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
		}
		card.addView(View(c).apply { background = Ui.round(NOTE_COLOUR, Ui.dpf(c, 3f)) }, LinearLayout.LayoutParams(Ui.dp(c, 3f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 8f) })
		val details = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		details.addView(Ui.text(c, if (pic != null) "IMAGE EXCERPT" else "TEXT EXCERPT", 10f, NOTE_COLOUR, Ui.SANS_MEDIUM))
		if (pic != null) {
			val scale = Ui.dpf(c, 120f) / maxOf(pic.width, pic.height)
			details.addView(ImageView(c).apply { setImageBitmap(pic) }, LinearLayout.LayoutParams(maxOf(1, (pic.width * scale).toInt()), maxOf(1, (pic.height * scale).toInt())))
		} else details.addView(Ui.text(c, text.trim().take(140), 13f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 225f); setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 4f)) })
		val page = pages.selection?.page ?: pages.selectedAnnot?.first ?: pages.page
		val name = bookDoc()?.book?.name?.let { Files.prettyName(it) } ?: "PDF"
		details.addView(Ui.text(c, "↩ " + name.take(24) + " · p." + (page + 1), 11f, Ui.MUTED).apply { setSingleLine(); maxWidth = Ui.dp(c, 225f); ellipsize = TextUtils.TruncateAt.END })
		card.addView(details)
		return card
	}

	/** Sends the selected text to the notebook. */
	private fun selectionToNotebook(at: Pair<Float, Float>?) {
		val sel = pages.selection ?: return
		val text = pages.selectionText()
		val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
		for (q in pages.selectionQuads()) for (k in 0 until 4) r.union(q[k * 2], q[k * 2 + 1])
		pages.clearSelection()
		if (text.isBlank()) return
		sendToNotebook(text, null, sel.page, if (r.left <= r.right) r else null, at)
	}

	/** Sends the selected highlight's words to the notebook. */
	private fun highlightToNotebook(at: Pair<Float, Float>?) {
		val (p, an) = pages.selectedAnnot ?: return
		val text = pages.annotText().ifBlank { an.contents }
		pages.clearSelection()
		if (text.isBlank()) { toast("No words under this highlight"); return }
		sendToNotebook(text, null, p, RectF(an.rect), at)
	}

	/* ---------- leaving ---------- */

	private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }

	private fun goLibrary() {
		if (noteDoc != null) {
			if (!notebookClosing) shutNotebook { goLibrary() }
			return
		}
		startActivity(Intent(this, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
		finish()
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed() {
		// Topmost layer first: overlay/popup/editor, then the side panel and notebook (they sit on top), then transient tool/selection state.
		val ov = overlay
		if (ov != null) { root.removeView(ov); overlay = null; refreshFloatingCapture(); return }
		if (popupBox != null) { closePopup(); return }
		if (editor.visibility == View.VISIBLE) { closeEditor(inline != null || notesActive); return }
		if (panel.visibility == View.VISIBLE) { closePanel(); return }
		if (notesOpen()) { hideNotebook(); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (pages.selection != null || pages.selectedAnnot != null) { pages.clearSelection(); return }
		if (tool != Tool.NONE) { setTool(Tool.NONE); return }
		goLibrary()
	}

	override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
		// ESC behaves like BACK (on phone-sized windows / external keyboards): close the topmost layer only.
		if (keyCode == KeyEvent.KEYCODE_ESCAPE) { onBackPressed(); return true }
		if (editor.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
		when (keyCode) {
			KeyEvent.KEYCODE_VOLUME_DOWN -> if (Store.volumeTurn(this)) { pages.pageBy(1); return true }
			KeyEvent.KEYCODE_VOLUME_UP -> if (Store.volumeTurn(this)) { pages.pageBy(-1); return true }
			KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { pages.pageBy(1); return true }
			KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { pages.pageBy(-1); return true }
			KeyEvent.KEYCODE_Z -> if (event?.isCtrlPressed == true) { undo(event.isShiftPressed); return true }
			KeyEvent.KEYCODE_TAB -> if (event?.isCtrlPressed == true && docs.size > 1) {
				val i = docs.indexOf(cur)
				val n = if (event.isShiftPressed) (i - 1 + docs.size) % docs.size else (i + 1) % docs.size
				activate(docs[n]); return true
			}
		}
		return super.onKeyDown(keyCode, event)
	}

	override fun onPause() {
		super.onPause()
		if (notesActive && editor.visibility == View.VISIBLE && pendingPicture == null && !noteFilePickerOpen) closeEditor(true)
		noteDoc?.let { nd -> if (nd.opened && !notebookClosing) saveDoc(nd, force = true) { err -> if (err != null) toast("Notebook save failed: $err") }; noteNb?.let { nb -> if (nd.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) } } }
		val d = bookDoc()
		if (d != null && d.opened) d.book?.page = mainPages.page
		if (Store.orientPerBook(this)) cur?.let { Store.setBookOrientation(this, orientKey(it), resources.configuration.orientation) }
		val pauseBooks = ArrayList<Book>()
		for (x in docs) {
			x.book?.let { b -> if (x.totalNotes >= 0) b.notes = x.totalNotes; pauseBooks.add(b) }
			if (x.engine?.dirty == true) saveDoc(x)
		}
		if (pauseBooks.isNotEmpty()) Store.putAll(this, pauseBooks)
		saveTabs()
	}

	override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
		super.onConfigurationChanged(newConfig)
		if (Store.orientPerBook(this)) cur?.let { Store.setBookOrientation(this, orientKey(it), newConfig.orientation) }
		// System light/dark flip (uiMode is handled here, manifest): if the resolved
		// palette changed, save dirty work then recreate — the old views cannot recolour.
		if (Ui.isDark(this) != appliedDark) {
			cur?.let { d -> if (d.engine?.dirty == true) saveDoc(d) }
			Ui.applyTheme(this)
			recreate()
			return
		}
		// Do not close/reopen panes (which changes focus or commits editors).
		topWrap.animate().cancel(); bottomBar.animate().cancel(); slider.animate().cancel()
		root.requestLayout()
		val observer = root.viewTreeObserver
		observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
			override fun onGlobalLayout() {
				if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(this)
				if (isDestroyed) return
				applyLayoutStyle()
				if (panel.visibility == View.VISIBLE) placePanel()
				if (panel.visibility == View.VISIBLE && panelTab == P_PAGES && fresh()) showPanelTab(P_PAGES)
				fillToolStrip()
				// New width: pick the dock's full/short labels for it again.
				buildDock()
				placeDock()
				applyBarGeometry()
				placeNotebookPane()
				placeFloatingCapture()
				updateNotebookBar()
				if (editor.visibility == View.VISIBLE) {
					val ep = editor.layoutParams as FrameLayout.LayoutParams
					ep.width = minOf(Ui.dp(this@ReaderActivity, 600f), maxOf(1, root.width - Ui.dp(this@ReaderActivity, 16f)))
					editor.layoutParams = ep
					positionEditor(); layoutInline()
				}
				popupBox?.let { v ->
					val lp = v.layoutParams as FrameLayout.LayoutParams
					lp.width = minOf(lp.width, root.width); lp.height = minOf(lp.height, root.height)
					lp.leftMargin = lp.leftMargin.coerceIn(0, maxOf(0, root.width - lp.width))
					lp.topMargin = lp.topMargin.coerceIn(0, maxOf(0, root.height - lp.height)); v.layoutParams = lp
				}
				updateSelBar()
				root.post { if (!isDestroyed) { applyBarGeometry(); placeNotebookPane(); placeFloatingCapture(); updateNotebookBar() } }
			}
		})
	}

	override fun onTrimMemory(level: Int) {
		super.onTrimMemory(level)
		if (level >= TRIM_MEMORY_RUNNING_LOW) {
			mainPages.trim(); notePages.trim()
			for (d in docs) { d.pageThumbs.evictAll(); if (d !== cur) { d.parked?.let { recycle(it) }; d.parked = null } }
		}
	}

	override fun onDestroy() {
		if (::editor.isInitialized && notesActive && editor.visibility == View.VISIBLE) closeEditor(true)
		destroying = true
		closePopup()
		main.removeCallbacksAndMessages(null)
		noteDoc?.let { d ->
			d.engine?.let { e ->
				// The engine's own Handler/worker outlives this Activity. Drain even if a save
				// had already been waiting on a removed Activity runnable.
				if (d.opened) {
					d.saving = false; d.saveWaiters.clear()
					e.saveAndClose(d.notebookId) { err ->
						if (err != null) {
							e.log("Final notebook save failed: $err")
							Toast.makeText(applicationContext,"Notebook save failed: $err",Toast.LENGTH_LONG).show()
							e.close()
						}
					}
				} else e.close()
			}
		}
		notePages.release()
		mainPages.release()
		for (d in docs) {
			d.token?.stopped = true
			d.notesToken?.stopped = true
			d.engine?.let { e ->
				if (d.opened && (d.unsaved || e.pendingEdits)) e.saveAndClose { err -> if (err != null) { e.log("Final PDF save failed: $err"); e.close() } }
				else e.close()
			}
			d.engine = null
			d.parked?.let { recycle(it) }
		}
		super.onDestroy()
	}

	private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
