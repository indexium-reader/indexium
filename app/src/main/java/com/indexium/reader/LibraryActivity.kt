package com.indexium.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/** Home screen: shows at once. Continue reading, Recent / Favourites / Folders, and Open PDF. */
class LibraryActivity : Activity() {

	companion object {
		const val EXTRA_PICK = "pick"
		const val EXTRA_EXIT = "exit"
		private const val REQ_OPEN = 11
		private const val REQ_FOLDER = 12
		private const val REQ_PERM = 13
		private const val NO_ACCESS = "Indexium needs permission to look for PDFs. You can also pick a folder in Folders → Add a folder…, or use Open PDF."
		/* Tab numbers (kept so the saved tab still works): shown as Recent · All · Favourites · Folders · Subjects · Notebooks. */
		private const val T_RECENT = 0; private const val T_FAV = 1; private const val T_FOLDERS = 2; private const val T_ALL = 3; private const val T_SUBJECTS = 4; private const val T_NOTEBOOKS = 5
		private val TAB_ORDER = listOf(T_RECENT, T_ALL, T_FAV, T_FOLDERS, T_SUBJECTS, T_NOTEBOOKS)
	}

	/** An open folder or subject group (Folders / Subjects tabs). */
	private var group: String? = null
	private var scanning = false
	private var scanAfterPerm = false
	/** The file picker is about to cover the Library, so nothing else may ask now. */
	private var picking = false
	private val prepTried = HashSet<String>()
	private val prepIo = Executors.newSingleThreadExecutor()
	/** Harvested metas waiting to be written in one batch (Store.putAll) instead of a full books-JSON rewrite per book. Debounced 600 ms; flushed on destroy. */
	private val pendingMeta = ArrayList<Book>()
	private var pendingSince = 0L
	private val flushMeta = Runnable {
		pendingSince = 0L
		if (pendingMeta.isNotEmpty()) { Store.putAll(this, ArrayList(pendingMeta)); pendingMeta.clear() }
	}
	/** Books whose harvest finished this session (even if it yielded nothing, e.g. a password PDF) — the Subjects progress banner counts these as read so it can always reach 100%. */
	private val preparedKeys = HashSet<String>()
	private var subjectsHintHidden = false
	private var subjectsPromptHidden = false

	private lateinit var search: EditText
	private lateinit var cont: LinearLayout
	private lateinit var tabViews: List<TextView>
	private lateinit var tabScroll: HorizontalScrollView
	private lateinit var body: FrameLayout
	private var tab = 0
	/* New layout: Home / Books / Notebooks along the bottom, over the same six tab values. */
	private val fresh get() = !Store.readerClassic(this)
	private var builtClassic = false
	private lateinit var headTitle: TextView
	private lateinit var textSizeBtn: View
	private lateinit var listBtn: View
	private lateinit var tabsBar: View
	private lateinit var navViews: List<TextView>
	private var lastBooksTab = T_ALL
	private var filter = ""

	/* Folders tab: the folder being browsed (null = list of added folders). */
	private var folder: FolderRef? = null
	private val folderPath = ArrayList<Pair<String, String>>() // (documentId, name)
	private var folderEntries: List<Entry> = emptyList()

	private class Entry(val name: String, val docId: String, val dir: Boolean, val size: Long)

	private val main = Handler(Looper.getMainLooper())
	private val io = Executors.newSingleThreadExecutor()
	private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
		override fun sizeOf(key: String, value: Bitmap) = value.byteCount
	}

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		AppDiagnostics.launch(this, "Library")
		appliedDark = Ui.applyTheme(this)
		if (appliedDark) setTheme(R.style.IndexiumThemeDark)
		if (intent?.getBooleanExtra(EXTRA_EXIT, false) == true) { finishAndRemoveTask(); return }
		Thread { ShareProvider.sweep(applicationContext) }.start()
		tab = Store.libraryTab(this).let { if (it in TAB_ORDER) it else T_RECENT }
		scanAfterPerm = saved?.getBoolean("scanAfterPerm") == true
		buildUi()
		if (saved == null && intent?.getBooleanExtra(EXTRA_PICK, false) != true) maybeShowWizard()
		if (saved == null && intent?.getBooleanExtra(EXTRA_PICK, false) == true) pickPdf()
		else if (saved == null && Store.autoScan(this) && hasStorage()) updateLibrary(quiet = true)
	}

	/** First-run welcome (U10): theme, scan and subject sorting, explained in plain language. */
	private fun maybeShowWizard() {
		if (Store.wizardSeen(this)) return
		val c = this
		var theme = Store.themeMode(c)
		var scan = Store.autoScan(c)
		var subjects = Store.subjectsOn(c)
		val themeBefore = theme
		val box = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 20f), Ui.dp(c, 16f), Ui.dp(c, 20f), Ui.dp(c, 8f))
		}
		box.addView(Ui.text(c, "How should pages look?", 15f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Light", "Dark", "System"), theme) { theme = it })
		box.addView(Sheets.switchRow(c, "Scan for new PDFs on open", scan) { scan = it })
		box.addView(Ui.text(c, "On: new PDFs on this device appear in your library automatically. Off: only files you open yourself show up.", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), Ui.dp(c, 10f)) })
		box.addView(Sheets.switchRow(c, "Sort PDFs by subject automatically", subjects) { subjects = it })
		box.addView(Ui.text(c, "On: books are filed into Subjects (Surgery, Medicine…) from the subject written inside each PDF. Off: Subjects stays empty.", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), Ui.dp(c, 16f)) })
		lateinit var dlg: AlertDialog
		box.addView(Ui.button(c, "Start reading", true) {
			Store.setThemeMode(c, theme); Store.setAutoScan(c, scan); Store.setSubjectsOn(c, subjects); Store.setWizardSeen(c, true)
			dlg.dismiss()
			if (theme != themeBefore) recreate()
			if (scan && hasStorage()) updateLibrary(quiet = true)
			else if (theme == themeBefore) askStorageOnce() // recreate() asks on resume
		}, Ui.lp(Ui.MATCH, Ui.WRAP))
		dlg = AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle("Welcome to Indexium").setView(box).setCancelable(false).create()
		dlg.show()
	}

	override fun onNewIntent(i: Intent?) {
		super.onNewIntent(i)
		// "Close Indexium" in the reader: close the whole app.
		if (i?.getBooleanExtra(EXTRA_EXIT, false) == true) { finishAndRemoveTask(); return }
		if (i?.getBooleanExtra(EXTRA_PICK, false) == true) pickPdf()
	}

	/** False while the reader is in front — harvest completions then skip view-tree work (refresh on resume rebinds anyway). */
	private var resumed = false

	/** Dark palette in effect at onCreate; compared on resume (theme may have changed in Settings). */
	private var appliedDark = false

	override fun onResume() {
		// The layout may have been switched in Settings.
		if (builtClassic == fresh) { recreate(); super.onResume(); return }
		super.onResume()
		if (Ui.isDark(this) != appliedDark) { Ui.applyTheme(this); recreate(); return }
		resumed = true
		refresh()
		if (scanAfterPerm && android.os.Build.VERSION.SDK_INT >= 30) { // back from Android's all-files access screen
			scanAfterPerm = false
			if (hasStorage()) updateLibrary(false) else Toast.makeText(this, NO_ACCESS, Toast.LENGTH_LONG).show()
		} else askStorageOnce()
	}

	override fun onSaveInstanceState(out: Bundle) {
		super.onSaveInstanceState(out)
		out.putBoolean("scanAfterPerm", scanAfterPerm)
	}

	override fun onPause() {
		resumed = false
		picking = false
		super.onPause()
	}

	override fun onDestroy() {
		main.removeCallbacks(flushMeta)
		flushMeta.run()
		io.shutdownNow()
		prepIo.shutdownNow()
		super.onDestroy()
	}

	override fun onBackPressed() {
		when {
			group != null -> { group = null; showBody() }
			folder != null -> folderUp()
			else -> super.onBackPressed()
		}
	}

	/* ---------- screen ---------- */

	private fun buildUi() {
		val c = this
		val root = FrameLayout(c).apply { fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 18f), Ui.dp(c, 20f), 0) }

		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		builtClassic = !fresh
		headTitle = Ui.text(c, "Library", 32f, Ui.INK, Ui.SERIF).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END }
		head.addView(headTitle, Ui.lp(0, Ui.WRAP, 1f))
		// View options live in the header utility zone (beside refresh/settings), not in the tab row:
		// at phone width the tab row needs its full width for the six tabs.
		fun viewOption(label: () -> String, flip: () -> Unit) = Ui.text(c, label(), 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minWidth = Ui.dp(c, 44f); minHeight = Ui.dp(c, 44f); setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			background = Ui.ripple(null, Ui.dpf(c, 8f)); isClickable = true
			setOnClickListener { flip(); text = label(); showBody() }
		}
		textSizeBtn = viewOption({ if (Store.largeFolderText(c)) "A−" else "A+" }) { Store.setLargeFolderText(c, !Store.largeFolderText(c)) }
		head.addView(textSizeBtn)
		// New layout: an icon beside the gear (grid while showing a list, lines while showing tiles). Classic keeps the word.
		listBtn = if (!fresh) viewOption({ if (Store.libraryList(c)) "Tiles" else "List" }) { Store.setLibraryList(c, !Store.libraryList(c)) }
		else Ui.icon(c, R.drawable.ic_grid) { v ->
			Store.setLibraryList(c, !Store.libraryList(c))
			showListIcon(v as ImageView)
			showBody()
		}.also { showListIcon(it) }
		head.addView(listBtn)
		head.addView(Ui.icon(c, R.drawable.ic_refresh) { updateLibrary(false) }.apply { contentDescription = "Update library" })
		head.addView(Ui.icon(c, R.drawable.ic_settings) { startActivity(Intent(c, SettingsActivity::class.java)) })
		col.addView(head)
		search = Ui.styleEditText(EditText(c)).apply {
			hint = "Search your PDFs"
			setSingleLine()
			textSize = 15f
			setTextColor(Ui.INK)
			background = Ui.round(Ui.CARD, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
			// The drawable is near-black; tint it so it shows in the dark theme.
			if (android.os.Build.VERSION.SDK_INT >= 23) compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Ui.MUTED)
			compoundDrawablePadding = Ui.dp(c, 10f)
			addTextChangedListener(object : TextWatcher {
				override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun afterTextChanged(s: Editable?) { filter = s?.toString()?.trim() ?: ""; showBody() }
			})
		}
		col.addView(search, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 14f) })

		cont = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		col.addView(cont, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 16f) })

		val tabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val names = mapOf(T_RECENT to "Recent", T_ALL to "All", T_FAV to "Favourites", T_FOLDERS to "Folders", T_SUBJECTS to "Subjects", T_NOTEBOOKS to "Notebooks")
		tabViews = TAB_ORDER.map { i ->
			Ui.text(c, names[i] ?: "", 15f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				setPadding(0, Ui.dp(c, 14f), Ui.dp(c, 22f), Ui.dp(c, 10f))
				isClickable = true
				setOnClickListener { setTab(i) }
			}
		}
		for (t in tabViews) tabs.addView(t)
		// Tabs only, full width (view options are in the header now). The end-fade hints the row scrolls.
		val bar = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		tabScroll = HorizontalScrollView(c).apply {
			isHorizontalScrollBarEnabled = false
			isHorizontalFadingEdgeEnabled = true
			addView(tabs)
		}
		bar.addView(tabScroll, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
		tabsBar = bar
		col.addView(bar, Ui.lp(Ui.MATCH, Ui.WRAP))
		col.addView(Ui.line(c))

		body = FrameLayout(c)
		col.addView(body, Ui.lp(Ui.MATCH, 0, 1f))
		val navHeight = if (fresh) 60f else 0f
		root.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY).apply { bottomMargin = Ui.dp(c, navHeight) })
		val nav = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Ui.PANEL) }
		navViews = listOf(Triple("Home", R.drawable.ic_library, T_RECENT), Triple("Books", R.drawable.ic_doc, -1), Triple("Notebooks", R.drawable.ic_notebook, T_NOTEBOOKS)).map { (label, icon, target) ->
			Ui.text(c, label, 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER; isClickable = true; setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 6f))
				setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
				background = Ui.ripple(null)
				setOnClickListener { setTab(if (target < 0) lastBooksTab else target) }
				nav.addView(this, Ui.lp(0, Ui.MATCH, 1f))
			}
		}
		if (fresh) root.addView(nav, Ui.flp(Ui.MATCH, Ui.dp(c, navHeight), Gravity.BOTTOM))

		val open = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.ACCENT_FILL, Ui.dpf(c, 26f)), Ui.dpf(c, 26f))
			setPadding(Ui.dp(c, 18f), 0, Ui.dp(c, 22f), 0)
			elevation = Ui.dpf(c, 3f)
			addView(ImageView(c).apply { setImageResource(R.drawable.ic_open) }, LinearLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f)).apply { rightMargin = Ui.dp(c, 8f) })
			addView(Ui.text(c, "Open PDF", 15f, Color.WHITE, Ui.SANS_MEDIUM))
			isClickable = true
			setOnClickListener { pickPdf() }
		}
		root.addView(open, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 52f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, Ui.dp(c, 20f), Ui.dp(c, if (fresh) 76f else 20f)) })

		setContentView(root)
		window.statusBarColor = Ui.GROUND
	}

	private fun showListIcon(v: ImageView) {
		val list = Store.libraryList(this)
		v.setImageResource(if (list) R.drawable.ic_grid else R.drawable.ic_outline)
		v.contentDescription = if (list) "Show as tiles" else "Show as a list"
	}

	private fun setTab(i: Int) {
		tab = i
		Store.setLibraryTab(this, i)
		group = null
		if (i != T_FOLDERS) { folder = null; folderPath.clear() }
		showBody()
	}

	private fun refresh() {
		showContinue()
		showBody()
	}

	/* ---------- Continue reading ---------- */

	private fun showContinue() {
		cont.removeAllViews()
		val b = Store.recent(this).firstOrNull { it.opened > 0 && !it.isMissing } ?: return
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 16f), Ui.dp(c, 12f))
			isClickable = true
			setOnClickListener { openBook(b) }
		}
		val img = ImageView(c).apply {
			scaleType = ImageView.ScaleType.CENTER_CROP
			background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), 1, Ui.LINE)
		}
		card.addView(img, LinearLayout.LayoutParams(Ui.dp(c, 58f), Ui.dp(c, 78f)).apply { rightMargin = Ui.dp(c, 14f) })
		loadThumb(b.key, img)
		val txt = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		txt.addView(Ui.text(c, "Continue reading", 12f, Ui.ACCENT, Ui.SANS_MEDIUM))
		txt.addView(Ui.text(c, Files.prettyName(b.name), 16.5f, Ui.INK, Ui.SERIF).apply { maxLines = 2; setPadding(0, Ui.dp(c, 5f), 0, Ui.dp(c, 5f)) })
		var meta = if (b.pages > 0) "Page " + (b.page + 1) + " of " + b.pages else "Not opened yet"
		val sz = sizeText(b); if (sz.isNotEmpty()) meta += " · " + sz
		if (b.notes > 0) meta += " · " + b.notes + (if (b.notes == 1) " note" else " notes")
		txt.addView(Ui.text(c, meta, 12.5f, Ui.MUTED))
		txt.addView(ProgressLine(c, b.progress), LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 3f)).apply { topMargin = Ui.dp(c, 9f) })
		card.addView(txt, Ui.lp(0, Ui.WRAP, 1f))
		cont.addView(card)
	}

	/* ---------- tabs ---------- */

	private fun showBody() {
		for ((i, t) in tabViews.withIndex()) {
			val on = TAB_ORDER[i] == tab
			t.setTextColor(if (on) Ui.ACCENT else Ui.MUTED)
			t.paintFlags = if (on) t.paintFlags or Paint.UNDERLINE_TEXT_FLAG else t.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
		}
		// Keep the selected tab visible even when it starts off-screen (e.g. a restored Subjects tab on a phone).
		if (::tabScroll.isInitialized) {
			val sel = tabViews.getOrNull(TAB_ORDER.indexOf(tab)) ?: return
			tabScroll.post { tabScroll.scrollTo(maxOf(0, sel.left - Ui.dp(this, 12f)), 0) }
		}
		applyLayoutStyle()
		search.hint = if (tab == T_NOTEBOOKS) "Search your notebooks" else "Search your PDFs"
		body.removeAllViews()
		val all = Store.books(this).toList()
		val g = group
		when {
			tab == T_RECENT && fresh && filter.isNotEmpty() -> showGrid(all.sortedBy { Files.prettyName(it.name).lowercase() }, "")
			tab == T_RECENT && fresh -> showHome()
			tab == T_RECENT -> showGrid(Store.recent(this).filter { it.opened > 0 }, "Your PDFs will show here. Tap Open PDF to start, or ↻ to find the PDFs on this device.")
			tab == T_FAV -> showGrid(Store.recent(this).filter { it.fav }, "No favourites yet. Long-press a PDF and choose Add to Favourites.")
			tab == T_NOTEBOOKS -> showNotebooks()
			tab == T_ALL -> showGrid(all.sortedBy { Files.prettyName(it.name).lowercase() }, "No PDFs yet. Tap ↻ to find the PDFs on this device.")
			tab == T_FOLDERS && folder != null -> showFolders()
			filter.isNotEmpty() && (tab == T_FOLDERS || tab == T_SUBJECTS) && g == null -> showGrid(all.sortedBy { it.name.lowercase() }, "")
			tab == T_FOLDERS && g != null -> showGrid(all.filter { (Shelf.folderOf(it).ifEmpty { OTHER_PLACES }) == g }.sortedBy { it.name.lowercase() }, "This folder is empty now.", g)
			tab == T_FOLDERS -> showFolders()
			g != null -> { val cs = Store.subjects(this); val lw = Store.learnedWords(this); val al = Store.subjectAliases(this); showGrid(all.filter { Shelf.subjectOf(it, cs, lw, al, Store.subjectsOn(this)) == g }.sortedBy { it.name.lowercase() }, "No PDFs in $g now.", g, notebooksIn(g)) }
			else -> showSubjects()
		}
	}

	private val OTHER_PLACES = "Other places"

	/** New layout: title, tab row and continue card depend on which bottom-bar place is open. */
	private fun applyLayoutStyle() {
		if (!fresh) return
		val home = tab == T_RECENT
		val notes = tab == T_NOTEBOOKS
		if (!home && !notes) lastBooksTab = tab
		headTitle.text = if (home) "Library" else if (notes) "Notebooks" else "Books"
		tabsBar.visibility = if (home || notes) View.GONE else View.VISIBLE
		tabViews.forEachIndexed { k, v -> v.visibility = if (TAB_ORDER[k] == T_RECENT || TAB_ORDER[k] == T_NOTEBOOKS) View.GONE else View.VISIBLE }
		cont.visibility = if (home && filter.isEmpty()) View.VISIBLE else View.GONE
		textSizeBtn.visibility = if (tab == T_FOLDERS || tab == T_SUBJECTS) View.VISIBLE else View.GONE
		listBtn.visibility = if (notes) View.GONE else View.VISIBLE
		val on = if (home) 0 else if (notes) 2 else 1
		navViews.forEachIndexed { k, v ->
			val color = if (k == on) Ui.ACCENT else Ui.MUTED
			v.setTextColor(color)
			if (android.os.Build.VERSION.SDK_INT >= 23) v.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
		}
	}

	/** Home: Recent and Favourites, as rows of covers or as a list. */
	private fun showHome() {
		val c = this
		val recent = Store.recent(c)
		val opened = recent.filter { it.opened > 0 }
		val current = opened.firstOrNull { !it.isMissing }
		val others = opened.filter { it.key != current?.key }.take(12)
		val favs = recent.filter { it.fav }
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, Ui.dp(c, 90f)) }
		if (opened.isEmpty() && favs.isEmpty()) box.addView(empty("Your PDFs will show here. Tap Open PDF to start, or ↻ to find the PDFs on this device."))
		for ((title, books) in listOf("Recent" to others, "Favourites" to favs)) {
			if (books.isEmpty()) continue
			box.addView(section(title))
			if (Store.libraryList(c)) for (b in books) box.addView(bookLine(b, null).apply {
				isClickable = true
				setOnClickListener { openBook(b) }
				setOnLongClickListener { bookMenu(it, b); true }
			}, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
			else {
				val shelf = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
				for (b in books) shelf.addView(bookCard(b, null, null).apply {
					layoutParams = LinearLayout.LayoutParams(Ui.dp(c, 112f), Ui.WRAP).apply { rightMargin = Ui.dp(c, 14f) }
					isClickable = true
					setOnClickListener { openBook(b) }
					setOnLongClickListener { bookMenu(it, b); true }
				})
				box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(shelf) })
			}
		}
		body.addView(ScrollView(c).apply { isVerticalScrollBarEnabled = false; addView(box) })
	}

	private fun showGrid(all: List<Book>, emptyText: String, title: String? = null, notes: List<Store.Notebook> = emptyList()) {
		val list = if (filter.isNotEmpty()) all.filter { it.name.contains(filter, true) } else all
		val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		body.addView(box)
		if (title != null) box.addView(row(this, R.drawable.ic_up, title + "  ·  " + list.size) { group = null; showBody() })
		for (nb in notes) box.addView(notebookRow(nb))
		if (list.isEmpty()) {
			box.addView(empty(if (filter.isNotEmpty()) "Nothing matches “$filter”." else emptyText))
			return
		}
		val c = this
		val asList = Store.libraryList(c)
		// Explicit column count from the screen width (2 columns at phone widths, more on tablets);
		// AUTO_FIT left GridView.numColumns unset, which also broke bookCard's cover-height calc.
		val cols = ((resources.displayMetrics.widthPixels / resources.displayMetrics.density - 40f) / 158f).toInt().coerceIn(1, 4)
		val grid = GridView(c).apply {
			numColumns = if (asList) 1 else cols
			columnWidth = Ui.dp(c, 140f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 14f)
			verticalSpacing = Ui.dp(c, if (asList) 6f else 18f)
			setPadding(0, Ui.dp(c, 16f), 0, Ui.dp(c, 90f))
			clipToPadding = false
			selector = Ui.ripple(null)
			isVerticalScrollBarEnabled = false
		}
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = list.size
			override fun getItem(p: Int) = list[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View = if (asList) bookLine(list[p], cv) else bookCard(list[p], cv, parent)
		}
		grid.setOnItemClickListener { _, _, p, _ -> openBook(list[p]) }
		grid.setOnItemLongClickListener { _, v, p, _ -> bookMenu(v, list[p]); true }
		box.addView(grid, Ui.lp(Ui.MATCH, 0, 1f))
	}

	/** A folder/subject row; larger text when chosen in Settings. */
	private fun row(c: android.content.Context, icon: Int, label: String, run: () -> Unit): View = Sheets.row(c, icon, label, run).also { v ->
		if (Store.largeFolderText(c)) ((v as LinearLayout).getChildAt(1) as? TextView)?.apply { textSize = 19f; v.minimumHeight = Ui.dp(c, 60f) }
	}

	/** File size for a book meta line ("12.4 MB"); "" when unknown. Percent progress is not shown — it reads vague next to a concrete size/page count. */
	private fun sizeText(b: Book): String = when {
		b.size <= 0L -> ""
		b.size < 1024L -> b.size.toString() + " B"
		b.size < 1024L * 1024L -> String.format("%.1f KB", b.size / 1024.0)
		else -> String.format("%.1f MB", b.size / 1048576.0)
	}

	/** A PDF in list view: small cover, name, size and notes. */
	private fun bookLine(b: Book, cv: View?): View {
		val c = this
		val line = (cv as? LinearLayout) ?: LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f))
			addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), 1, Ui.LINE); setPadding(1, 1, 1, 1) },
				LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 58f)).apply { rightMargin = Ui.dp(c, 14f) })
			addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				addView(Ui.text(c, "", if (Store.largeFolderText(c)) 17f else 15f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
				addView(Ui.text(c, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
			}, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
			layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
		}
		val texts = line.getChildAt(1) as LinearLayout
		(texts.getChildAt(0) as TextView).text = (if (b.fav) "★ " else "") + Files.prettyName(b.name)
		var meta = when { b.isMissing -> "File missing"; b.isFinished -> "Finished"; b.isNew -> "New"; else -> "" }
		val sz = sizeText(b); if (sz.isNotEmpty()) meta += (if (meta.isEmpty()) "" else " · ") + sz
		if (b.notes > 0) meta += (if (meta.isEmpty()) "" else " · ") + b.notes + (if (b.notes == 1) " note" else " notes")
		(texts.getChildAt(1) as TextView).text = meta
		loadThumb(b.key, line.getChildAt(0) as ImageView)
		prepare(b)
		return line
	}

	private fun bookCard(b: Book, cv: View?, parent: ViewGroup?): View {
		val c = this
		val card = (cv as? LinearLayout) ?: LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			val w = if (parent == null) Ui.dp(c, 112f) else (parent.width / maxOf(1, (parent as? GridView)?.numColumns ?: 3))
			val frame = FrameLayout(c).apply { background = Ui.round(Ui.CARD, Ui.dpf(c, 6f), 1, Ui.LINE) }
			frame.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setPadding(1, 1, 1, 1) }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			frame.addView(ImageView(c).apply { setImageResource(R.drawable.ic_star_on); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 6f), Ui.dp(c, 6f), 0) })
			frame.addView(ProgressLine(c, 0f), FrameLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 3f), Gravity.BOTTOM))
			frame.addView(Ui.text(c, "", 11f, Color.WHITE, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 7f), Ui.dp(c, 2f), Ui.dp(c, 7f), Ui.dp(c, 3f)); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(c, 6f), Ui.dp(c, 6f), 0, 0) })
			addView(frame, LinearLayout.LayoutParams(Ui.MATCH, if (w > 0) (w * 1.32f).toInt() else Ui.dp(c, 185f)))
			addView(Ui.text(c, "", 13.5f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 8f), 0, 0) })
			addView(Ui.text(c, "", 11.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
			layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
		}
		val frame = card.getChildAt(0) as FrameLayout
		val img = frame.getChildAt(0) as ImageView
		frame.getChildAt(1).visibility = if (b.fav) View.VISIBLE else View.GONE
		(frame.getChildAt(2) as ProgressLine).set(b.progress)
		val badge = frame.getChildAt(3) as TextView
		when {
			b.isMissing -> { badge.text = "File missing"; badge.background = Ui.round(Ui.DANGER, Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			b.isFinished -> { badge.text = "Finished"; badge.background = Ui.round(0xFF2E9E5B.toInt(), Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			b.isNew -> { badge.text = "New"; badge.background = Ui.round(Ui.ACCENT_FILL, Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			else -> badge.visibility = View.GONE
		}
		(card.getChildAt(1) as TextView).text = Files.prettyName(b.name)
		var meta = sizeText(b)
		if (b.notes > 0) meta += (if (meta.isEmpty()) "" else " · ") + b.notes + (if (b.notes == 1) " note" else " notes")
		(card.getChildAt(2) as TextView).text = meta
		loadThumb(b.key, img)
		prepare(b)
		return card
	}

	private fun bookMenu(anchor: View, b: Book) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, if (b.fav) "Remove from Favourites" else "Add to Favourites")
		m.menu.add(0, 3, 1, if (b.isFinished) "Mark as not finished" else "Mark as finished")
		val scored = Shelf.subjectScored(b, Store.subjects(this), Store.learnedWords(this), Store.subjectAliases(this), Store.subjectsOn(this))
		val why = if (scored.why.isNotEmpty()) " (" + scored.why.take(3).joinToString(", ") + ")" else ""
		m.menu.add(0, 4, 2, "Subject: " + scored.subject + why + " — move to…")
		m.menu.add(0, 5, 3, "Rename…")
		m.menu.add(0, 2, 4, "Remove from Library")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> { b.fav = !b.fav; Store.put(this, b) }
				4 -> { moveTo(b); return@setOnMenuItemClickListener true }
				3 -> {
					if (b.isFinished) { b.finished = false; if (b.pages > 1 && b.page >= b.pages - 1) b.page = 0 } else b.finished = true
					Store.put(this, b)
				}
				5 -> renameBookDialog(b)
				2 -> {
					Store.remove(this, b.key)
					try { contentResolver.releasePersistableUriPermission(Uri.parse(b.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) { }
				}
			}
			refresh()
			true
		}
		m.show()
	}

	/** Renames a PDF as Indexium knows it (stored name/key and every link to them — see Store.renameBook). The file itself is not moved or renamed on the tablet. */
	private fun renameBookDialog(b: Book) {
		val c = this
		val e = Ui.styleEditText(EditText(c)).apply { hint = "The file itself is not renamed"; setText(Files.prettyName(b.name)); setSingleLine() }
		val pad = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle("Rename PDF")
			.setView(pad)
			.setPositiveButton("Rename") { _, _ ->
				val nm = e.text.toString().trim().removeSuffix(".pdf").removeSuffix(".PDF")
				if (nm.isEmpty()) return@setPositiveButton
				val newName = if (b.name.endsWith(".pdf", true)) nm + ".pdf" else nm
				if (newName == b.name) return@setPositiveButton
				if (Store.renameBook(c, b, newName)) showBody()
				else Toast.makeText(c, "A book with that name is already in the Library", Toast.LENGTH_SHORT).show()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun empty(s: String): View = Ui.text(this, s, 14.5f, Ui.MUTED).apply {
		gravity = Gravity.CENTER
		setPadding(Ui.dp(context, 30f), Ui.dp(context, 60f), Ui.dp(context, 30f), 0)
	}

	/* ---------- Folders ---------- */

	/** A folder as a tile, for the tiles view. */
	private fun folderTile(c: android.content.Context, label: String, run: () -> Unit): View = LinearLayout(c).apply {
		orientation = LinearLayout.VERTICAL
		gravity = Gravity.CENTER
		minimumHeight = Ui.dp(c, 96f)
		setPadding(Ui.dp(c, 8f), Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f))
		background = Ui.ripple(Ui.round(Ui.CARD, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 12f))
		isClickable = true
		contentDescription = label
		addView(ImageView(c).apply { setImageResource(R.drawable.ic_folder); imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 34f), Ui.dp(c, 34f)))
		addView(Ui.text(c, label, if (Store.largeFolderText(c)) 16f else 13f, Ui.INK, Ui.SANS_MEDIUM).apply { gravity = Gravity.CENTER; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 6f), 0, 0) })
		setOnClickListener { run() }
	}

	/** Folder entries as rows in list view, or laid out several across in tiles view. */
	private fun folderItems(c: android.content.Context, items: List<Triple<String, () -> Unit, ((View) -> Unit)?>>): List<View> {
		fun withHold(v: View, hold: ((View) -> Unit)?) = v.apply { if (hold != null) setOnLongClickListener { hold(it); true } }
		if (Store.libraryList(c)) return items.map { withHold(row(c, R.drawable.ic_folder, it.first, it.second), it.third) }
		val cols = ((resources.displayMetrics.widthPixels / resources.displayMetrics.density - 40f) / 130f).toInt().coerceIn(2, 6)
		return items.chunked(cols).map { line ->
			LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				isBaselineAligned = false
				setPadding(0, 0, 0, Ui.dp(c, 8f))
				for (k in 0 until cols) {
					val x = line.getOrNull(k)
					addView(if (x == null) View(c) else withHold(folderTile(c, x.first, x.second), x.third),
						LinearLayout.LayoutParams(0, if (x == null) 1 else Ui.MATCH, 1f).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
				}
			}
		}
	}

	private fun showFolders() {
		val c = this
		val f = folder
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		if (f == null) {
			val folders = Store.folders(c)
			val rows = ArrayList<View>()
			// The PDFs Indexium knows, grouped by the folder they are in.
			val groups = Store.books(c).groupBy { Shelf.folderOf(it).ifEmpty { OTHER_PLACES } }
			if (groups.isNotEmpty()) {
				rows.add(section("On this device"))
				rows.addAll(folderItems(c, groups.toList().sortedWith(compareBy({ it.first == OTHER_PLACES }, { it.first.lowercase() }))
					.map { (name, l) -> Triple<String, () -> Unit, ((View) -> Unit)?>(name + groupInfo(l), { group = name; showBody() }, null) }))
			}
			rows.add(row(c, R.drawable.ic_refresh, if (scanning) "Looking for PDFs…" else "Find the PDFs on this device") { updateLibrary(false) })
			rows.add(section("Browse a folder"))
			rows.addAll(folderItems(c, folders.map { x -> Triple<String, () -> Unit, ((View) -> Unit)?>(x.name, { enterFolder(x) }, { anchor ->
					val m = PopupMenu(Ui.popupContext(c), anchor)
					m.menu.add("Remove this folder")
					m.setOnMenuItemClickListener {
						Store.removeFolder(c, x.uri)
						try { contentResolver.releasePersistableUriPermission(Uri.parse(x.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) { }
						showBody(); true
					}
					m.show()
			}) }))
			rows.add(row(c, R.drawable.ic_plus, "Add a folder…") { pickFolder() })
			lv.adapter = viewsAdapter(rows)
			body.addView(lv)
			return
		}
		// Inside a folder: a back row, subfolders, then PDFs.
		val entries = folderEntries.filter { filter.isEmpty() || it.name.contains(filter, true) }
		val rows = ArrayList<View>()
		val here = folderPath.lastOrNull()?.second ?: f.name
		rows.add(row(c, R.drawable.ic_up, here) { folderUp() })
		rows.addAll(folderItems(c, entries.filter { it.dir }.map { e -> Triple<String, () -> Unit, ((View) -> Unit)?>(e.name, { folderPath.add(Pair(e.docId, e.name)); loadFolder() }, null) }))
		for (e in entries) {
			if (!e.dir) {
				val sizeMb = if (e.size > 0) String.format(" · %.1f MB", e.size / 1048576.0) else ""
				val known = Store.find(c, e.name + "|" + e.size)
				val tag = when { known == null || known.isNew -> " · New"; known.isFinished -> " · Finished"; else -> "" }
				rows.add(row(c, R.drawable.ic_doc, Files.prettyName(e.name) + sizeMb + tag) {
					val u = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(f.uri), e.docId)
					openUri(u)
				})
			}
		}
		if (entries.isEmpty()) rows.add(empty(if (filter.isEmpty()) "No PDFs or folders here." else "Nothing matches “$filter” in this folder."))
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	private fun section(s: String): View = Ui.text(this, s, 12.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
		setPadding(Ui.dp(context, 4f), Ui.dp(context, 18f), 0, Ui.dp(context, 6f))
	}

	/** " · 12 · 3 new" for a group of books. (The "% read" segment was removed everywhere by user decision.) */
	private fun groupInfo(l: List<Book>): String {
		var s = "  ·  " + l.size
		val n = l.count { it.isNew }
		if (n > 0) s += " · $n new"
		return s
	}

	/* ---------- Subjects ---------- */

	/** A book counts as read for the progress banner once its harvest landed (marked meta) or finished this session without words (password/unreadable). */
	private fun harvestDone(b: Book) = b.meta.startsWith(Shelf.META_MARK) || b.key in preparedKeys

	private fun pendingHarvest(): Int = Store.books(this).count { !it.isMissing && !harvestDone(it) }

	/** Subjects-tab prompt shown while subject sorting is off (fresh installs): nothing is harvested or populated until the user turns it on here or in Settings. */
	private fun subjectsPromptCard(): View {
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 12f))
		}
		card.addView(Ui.text(c, "Sort PDFs by subject?", 15f, Ui.INK, Ui.SANS_MEDIUM))
		card.addView(Ui.text(c, "Indexium can read each PDF’s title, contents and first pages and sort your library into subjects (Surgery, Medicine, Anatomy…). It runs once per PDF in the background and can be turned off anytime in Settings.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) })
		val foot = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL or Gravity.END }
		foot.addView(Ui.button(c, "Not now", false) { subjectsPromptHidden = true; showBody() })
		foot.addView(Ui.button(c, "Turn on", true) { Store.setSubjectsOn(c, true); showBody() }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { leftMargin = Ui.dp(c, 10f) })
		card.addView(foot, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 12f) })
		return LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 12f))
			addView(card)
		}
	}

	/** Subjects-tab banner while Indexium is still reading PDFs to sort them: explains the wait and shows how far it has got. "Got it" hides it for this session. */
	private fun subjectsBanner(done: Int, total: Int): View {
		val c = this
		val frac = if (total > 0) done.toFloat() / total else 0f
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 12f))
		}
		card.addView(Ui.text(c, "Sorting your PDFs by subject", 15f, Ui.INK, Ui.SANS_MEDIUM))
		card.addView(Ui.text(c, "Indexium reads each PDF’s contents and first pages to place it. A large library can take a few minutes — books move into their subjects as they are read.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) })
		card.addView(ProgressLine(c, frac), LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 4f)).apply { topMargin = Ui.dp(c, 10f) })
		val foot = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		foot.addView(Ui.text(c, done.toString() + " of " + total + " read", 12.5f, Ui.MUTED), Ui.lp(0, Ui.WRAP, 1f))
		foot.addView(Ui.text(c, "Got it", 13.5f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minimumHeight = Ui.dp(c, 40f)
			setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
			background = Ui.ripple(null, Ui.dpf(c, 10f)); isClickable = true
			setOnClickListener { subjectsHintHidden = true; showBody() }
		})
		card.addView(foot, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 4f) })
		return LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 12f))
			addView(card)
		}
	}

	private fun showSubjects() {
		val c = this
		val cs = Store.subjects(c)
		val lw = Store.learnedWords(c)
		val al = Store.subjectAliases(c)
		val subjectsOn = Store.subjectsOn(c)
		val books = Store.books(c).toList()
		// Read the words inside PDFs not looked at yet, so they can be sorted better.
		if (subjectsOn) for (b in books) prepare(b)
		val by = books.groupBy { Shelf.subjectOf(it, cs, lw, al, subjectsOn) }
		val rows = ArrayList<View>()
		if (books.isEmpty()) rows.add(empty("No PDFs yet. Tap ↻ to find the PDFs on this device; Indexium sorts them by subject."))
		val hsTotal = books.count { !it.isMissing }
		val hsDone = books.count { !it.isMissing && harvestDone(it) }
		if (!subjectsOn && !subjectsPromptHidden) rows.add(subjectsPromptCard())
		if (subjectsOn && hsTotal > 0 && hsDone < hsTotal && !subjectsHintHidden) rows.add(subjectsBanner(hsDone, hsTotal))
		val names = Shelf.allSubjects(cs, al).filter { by.containsKey(it) } + by.keys.filter { it !in Shelf.allSubjects(cs, al) }
		for (name in names.sortedWith(compareBy({ it == Shelf.OTHER }, { -(by[it]?.size ?: 0) }))) {
			val l = by[name] ?: continue
			rows.add(row(c, R.drawable.ic_folder, name + groupInfo(l)) { group = name; showBody() }.apply {
				setOnLongClickListener { subjectMenu(this, name); true }
			})
		}
		val sug = Shelf.suggestions(by[Shelf.OTHER] ?: emptyList())
		if (subjectsOn && sug.isNotEmpty()) {
			rows.add(section("Ideas from the PDFs in Other — tap to make a subject"))
			for ((w, n) in sug) rows.add(row(c, R.drawable.ic_plus, w.replaceFirstChar { it.uppercase() } + "  ·  $n PDFs") {
				newSubject(w.replaceFirstChar { it.uppercase() }, w)
			})
		}
		rows.add(section("Your subjects"))
		rows.add(row(c, R.drawable.ic_plus, "New subject…") { newSubject("", "") })
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	/* ---------- Notebooks ---------- */

	private fun nbFolder(nb: Store.Notebook) = nb.folder.ifBlank { if (nb.subject) nb.name else "" }
	private fun notebooksIn(subject: String) = Store.notebooks(this).filter { nbFolder(it).equals(subject, true) }.sortedBy { it.name.lowercase() }

	private fun notebookRow(nb: Store.Notebook): View =
		row(this, R.drawable.ic_notebook, if (nb.subject) "Subject notebook · " + nb.name else nb.name) { openNotebook(nb) }

	/** All notebooks, those written in a subject folder grouped under it. */
	private fun showNotebooks() {
		val c = this
		val rows = ArrayList<View>()
		val by = Store.notebooks(c).filter { filter.isEmpty() || it.name.contains(filter, true) }.groupBy { nbFolder(it) }
		for (k in by.keys.sortedWith(compareBy({ it.isEmpty() }, { it.lowercase() }))) {
			rows.add(section(k.ifEmpty { "Book notebooks" }))
			by[k]!!.sortedBy { it.name.lowercase() }.forEach { rows.add(notebookRow(it)) }
		}
		if (by.isEmpty()) rows.add(empty("No notebooks yet. Open a PDF and tap Notebook to make one."))
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	/** Opens the notebook as a regular PDF tab (easy fullscreen viewing); its title bar can reopen the original book. */
	private fun openNotebook(nb: Store.Notebook) {
		val f = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { Toast.makeText(this, "Could not locate this notebook: ${t.message}", Toast.LENGTH_SHORT).show(); return }
		if (!f.isFile || f.length() <= 0L) { Toast.makeText(this, "This notebook file is missing or empty.", Toast.LENGTH_SHORT).show(); return }
		startActivity(Intent(this, ReaderActivity::class.java).setData(Uri.fromFile(f)))
	}

	private fun subjectMenu(anchor: View, name: String) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		val cust = Store.subjects(this).firstOrNull { it.name == name }
		if (cust == null) {
			// Indexium's own subject: name is its display name — renameable via alias (the canonical name classify uses never changes).
			m.menu.add(0, 1, 0, "Rename…")
			m.setOnMenuItemClickListener {
				renameBuiltinSubject(Shelf.canonicalSubject(name, Store.subjectAliases(this)))
				true
			}
			m.show()
			return
		}
		m.menu.add(0, 1, 0, "Rename…")
		m.menu.add(0, 2, 1, "Change its words…")
		m.menu.add(0, 3, 2, "Delete this subject")
		val s = cust
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> renameSubject(s)
				2 -> newSubject(s.name, s.words.joinToString(", "), s)
				else -> {
					val l = Store.subjects(this)
					l.remove(s); Store.setSubjects(this, l)
					for (b in Store.books(this)) if (b.subjectManual && b.subject == name) { b.subjectManual = false; b.subject = "" }
					Store.putAll(this, emptyList())
					showBody()
				}
			}
			true
		}
		m.show()
	}

	/** Renames one of Indexium's own subjects by storing a display alias. Hand-placed books and subject notebooks named after it follow; classify/learned words keep keying on the canonical name. */
	private fun renameBuiltinSubject(canonical: String) {
		val c = this
		val aliases0 = Store.subjectAliases(c)
		val current = aliases0[canonical] ?: canonical
		val e = Ui.styleEditText(EditText(c)).apply { hint = "Name, e.g. General Surgery"; setText(current); setSingleLine() }
		val pad = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle("Rename subject")
			.setView(pad)
			.setPositiveButton("Rename") { _, _ ->
				val nm = e.text.toString().trim()
				if (nm.isEmpty() || nm.equals(current, true)) return@setPositiveButton
				val taken = Shelf.allSubjects(Store.subjects(c), aliases0).any { it.equals(nm, true) && !it.equals(current, true) } ||
					Shelf.BUILTIN.any { it.first.equals(nm, true) && it.first != canonical }
				if (taken) {
					Toast.makeText(c, "That name already belongs to a subject", Toast.LENGTH_SHORT).show()
					return@setPositiveButton
				}
				val aliases = Store.subjectAliases(c).toMutableMap()
				aliases[canonical] = nm
				Store.setSubjectAliases(c, aliases)
				var changed = false
				for (b in Store.books(c)) if (b.subjectManual && (b.subject == canonical || b.subject == current)) { b.subject = nm; changed = true }
				if (changed) Store.putAll(c, emptyList())
				val nbs = Store.notebooks(c)
				var nbChanged = false
				for (nb in nbs) {
					if (nb.folder.equals(canonical, true) || nb.folder.equals(current, true)) { nb.folder = nm; nbChanged = true }
					if (nb.subject && (nb.name.equals(canonical, true) || nb.name.equals(current, true))) { nb.name = nm; nbChanged = true }
				}
				if (nbChanged) Store.setNotebooks(c, nbs)
				showBody()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** Renames a subject the user made: the subject itself, hand-placed books, learned words, and subject notebooks named after it. Empty or duplicate (case-insensitive) names are refused. */
	private fun renameSubject(s: Store.Subject) {
		val c = this
		val e = Ui.styleEditText(EditText(c)).apply { hint = "Name, e.g. Cardiology"; setText(s.name); setSingleLine() }
		val pad = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle("Rename subject")
			.setView(pad)
			.setPositiveButton("Rename") { _, _ ->
				val nm = e.text.toString().trim()
				if (nm.isEmpty() || nm.equals(s.name, true)) return@setPositiveButton
				val l = Store.subjects(c)
				if (l.any { it.name.equals(nm, true) && it.name != s.name }) {
					Toast.makeText(c, "That subject already exists", Toast.LENGTH_SHORT).show()
					return@setPositiveButton
				}
				if (Shelf.BUILTIN.any { it.first.equals(nm, true) } || Shelf.allSubjects(l, Store.subjectAliases(c)).any { it.equals(nm, true) && !it.equals(s.name, true) }) {
					Toast.makeText(c, "That name already belongs to a subject", Toast.LENGTH_SHORT).show()
					return@setPositiveButton
				}
				val i = l.indexOfFirst { it.name == s.name }
				if (i < 0) return@setPositiveButton
				l[i] = Store.Subject(nm, s.words)
				Store.setSubjects(c, l)
				for (b in Store.books(c)) if (b.subjectManual && b.subject == s.name) b.subject = nm
				Store.putAll(c, emptyList())
				val lw = Store.learnedWords(c).toMutableMap()
				lw.remove(s.name)?.let { lw[nm] = it; Store.setLearnedWords(c, lw) }
				val nbs = Store.notebooks(c)
				var nbChanged = false
				for (nb in nbs) {
					if (nb.folder.equals(s.name, true)) { nb.folder = nm; nbChanged = true }
					if (nb.subject && nb.name.equals(s.name, true)) { nb.name = nm; nbChanged = true }
				}
				if (nbChanged) Store.setNotebooks(c, nbs)
				showBody()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** Makes (or changes) a subject: its name and the words in PDF names that belong to it. */
	private fun newSubject(name: String, words: String, old: Store.Subject? = null) {
		val c = this
		val n = Ui.styleEditText(EditText(c)).apply { hint = "Name, e.g. Cardiology"; setText(name); setSingleLine() }
		val w = Ui.styleEditText(EditText(c)).apply { hint = "Words in the PDF names, e.g. cardio, heart, ecg"; setText(words) }
		val col = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0)
			addView(n); addView(w)
			addView(Ui.text(c, "PDFs whose name or title has one of these words go here. Your subjects come before Indexium's own.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, 0) })
		}
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle(if (old == null) "New subject" else "Change subject")
			.setView(col)
			.setPositiveButton("Save") { _, _ ->
				val nm = n.text.toString().trim()
				if (nm.isEmpty()) return@setPositiveButton
				val ws = w.text.toString().split(',', ';', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
				val l = Store.subjects(c)
				val i = if (old != null) l.indexOfFirst { it.name == old.name } else l.indexOfFirst { it.name.equals(nm, true) }
				if (i >= 0) l[i] = Store.Subject(nm, ws) else l.add(Store.Subject(nm, ws))
				Store.setSubjects(c, l)
				if (old != null && old.name != nm) {
					for (b in Store.books(c)) if (b.subjectManual && b.subject == old.name) b.subject = nm
					Store.putAll(c, emptyList())
				}
				showBody()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** "Move to…": puts a PDF in a subject by hand (Indexium never changes it after that). */
	private fun moveTo(b: Book) {
		val cs = Store.subjects(this)
		val names = Shelf.allSubjects(cs, Store.subjectAliases(this))
		val items = (listOf("Let Indexium decide") + names + listOf("New subject…")).toTypedArray()
		android.app.AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle(Files.prettyName(b.name))
			.setItems(items) { _, i ->
				when {
					i == 0 -> { b.subjectManual = false; b.subject = "" }
					i == items.size - 1 -> { newSubject("", ""); return@setItems }
					else -> { b.subjectManual = true; b.subject = names[i - 1] }
				}
				Store.put(this, b)
				Shelf.learnFromManual(this, b)
				showBody()
			}
			.show()
	}

	/* ---------- covers and the words inside PDFs ---------- */

	/** Draws the cover and harvests the words inside the PDF (metadata, contents, first pages), once, in the background. */
	private fun prepare(b: Book) {
		val cover = Store.thumb(this, b.key)
		val hadCover = cover.exists()
		if ((cover.exists() && b.meta.startsWith(Shelf.META_MARK)) || (!Store.subjectsOn(this) && cover.exists()) || b.isMissing || !prepTried.add(b.key)) return
		val app = applicationContext
		val key = b.key
		try {
			prepIo.execute {
				val words = Shelf.prepare(app, b, cover)
				main.post {
					if (isFinishing) return@post
					val x = Store.find(this, key) ?: return@post
					val subs = Store.subjects(this); val lw = Store.learnedWords(this); val al = Store.subjectAliases(this)
					val before = Shelf.subjectOf(x, subs, lw, al, Store.subjectsOn(this)); val beforePending = if (tab == T_SUBJECTS && group == null) pendingHarvest() else -1; preparedKeys.add(x.key)
					if (!words.isNullOrEmpty() && !x.meta.startsWith(Shelf.META_MARK)) {
						x.meta = words
						if (pendingSince == 0L) pendingSince = android.os.SystemClock.uptimeMillis()
						pendingMeta.add(x)
						val overdue = android.os.SystemClock.uptimeMillis() - pendingSince > 10000
						main.removeCallbacks(flushMeta); main.postDelayed(flushMeta, if (overdue) 0 else 600)
					}
					thumbCache.remove(key)
					if (resumed && !hadCover && cover.exists()) for (v in findImages(body)) if (v.tag == key) loadThumb(key, v)
					if (tab == T_SUBJECTS && group == null && Shelf.subjectOf(x, subs, lw, al, Store.subjectsOn(this)) != before || (beforePending >= 0 && pendingHarvest() != beforePending)) scheduleRedraw()
				}
			}
		} catch (_: Throwable) { }
	}

	private val redraw = Runnable { if (!isFinishing && resumed && tab == T_SUBJECTS && group == null) showBody() }
	private fun scheduleRedraw() { main.removeCallbacks(redraw); main.postDelayed(redraw, 1500) }

	private fun findImages(v: View): List<ImageView> {
		if (v is ImageView) return listOf(v)
		if (v !is ViewGroup) return emptyList()
		val out = ArrayList<ImageView>()
		for (i in 0 until v.childCount) out.addAll(findImages(v.getChildAt(i)))
		return out
	}

	/* ---------- Update library ---------- */

	/**
	 * Whether a library scan may run. Below API 23 permissions are granted at install
	 * time. Up to API 29 the scan needs READ_EXTERNAL_STORAGE. From API 30 that
	 * permission covers only photos, videos and music, so PDFs saved by other apps
	 * need all-files access, which the person turns on in Android's settings.
	 */
	private fun hasStorage(): Boolean {
		if (android.os.Build.VERSION.SDK_INT < 23) return true
		if (android.os.Build.VERSION.SDK_INT >= 30) return android.os.Environment.isExternalStorageManager()
		return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
	}

	/** Asks for the access that [hasStorage] checks. The scan starts by itself once it is given. */
	private fun askStorage() {
		if (android.os.Build.VERSION.SDK_INT < 23) return
		if (android.os.Build.VERSION.SDK_INT < 30) {
			scanAfterPerm = true
			requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_PERM)
			return
		}
		AlertDialog.Builder(this, Ui.dialogStyle(this)).setTitle("Let Indexium find your PDFs")
			.setMessage("Android hides PDFs saved by other apps, including those in Download, until you allow access to all files. Indexium looks only for PDFs, and nothing leaves this device.\n\nOn the next screen, turn on access for Indexium, then come back.")
			.setPositiveButton("Continue") { _, _ -> openStorageSettings() }
			.setNeutralButton("Pick a folder") { _, _ -> pickFolder() }
			.setNegativeButton("Not now", null)
			.show()
	}

	@android.annotation.TargetApi(30)
	private fun openStorageSettings() {
		scanAfterPerm = true
		try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
		catch (_: Throwable) {
			try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
			catch (_: Throwable) { scanAfterPerm = false; Toast.makeText(this, NO_ACCESS, Toast.LENGTH_LONG).show() }
		}
	}

	/** With "Scan for new PDFs on open" on, asks once by itself. After that only the update buttons ask. */
	private fun askStorageOnce() {
		if (picking || !Store.wizardSeen(this) || !Store.autoScan(this) || Store.storageAsked(this) || hasStorage()) return
		Store.setStorageAsked(this)
		askStorage()
	}

	/** Looks for every PDF on the tablet and adds the new ones to the Library. */
	private fun updateLibrary(quiet: Boolean) {
		if (scanning) return
		if (!hasStorage()) {
			if (!quiet) askStorage()
			return
		}
		scanning = true
		if (!quiet) Toast.makeText(this, "Looking for PDFs on this device…", Toast.LENGTH_SHORT).show()
		if (tab == T_FOLDERS && group == null && folder == null) showBody()
		val app = applicationContext
		Thread {
			val found = try { Shelf.scan(app) } catch (_: Throwable) { emptyList() }
			main.post {
				scanning = false
				if (isFinishing) return@post
				val add = ArrayList<Book>()
				val known = Store.books(this).associateBy { it.key }
				for (f in found) {
					val fname = f.name.ifEmpty { f.file.name }; val fsize = if (f.size >= 0) f.size else f.file.length(); val key = fname + "|" + fsize; val furi = f.uri.ifEmpty { Uri.fromFile(f.file).toString() }
					val b = known[key]
					if (b == null) add.add(Book(key, furi, fname, fsize, folder = f.folder))
					else if (b.folder.isEmpty() || b.isMissing) {
						b.folder = f.folder
						if (b.isMissing || f.uri.isNotEmpty()) b.uri = furi // found again (new place, or now reachable via MediaStore)
						add.add(b)
					}
				}
				// PDFs found before, never opened, and now gone: drop them quietly.
				var gone = 0
				for (b in Store.books(this).toList()) if (b.isMissing && b.pages == 0 && b.notes == 0 && add.none { it.key == b.key }) { Store.remove(this, b.key); gone++ }
				Store.putAll(this, add)
				val nNew = add.count { known[it.key] == null }
				if (!quiet || nNew > 0) Toast.makeText(this,
					if (found.isEmpty()) "No PDFs found on this device. You can also pick a folder in Folders → Add a folder…"
					else (if (nNew == 0) "No new PDFs" else "$nNew new PDF" + (if (nNew == 1) "" else "s") + " added") + " · " + found.size + " on this device",
					Toast.LENGTH_LONG).show()
				if (nNew > 0 && tab == T_RECENT) { tab = T_ALL; Store.setLibraryTab(this, tab) }
				refresh()
			}
		}.start()
	}

	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode != REQ_PERM || !scanAfterPerm) return
		scanAfterPerm = false
		if (hasStorage()) updateLibrary(false)
		else Toast.makeText(this, NO_ACCESS, Toast.LENGTH_LONG).show()
	}

	private fun viewsAdapter(rows: List<View>) = object : BaseAdapter() {
		override fun getCount() = rows.size
		override fun getItem(p: Int) = rows[p]
		override fun getItemId(p: Int) = p.toLong()
		override fun getViewTypeCount() = maxOf(1, rows.size)
		override fun getItemViewType(p: Int) = p
		override fun getView(p: Int, cv: View?, parent: ViewGroup?): View = rows[p]
	}

	private fun enterFolder(f: FolderRef) {
		folder = f
		folderPath.clear()
		loadFolder()
	}

	private fun folderUp() {
		if (folderPath.isNotEmpty()) { folderPath.removeAt(folderPath.size - 1); loadFolder() }
		else { folder = null; showBody() }
	}

	private fun loadFolder() {
		val f = folder ?: return
		folderEntries = emptyList()
		showBody()
		val tree = Uri.parse(f.uri)
		val wanted = folderPath.lastOrNull()?.first
		io.execute {
			val out = ArrayList<Entry>()
			var err: String? = null
			try {
				val id = wanted ?: DocumentsContract.getTreeDocumentId(tree)
				val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
				contentResolver.query(kids, arrayOf(
					DocumentsContract.Document.COLUMN_DOCUMENT_ID,
					DocumentsContract.Document.COLUMN_DISPLAY_NAME,
					DocumentsContract.Document.COLUMN_MIME_TYPE,
					DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { cur ->
					while (cur.moveToNext()) {
						val docId = cur.getString(0) ?: continue
						val name = cur.getString(1) ?: continue
						val mime = cur.getString(2) ?: ""
						val size = if (cur.isNull(3)) -1L else cur.getLong(3)
						val dir = mime == DocumentsContract.Document.MIME_TYPE_DIR
						if (dir && name.startsWith(".")) continue
						if (dir || mime == "application/pdf" || name.endsWith(".pdf", true)) out.add(Entry(name, docId, dir, size))
					}
				}
			} catch (t: Throwable) { err = t.message ?: t.toString() }
			out.sortWith(compareBy<Entry>({ !it.dir }, { it.name.lowercase() }))
			main.post {
				if (isFinishing || folder !== f) return@post
				folderEntries = out
				if (err != null) Toast.makeText(this, "Can't read this folder: $err", Toast.LENGTH_LONG).show()
				showBody()
			}
		}
	}

	/* ---------- opening ---------- */

	private fun pickPdf() {
		picking = true
		// No type filter: some pickers (e.g. on Fire OS) showed nothing with one.
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_OPEN) }
		catch (t: Throwable) {
			try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_OPEN) }
			catch (t2: Throwable) { Toast.makeText(this, "No file picker on this device", Toast.LENGTH_LONG).show() }
		}
	}

	private fun pickFolder() {
		try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), REQ_FOLDER) }
		catch (t: Throwable) { Toast.makeText(this, "This device can't pick folders", Toast.LENGTH_LONG).show() }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		// Also arrives here after Android closed Indexium while the picker was open ("Don't keep activities").
		if (resultCode != RESULT_OK) return
		val u = data?.data ?: return
		when (requestCode) {
			REQ_OPEN -> {
				Files.keepAccess(this, u)
				openUri(u)
			}
			REQ_FOLDER -> {
				Files.keepAccess(this, u)
				val name = try {
					val id = DocumentsContract.getTreeDocumentId(u)
					id.substringAfterLast(':').substringAfterLast('/').ifEmpty { id }
				} catch (_: Throwable) { "Folder" }
				val f = FolderRef(u.toString(), name.ifEmpty { "Storage" })
				Store.addFolder(this, f)
				tab = 2
				Store.setLibraryTab(this, 2)
				enterFolder(f)
			}
		}
	}

	private fun openBook(b: Book) {
		if (b.isMissing) {
			AppDiagnostics.log(this, "LIBRARY OPEN BLOCKED: missing PDF reference")
			Toast.makeText(this, "This PDF is no longer at its place on the device. Long-press it to remove it.", Toast.LENGTH_LONG).show()
			return
		}
		openUri(Uri.parse(b.uri))
	}

	private fun openUri(u: Uri) {
		AppDiagnostics.log(this, "LIBRARY NAVIGATION: opening a PDF in Reader")
		try {
			startActivity(Intent(this, ReaderActivity::class.java).setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
		} catch (e: Exception) {
			AppDiagnostics.log(this, "LIBRARY OPEN FAILED: ${e.javaClass.simpleName}: ${e.message}")
			Toast.makeText(this, "Could not open this PDF. Check its location and access permission.", Toast.LENGTH_LONG).show()
		}
	}

	/* ---------- thumbnails ---------- */

	private fun loadThumb(key: String, img: ImageView) {
		img.tag = key
		val hit = thumbCache.get(key)
		if (hit != null) { img.setImageBitmap(hit); return }
		img.setImageDrawable(null)
		val f: File = Store.thumb(this, key)
		if (!f.exists()) { img.setImageResource(R.drawable.ic_doc); img.scaleType = ImageView.ScaleType.CENTER; return } // prepare() draws it
		img.scaleType = ImageView.ScaleType.CENTER_CROP
		io.execute {
			val bm = try { BitmapFactory.decodeFile(f.absolutePath) } catch (_: Throwable) { null }
			if (bm != null) main.post {
				thumbCache.put(key, bm)
				if (img.tag == key) { img.scaleType = ImageView.ScaleType.CENTER_CROP; img.setImageBitmap(bm) }
			}
		}
	}

	/** Thin reading-progress bar. */
	private class ProgressLine(c: Context, private var v: Float) : View(c) {
		private val bg = Paint().apply { color = Ui.LINE }
		private val fg = Paint().apply { color = Ui.ACCENT }
		fun set(x: Float) { v = x; invalidate() }
		override fun onDraw(cv: Canvas) {
			cv.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
			cv.drawRect(0f, 0f, width * v.coerceIn(0f, 1f), height.toFloat(), fg)
		}
	}
}
