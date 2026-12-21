package com.indexium.reader

import android.app.Activity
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
import android.widget.ImageView
import android.widget.LinearLayout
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
		private const val REQ_COLLECTION_SHARE = 14
		/* Tab numbers (kept so the saved tab still works): shown as Recent · All · Favourites · Folders · Subjects · Notebooks · Collections. */
		private const val T_RECENT = 0; private const val T_FAV = 1; private const val T_FOLDERS = 2; private const val T_ALL = 3; private const val T_SUBJECTS = 4; private const val T_NOTEBOOKS = 5; private const val T_COLLECTIONS = 6
		private val TAB_ORDER = listOf(T_RECENT, T_ALL, T_FAV, T_FOLDERS, T_SUBJECTS, T_NOTEBOOKS, T_COLLECTIONS)
	}

	/** An open folder or subject group (Folders / Subjects tabs). */
	private var group: String? = null
	private var scanning = false
	private var scanAfterPerm = false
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
	private lateinit var body: FrameLayout
	private var tab = 0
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
		buildUi()
		if (saved == null && intent?.getBooleanExtra(EXTRA_PICK, false) == true) pickPdf()
		else if (saved == null && Store.autoScan(this) && hasStorage()) updateLibrary(quiet = true)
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
		super.onResume()
		if (Ui.isDark(this) != appliedDark) { Ui.applyTheme(this); recreate(); return }
		resumed = true
		refresh()
	}

	override fun onPause() {
		resumed = false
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
		head.addView(Ui.text(c, "Library", 32f, Ui.INK, Ui.SERIF), Ui.lp(0, Ui.WRAP, 1f))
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
		val names = mapOf(T_RECENT to "Recent", T_ALL to "All", T_FAV to "Favourites", T_FOLDERS to "Folders", T_SUBJECTS to "Subjects", T_NOTEBOOKS to "Notebooks", T_COLLECTIONS to "Collections")
		tabViews = TAB_ORDER.map { i ->
			Ui.text(c, names[i] ?: "", 15f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				setPadding(0, Ui.dp(c, 14f), Ui.dp(c, 22f), Ui.dp(c, 10f))
				isClickable = true
				setOnClickListener { setTab(i) }
			}
		}
		for (t in tabViews) tabs.addView(t)
		// Front-page view options: text size (A− / A+) and list or tiles.
		val bar = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		bar.addView(android.widget.HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(tabs) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
		fun option(label: () -> String, flip: () -> Unit) = Ui.text(c, label(), 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minWidth = Ui.dp(c, 48f); minHeight = Ui.dp(c, 40f); setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0)
			background = Ui.ripple(null, Ui.dpf(c, 8f)); isClickable = true
			setOnClickListener { flip(); text = label(); showBody() }
		}
		bar.addView(option({ if (Store.largeFolderText(c)) "A−" else "A+" }) { Store.setLargeFolderText(c, !Store.largeFolderText(c)) })
		bar.addView(option({ if (Store.libraryList(c)) "Tiles" else "List" }) { Store.setLibraryList(c, !Store.libraryList(c)) })
		col.addView(bar, Ui.lp(Ui.MATCH, Ui.WRAP))
		col.addView(Ui.line(c))

		body = FrameLayout(c)
		col.addView(body, Ui.lp(Ui.MATCH, 0, 1f))
		root.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))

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
		root.addView(open, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 52f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, Ui.dp(c, 20f), Ui.dp(c, 20f)) })

		setContentView(root)
		window.statusBarColor = Ui.GROUND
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
		var meta = if (b.pages > 0) "Page " + (b.page + 1) + " of " + b.pages + " · " + Math.round(b.progress * 100) + "%" else "Not opened yet"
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
		body.removeAllViews()
		val all = Store.books(this).toList()
		val g = group
		when {
			tab == T_RECENT -> showGrid(Store.recent(this).filter { it.opened > 0 }, "Your PDFs will show here. Tap Open PDF to start, or ↻ to find the PDFs on this tablet.")
			tab == T_FAV -> showGrid(Store.recent(this).filter { it.fav }, "No favourites yet. Long-press a PDF and choose Add to Favourites.")
			tab == T_NOTEBOOKS -> showNotebooks()
			tab == T_COLLECTIONS -> showCollections()
			tab == T_ALL -> showGrid(all.sortedBy { Files.prettyName(it.name).lowercase() }, "No PDFs yet. Tap ↻ to find the PDFs on this tablet.")
			tab == T_FOLDERS && folder != null -> showFolders()
			filter.isNotEmpty() && (tab == T_FOLDERS || tab == T_SUBJECTS) && g == null -> showGrid(all.sortedBy { it.name.lowercase() }, "")
			tab == T_FOLDERS && g != null -> showGrid(all.filter { (Shelf.folderOf(it).ifEmpty { OTHER_PLACES }) == g }.sortedBy { it.name.lowercase() }, "This folder is empty now.", g)
			tab == T_FOLDERS -> showFolders()
			g != null -> { val cs = Store.subjects(this); val lw = Store.learnedWords(this); val al = Store.subjectAliases(this); showGrid(all.filter { Shelf.subjectOf(it, cs, lw, al, Store.subjectsOn(this)) == g }.sortedBy { it.name.lowercase() }, "No PDFs in $g now.", g, notebooksIn(g)) }
			else -> showSubjects()
		}
	}

	private val OTHER_PLACES = "Other places"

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
		val grid = GridView(c).apply {
			numColumns = if (asList) 1 else GridView.AUTO_FIT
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

	/** A PDF in list view: small cover, name, progress and notes. */
	private fun bookLine(b: Book, cv: View?): View {
		val c = this
		val line = (cv as? LinearLayout) ?: LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f))
			addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), 1, Ui.LINE); setPadding(1, 1, 1, 1) },
				LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 58f)).apply { rightMargin = Ui.dp(c, 14f) })
			addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				addView(Ui.text(c, "", if (Store.largeFolderText(c)) 17f else 15f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2 })
				addView(Ui.text(c, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
			}, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
			layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
		}
		val texts = line.getChildAt(1) as LinearLayout
		(texts.getChildAt(0) as TextView).text = (if (b.fav) "★ " else "") + Files.prettyName(b.name)
		var meta = when { b.isMissing -> "File missing"; b.isFinished -> "Finished"; b.isNew -> "New"; else -> "" }
		if (b.pages > 0) meta += (if (meta.isEmpty()) "" else " · ") + Math.round(b.progress * 100) + "%"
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
			val w = ((parent?.width ?: 0) / maxOf(1, (parent as? GridView)?.numColumns ?: 3))
			val frame = FrameLayout(c).apply { background = Ui.round(Ui.CARD, Ui.dpf(c, 6f), 1, Ui.LINE) }
			frame.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setPadding(1, 1, 1, 1) }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			frame.addView(ImageView(c).apply { setImageResource(R.drawable.ic_star_on); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 6f), Ui.dp(c, 6f), 0) })
			frame.addView(ProgressLine(c, 0f), FrameLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 3f), Gravity.BOTTOM))
			frame.addView(Ui.text(c, "", 11f, Color.WHITE, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 7f), Ui.dp(c, 2f), Ui.dp(c, 7f), Ui.dp(c, 3f)); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(c, 6f), Ui.dp(c, 6f), 0, 0) })
			addView(frame, LinearLayout.LayoutParams(Ui.MATCH, if (w > 0) (w * 1.32f).toInt() else Ui.dp(c, 185f)))
			addView(Ui.text(c, "", 13.5f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2; setPadding(0, Ui.dp(c, 8f), 0, 0) })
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
		var meta = if (b.pages > 0) Math.round(b.progress * 100).toString() + "%" else ""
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
				rows.add(section("On this tablet"))
				for ((name, l) in groups.toList().sortedWith(compareBy({ it.first == OTHER_PLACES }, { it.first.lowercase() })))
					rows.add(row(c, R.drawable.ic_folder, name + groupInfo(l)) { group = name; showBody() })
			}
			rows.add(row(c, R.drawable.ic_refresh, if (scanning) "Looking for PDFs…" else "Find the PDFs on this tablet") { updateLibrary(false) })
			rows.add(section("Browse a folder"))
			for (x in folders) rows.add(row(c, R.drawable.ic_folder, x.name) { enterFolder(x) }.apply {
				setOnLongClickListener {
					val m = PopupMenu(Ui.popupContext(c), this)
					m.menu.add("Remove this folder")
					m.setOnMenuItemClickListener {
						Store.removeFolder(c, x.uri)
						try { contentResolver.releasePersistableUriPermission(Uri.parse(x.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) { }
						showBody(); true
					}
					m.show(); true
				}
			})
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
		for (e in entries) {
			if (e.dir) rows.add(row(c, R.drawable.ic_folder, e.name) { folderPath.add(Pair(e.docId, e.name)); loadFolder() })
			else {
				val sizeMb = if (e.size > 0) String.format(" · %.1f MB", e.size / 1048576.0) else ""
				val known = Store.find(c, e.name + "|" + e.size)
				val tag = when { known == null || known.isNew -> " · New"; known.isFinished -> " · Finished"; known.pages > 0 -> " · " + Math.round(known.progress * 100) + "%"; else -> "" }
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
		if (books.isEmpty()) rows.add(empty("No PDFs yet. Tap ↻ to find the PDFs on this tablet; Indexium sorts them by subject."))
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

	/* ---------- Collections (pages kept from your books) ---------- */

	/** The collection's file as a transient Book (for its cover + opening); null when the file is gone. Collections never enter the Library books list. */
	private fun collectionBook(col: Store.Collection): Book? {
		val f = try { Collections.file(this, col.id) } catch (_: Throwable) { return null }
		if (!f.isFile || f.length() <= 0L) return null
		return Book(f.name + "|" + f.length(), Uri.fromFile(f).toString(), f.name, f.length(), pages = col.pages)
	}

	private fun collectionRow(col: Store.Collection): View {
		val c = this
		val b = collectionBook(col)
		val line = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f))
			isClickable = true
			setOnClickListener { if (b != null) openCollection(col) }
			setOnLongClickListener { collectionMenu(it, col); true }
		}
		line.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), 1, Ui.LINE); setPadding(1, 1, 1, 1) },
			LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 58f)).apply { rightMargin = Ui.dp(c, 14f) })
		val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		texts.addView(Ui.text(c, col.name, 15f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2 })
		texts.addView(Ui.text(c, col.pages.toString() + (if (col.pages == 1) " page" else " pages") + " · pages copied from your PDFs", 12f, Ui.MUTED))
		line.addView(texts, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
		if (b != null) {
			loadThumb(b.key, line.getChildAt(0) as ImageView)
			prepare(b)
		} else line.getChildAt(0).background = Ui.round(Ui.CARD, Ui.dpf(c, 4f), 1, Ui.LINE)
		return line
	}

	/** All collections (Indexium-owned PDFs of pages copied out of books), name-sorted. */
	private fun showCollections() {
		val c = this
		val rows = ArrayList<View>()
		val cols = Store.collections(c).filter { filter.isEmpty() || it.name.contains(filter, true) }.sortedBy { it.name.lowercase() }
		for (col in cols) rows.add(collectionRow(col))
		if (cols.isEmpty()) rows.add(empty("No collections yet. Open a PDF, tap Pages, select pages, then Collection…"))
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	/** Opens the collection as a regular PDF tab; the Pages editor then works on the collection's own copy. */
	private fun openCollection(col: Store.Collection) {
		val f = try { Collections.file(this, col.id) } catch (t: Throwable) { Toast.makeText(this, "Could not locate this collection: ${t.message}", Toast.LENGTH_SHORT).show(); return }
		if (!f.isFile || f.length() <= 0L) { Toast.makeText(this, "This collection file is missing or empty.", Toast.LENGTH_SHORT).show(); return }
		startActivity(Intent(this, ReaderActivity::class.java).setData(Uri.fromFile(f)))
	}

	private fun collectionMenu(anchor: View, col: Store.Collection) {
		val m = PopupMenu(Ui.popupContext(this), anchor)
		m.menu.add(0, 1, 0, "Open")
		m.menu.add(0, 2, 0, "Rename…")
		m.menu.add(0, 3, 0, "Share a copy…")
		m.menu.add(0, 4, 0, "Delete collection")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> openCollection(col)
				2 -> renameCollectionDialog(col)
				3 -> shareCollection(col)
				4 -> deleteCollection(col)
			}
			true
		}
		m.show()
	}

	private fun renameCollectionDialog(col: Store.Collection) {
		val c = this
		val e = Ui.styleEditText(EditText(c)).apply { hint = "Collection name"; setText(col.name); setSingleLine() }
		val pad = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle("Rename collection")
			.setView(pad)
			.setPositiveButton("Rename") { _, _ ->
				val nm = e.text.toString().trim()
				if (nm.isEmpty() || nm == col.name) return@setPositiveButton
				try {
					Collections.rename(c, col.id, nm)
					showBody()
				} catch (t: Throwable) {
					Toast.makeText(c, "Could not rename it: " + (t.message ?: t), Toast.LENGTH_SHORT).show()
				}
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** Deletes Indexium's collection copy (record + file). Books the pages came from are never involved. */
	private fun deleteCollection(col: Store.Collection) {
		val c = this
		android.app.AlertDialog.Builder(c, Ui.dialogStyle(c))
			.setTitle("Delete collection?")
			.setMessage("“" + col.name + "” (" + col.pages + (if (col.pages == 1) " page" else " pages") + ") will be deleted from Indexium. The books its pages came from are not changed.")
			.setPositiveButton("Delete") { _, _ ->
				val b = collectionBook(col)
				try { Collections.file(c, col.id).delete() } catch (_: Throwable) { }
				Store.setCollections(c, Store.collections(c).filter { it.id != col.id })
				if (b != null) Store.thumb(c, b.key).delete()
				showBody()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private var pendingCollectionShare: String? = null

	/** Copies the collection PDF to a file the user picks (shared storage), leaving Indexium's copy in place. */
	private fun shareCollection(col: Store.Collection) {
		val f = try { Collections.file(this, col.id) } catch (t: Throwable) { Toast.makeText(this, "Could not locate this collection: ${t.message}", Toast.LENGTH_SHORT).show(); return }
		if (!f.isFile || f.length() <= 0L) { Toast.makeText(this, "This collection file is missing or empty.", Toast.LENGTH_SHORT).show(); return }
		pendingCollectionShare = col.id
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, f.name)
		try { startActivityForResult(i, REQ_COLLECTION_SHARE) } catch (t: Throwable) { pendingCollectionShare = null; Toast.makeText(this, "No app can save files here", Toast.LENGTH_SHORT).show() }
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
	 * time (and checkSelfPermission does not exist yet). Up to API 32 the scan needs
	 * READ_EXTERNAL_STORAGE. On API 33+ there is nothing to ask for: this app targets
	 * 34, so the system ignores READ_EXTERNAL_STORAGE, and there is no document
	 * equivalent of READ_MEDIA_IMAGES (no such Manifest.permission constant exists in
	 * any API level). The scan then runs best-effort — Shelf.scan's MediaStore query
	 * by content Uri — with Folders → Add a folder… (SAF) and Open PDF covering
	 * whatever scoped storage won't show it.
	 */
	private fun hasStorage(): Boolean {
		if (android.os.Build.VERSION.SDK_INT < 23) return true
		if (android.os.Build.VERSION.SDK_INT >= 33) return true
		return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
	}

	/** Looks for every PDF on the tablet and adds the new ones to the Library. */
	private fun updateLibrary(quiet: Boolean) {
		if (scanning) return
		if (!hasStorage()) {
			if (quiet) return
			scanAfterPerm = true
			if (android.os.Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_PERM)
			return
		}
		scanning = true
		if (!quiet) Toast.makeText(this, "Looking for PDFs on this tablet…", Toast.LENGTH_SHORT).show()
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
					if (found.isEmpty()) "No PDFs found. Indexium may not be allowed to see the tablet's files — or pick a folder in Folders → Add a folder…"
					else (if (nNew == 0) "No new PDFs" else "$nNew new PDF" + (if (nNew == 1) "" else "s") + " added") + " · " + found.size + " on this tablet",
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
		else Toast.makeText(this, "Indexium needs permission to look for PDFs. You can also pick a folder in Folders → Add a folder…, or use Open PDF.", Toast.LENGTH_LONG).show()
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
			REQ_COLLECTION_SHARE -> {
				val id = pendingCollectionShare
				pendingCollectionShare = null
				if (id == null) return
				val f = try { Collections.file(this, id) } catch (_: Throwable) { null }
				if (f == null || !f.isFile || f.length() <= 0L) { Toast.makeText(this, "This collection file is missing or empty.", Toast.LENGTH_SHORT).show(); return }
				val app = applicationContext
				Toast.makeText(this, "Copying collection…", Toast.LENGTH_SHORT).show()
				io.execute {
					val err = try { Notebooks.writeVerified(app, f, u); null } catch (t: Throwable) { t.message ?: t.toString() }
					main.post { Toast.makeText(this, if (err == null) "Collection copy saved" else "Could not save: $err", Toast.LENGTH_SHORT).show() }
				}
			}
		}
	}

	private fun openBook(b: Book) {
		if (b.isMissing) {
			AppDiagnostics.log(this, "LIBRARY OPEN BLOCKED: missing PDF reference")
			Toast.makeText(this, "This PDF is no longer at its place on the tablet. Long-press it to remove it.", Toast.LENGTH_LONG).show()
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
