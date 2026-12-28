package com.indexium.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Settings: a short home menu (theme + section rows); each section is its own
 *  subpage in this one Activity. Annotation colours are edited on the reader's
 *  tool strip — Home carries only a footnote saying so. */
class SettingsActivity : Activity() {

	private companion object {
		const val REQ_NB_FOLDER = 33
		const val FEEDBACK_URL = "https://indexium-reader.github.io/#feedback"
		const val SOURCE_URL = "https://github.com/indexium-reader/indexium"
		const val WEBSITE_URL = "https://indexium-reader.github.io/"
		const val RELEASES_URL = "https://github.com/indexium-reader/indexium/releases"
		const val LICENCE_URL = "https://github.com/indexium-reader/indexium/blob/main/COPYING"
	}

	private lateinit var body: LinearLayout
	private lateinit var titleView: TextView
	private var scrollView: ScrollView? = null
	/** Current subpage id ("reading"/"notebooks"/"tools"/"library"/"about"), null = Home. */
	private var section: String? = null

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		AppDiagnostics.log(this, "SETTINGS OPEN")
		val appliedDark = Ui.applyTheme(this)
		if (appliedDark) setTheme(R.style.IndexiumThemeDark)
		val c = this
		val root = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 12f), 0)
			minimumHeight = Ui.dp(c, 56f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { if (section != null) showHome() else finish() })
		titleView = Ui.text(c, "Settings", 24f, Ui.INK, Ui.SERIF).apply { setPadding(Ui.dp(c, 8f), 0, 0, 0) }
		top.addView(titleView)
		root.addView(top)
		body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 20f), Ui.dp(c, 40f)) }
		val sv = ScrollView(c).apply { addView(body) }
		scrollView = sv
		root.addView(sv, Ui.lp(Ui.MATCH, 0, 1f))
		setContentView(root)
		window.statusBarColor = Ui.GROUND
		// Opening from a notebook's menu lands directly on the Notebooks subpage.
		if (intent.getBooleanExtra("notebook_section", false)) showSection("notebooks") else showHome()
	}

	override fun onBackPressed() {
		if (section != null) showHome() else super.onBackPressed()
	}

	private fun card(): LinearLayout = LinearLayout(this).apply {
		orientation = LinearLayout.VERTICAL
		background = Ui.round(Ui.PANEL, Ui.dpf(context, 14f), Ui.dp(context, 1f), Ui.LINE)
		setPadding(Ui.dp(context, 16f), Ui.dp(context, 8f), Ui.dp(context, 16f), Ui.dp(context, 8f))
	}

	/** A Home row: icon, label over its muted live summary, chevron. */
	private fun navRow(label: String, summary: String, icon: Int, run: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			minimumHeight = Ui.dp(c, 56f)
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f))
			contentDescription = "Open $label"
			addView(ImageView(c).apply {
				setImageResource(icon)
				if (icon != R.drawable.ic_launcher) imageTintList = ColorStateList.valueOf(Ui.INK)
			}, LinearLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f)).apply { rightMargin = Ui.dp(c, 16f) })
			addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				addView(Ui.text(c, label, 16f))
				if (summary.isNotBlank()) addView(Ui.text(c, summary, 12.5f, Ui.MUTED))
			}, Ui.lp(0, Ui.WRAP, 1f))
			addView(Ui.text(c, "›", 20f, Ui.MUTED).apply { setPadding(Ui.dp(c, 8f), 0, 0, 0) })
			setOnClickListener { run() }
		}
	}

	/** Home: theme inline (the most-changed setting), then one row per section. */
	private fun showHome() {
		section = null
		titleView.text = "Settings"
		val c = this
		body.removeAllViews()
		scrollView?.scrollTo(0, 0)

		val search = Ui.styleEditText(android.widget.EditText(c)).apply {
			hint = "Search settings"
			setSingleLine(); textSize = 15f; setTextColor(Ui.INK)
			background = Ui.round(Ui.CARD, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
			// The drawable is near-black; tint it so it shows in the dark theme.
			if (android.os.Build.VERSION.SDK_INT >= 23) compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Ui.MUTED)
			compoundDrawablePadding = Ui.dp(c, 10f)
		}
		body.addView(search)
		body.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 12f)))

		val status = card()
		status.addView(navRow(if (Store.autoSave(c)) "Auto-save is on" else "Auto-save is off",
			if (Store.autoSave(c)) "Changes are saved as you go" else "Use Save now in the More menu", R.drawable.ic_doc) { showSection("library") })
		body.addView(status)
		body.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 12f)))

		val theme = card()
		theme.addView(Ui.text(c, "App theme", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		theme.addView(Sheets.segment(c, arrayOf("Light", "Dark", "System"), Store.themeMode(c)) {
			Store.setThemeMode(c, it)
			Ui.applyTheme(c)
			recreate()
		})
		theme.addView(Ui.text(c, "System follows your device light/dark setting.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f)) })
		theme.addView(Ui.text(c, "Reader and library layout", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		theme.addView(Sheets.segment(c, arrayOf("New", "Classic"), if (Store.readerClassic(c)) 1 else 0) { Store.setReaderClassic(c, it == 1) })
		theme.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 4f)))
		body.addView(theme)
		body.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 12f)))

		val layouts = arrayOf("Scroll", "Single page", "Two pages")
		val pageColours = arrayOf("Day", "Sepia", "Night", "Black")
		val readingSummary = layouts[Store.defaultLayout(c).coerceIn(0, 2)] + " · " + pageColours[Store.defaultColour(c).coerceIn(0, 3)]
		val placeName = when (Store.notebookPlacement(c)) {
			Store.PLACE_FLOAT -> "Floating"
			Store.PLACE_BOTTOM -> "Docked below"
			else -> "Docked right"
		}
		val notebooksSummary = placeName + " · " + Notebooks.PAPERS[Store.paper(c).coerceIn(Notebooks.PAPERS.indices)]
		val aboutSummary = versionNameCode().first.takeIf { it.isNotBlank() }?.let { "v$it" } ?: ""

		val librarySummary = (if (Store.autoSave(c)) "Auto-save on" else "Auto-save off") + " · " + (if (Store.autoScan(c)) "Scan on" else "Scan off")

		val nav = card()
		// Each row with the words Search settings finds it by.
		val words = listOf(
			"reading page slider tool dock layout colour scroll bars screen volume orientation",
			"notebooks notebook paper folder placement floating docked",
			"tools favourites highlight pen note capture bar",
			"files and saving library auto save scan subjects",
			"about version licence log feedback help privacy")
		nav.addView(navRow("Reading", readingSummary, R.drawable.ic_outline) { showSection("reading") })
		nav.addView(Ui.line(c))
		nav.addView(navRow("Notebooks", notebooksSummary, R.drawable.ic_notebook) { showSection("notebooks") })
		nav.addView(Ui.line(c))
		nav.addView(navRow("Tools", Store.mainBar(c).size.toString() + " / 6 tools", R.drawable.ic_settings) { showSection("tools") })
		nav.addView(Ui.line(c))
		nav.addView(navRow("Files and saving", librarySummary, R.drawable.ic_library) { showSection("library") })
		nav.addView(Ui.line(c))
		nav.addView(navRow("About", aboutSummary, R.drawable.ic_launcher) { showSection("about") })
		body.addView(nav)
		search.addTextChangedListener(object : android.text.TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: android.text.Editable?) {
				val q = s?.toString()?.trim()?.lowercase() ?: ""
				// Rows sit at the even positions, with a line between them.
				for ((k, w) in words.withIndex()) {
					val v = if (w.contains(q)) View.VISIBLE else View.GONE
					nav.getChildAt(k * 2).visibility = v
					if (k > 0) nav.getChildAt(k * 2 - 1).visibility = v
				}
				val other = if (q.isEmpty()) View.VISIBLE else View.GONE
				status.visibility = other; theme.visibility = other
			}
		})

		body.addView(Ui.text(c, "Annotation colours are set on the reader's tool strip.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 16f), 0, 0) })
	}

	/** One subpage: the section's card under the top-bar title (no section header). */
	private fun showSection(id: String) {
		section = id
		titleView.text = when (id) {
			"reading" -> "Reading"
			"notebooks" -> "Notebooks"
			"tools" -> "Tools"
			"library" -> "Files and saving"
			else -> "About"
		}
		body.removeAllViews()
		scrollView?.scrollTo(0, 0)
		body.addView(when (id) {
			"reading" -> readingSection()
			"notebooks" -> notebookCard()
			"tools" -> toolsSection()
			"library" -> librarySection()
			else -> aboutSection()
		})
	}

	/** Refresh whatever is on screen (folder-picker return lands back here). */
	private fun build() {
		val s = section
		if (s == null) showHome() else showSection(s)
	}

	private fun readingSection(): LinearLayout {
		val c = this
		val box = card()
		box.addView(Ui.text(c, "Page slider", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Horizontal (bottom)", "Vertical (right edge)"), if (Store.sliderVertical(c)) 1 else 0) { Store.setSliderVertical(c, it == 1) })
		box.addView(Ui.text(c, "Tool dock position", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Bottom", "Left edge"), Store.toolDockPos(c)) { Store.setToolDockPos(c, it) })
		box.addView(Ui.text(c, "Layout for new PDFs", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Scroll", "Single page", "Two pages"), Store.defaultLayout(c)) { Store.setDefaultLayout(c, it) })
		box.addView(Ui.text(c, "Page colour for new PDFs", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Day", "Sepia", "Night", "Black"), Store.defaultColour(c).coerceIn(0, 3)) { Store.setDefaultColour(c, it) })
		box.addView(Sheets.switchRow(c, "Hide bars while scrolling", Store.hideBars(c)) { Store.setHideBars(c, it) })
		box.addView(Sheets.switchRow(c, "Keep the screen on while reading", Store.keepScreenOn(c)) { Store.setKeepScreenOn(c, it) })
		box.addView(Sheets.switchRow(c, "Volume keys turn pages", Store.volumeTurn(c)) { Store.setVolumeTurn(c, it) })
		box.addView(Sheets.switchRow(c, "Page colour follows app theme", Store.followThemeColour(c)) { Store.setFollowThemeColour(c, it) })
		box.addView(Sheets.switchRow(c, "Remember orientation per book", Store.orientPerBook(c)) { Store.setOrientPerBook(c, it) })
		return box
	}

	/**
	 * The one notebook card: opening mode, auto-hide, direct typing, paper,
	 * first-notebook suggestion, and the shared-storage folder for synced copies.
	 * Copied text always lands as plain lines (no setting). Notebooks themselves
	 * autosave continuously inside Indexium; the folder only receives mirrors.
	 */
	private fun notebookCard(): LinearLayout {
		val c = this
		val nbc = card()
		nbc.addView(Ui.text(c, "Default notebook opening mode", 14f))
		val narrowPhone = resources.displayMetrics.widthPixels < Ui.dp(c, 480f)
		if (narrowPhone) {
			// No "Docked right" on phones — side docking leaves too little room.
			val sel = if (Store.notebookPlacement(c) == Store.PLACE_FLOAT) 0 else 1
			nbc.addView(Sheets.segment(c, arrayOf("Floating popup", "Docked below"), sel) { Store.setNotebookPlacement(c, if (it == 0) Store.PLACE_FLOAT else Store.PLACE_BOTTOM) })
		} else {
			nbc.addView(Sheets.segment(c, arrayOf("Floating popup", "Docked right", "Docked below"), Store.notebookPlacement(c)) { Store.setNotebookPlacement(c, it) })
		}
		nbc.addView(Sheets.switchRow(c, "Hide floating Notebook when touching main PDF", Store.notebookAutoHide(c)) { Store.setNotebookAutoHide(c, it) })
		nbc.addView(Ui.text(c, "A docked notebook always shows its ⌄ hide button.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.switchRow(c, "Direct typing on blank pages", Store.directTyping(c)) { Store.setDirectTyping(c, it) })
		nbc.addView(Ui.text(c, "Paper for new notebook pages", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.segment(c, Notebooks.PAPERS.toTypedArray(), Store.paper(c)) { Store.setPaper(c, it) })
		nbc.addView(Ui.text(c, "A book's first notebook is suggested as", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.segment(c, arrayOf("One for the book", "One for its subject"), if (Store.subjectNotebooks(c)) 1 else 0) { Store.setSubjectNotebooks(c, it == 1) })
		nbc.addView(Ui.text(c, "Synced copies folder", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 2f)) })
		nbc.addView(Ui.text(c, if (Notebooks.hasPublicFolder(c)) "Chosen — copies sync to a “Indexium Notebooks” folder there. Notebooks stay usable without it." else "Not chosen — notebooks are kept only inside Indexium, which is fine.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 4f)) })
		nbc.addView(Sheets.row(c, R.drawable.ic_folder, "Choose SD card / shared folder…") { pickNotebookFolder() })
		nbc.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 8f)))
		return nbc
	}

	/** Lets the user pick the shared-storage root that receives synced notebook copies. */
	private fun pickNotebookFolder() {
		try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), REQ_NB_FOLDER) }
		catch (_: Throwable) { toast("Folder picker unavailable") }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		if (requestCode != REQ_NB_FOLDER || resultCode != RESULT_OK) return
		val uri: Uri = data?.data ?: return
		try {
			Notebooks.setPublicFolder(this, uri)
			Notebooks.syncClosed(applicationContext, Store.notebooks(this).map { it.id }) { error ->
				runOnUiThread { if (!isFinishing) toast(if (error == null) "Closed notebooks copied to the folder" else "Folder sync failed: $error") }
			}
			build()
		} catch (t: Throwable) { toast("Folder access failed: ${t.message}") }
	}

	private fun toolsSection(): LinearLayout {
		val c = this
		val box = card()
		box.addView(Ui.text(c, "Bottom bar: " + Store.mainBar(c).size + "/6 · Long-press text: " + Store.textMenu(c).size + "/7 · Empty space: " + Store.emptyMenu(c).size + "/8", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.row(c, R.drawable.ic_settings, "Customize Tools") { Tools.open(c) { showHome() } })
		box.addView(Ui.line(c))
		box.addView(Sheets.switchRow(c, "Floating capture button", Store.floatingCapture(c)) { Store.setFloatingCapture(c, it); showSection("tools") })
		if (Store.floatingCapture(c)) {
			box.addView(Ui.line(c))
			box.addView(Sheets.row(c, R.drawable.ic_crop, "Reset capture button position") { Store.setCaptureBtnPosition(c, Float.NaN, Float.NaN); toast("Capture button position reset") })
		}
		return box
	}

	private fun librarySection(): LinearLayout {
		val c = this
		val box = card()
		box.addView(Sheets.switchRow(c, "Scan for new PDFs on open", Store.autoScan(c)) { Store.setAutoScan(c, it) })
		box.addView(Sheets.switchRow(c, "Sort PDFs by subject automatically", Store.subjectsOn(c)) { Store.setSubjectsOn(c, it) })
		box.addView(Ui.text(c, "Off: Subjects stays empty.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		box.addView(Ui.text(c, "Initial preview batch (pages)", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		val batches = listOf(30, 60, 100)
		box.addView(Sheets.segment(c, batches.map { it.toString() }.toTypedArray(), batches.indexOf(Store.initialRenderBatch(c)).coerceAtLeast(0)) { Store.setInitialRenderBatch(c, batches[it]) })
		box.addView(Ui.text(c, "Pages prepared when a PDF first opens.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		box.addView(Sheets.switchRow(c, "Save automatically", Store.autoSave(c)) { Store.setAutoSave(c, it) })
		box.addView(Ui.text(c, "Off: saved on tab switch or close.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		box.addView(Ui.line(c))
		box.addView(Ui.text(c, "Library display", 12.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 2f)) })
		box.addView(Sheets.switchRow(c, "Larger text on folder and subject rows", Store.largeFolderText(c)) { Store.setLargeFolderText(c, it) })
		box.addView(Sheets.switchRow(c, "PDFs as a list instead of tiles", Store.libraryList(c)) { Store.setLibraryList(c, it) })
		return box
	}

	/** The app itself: identity line, byline, then Feedback / Licence / Source
	 *  code / Website / Releases / Copy version & device info / Diagnostics.
	 *  The log dialog carries its own Copy/Clear. */
	private fun aboutSection(): LinearLayout {
		val c = this
		val box = card()
		val (v, code) = versionNameCode()
		val ident = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f))
		}
		ident.addView(ImageView(c).apply {
			setImageResource(R.drawable.ic_launcher)
			contentDescription = "Indexium app icon"
		}, LinearLayout.LayoutParams(Ui.dp(c, 48f), Ui.dp(c, 48f)).apply { rightMargin = Ui.dp(c, 12f) })
		val tx = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		tx.addView(Ui.text(c, "Indexium", 21f, Ui.INK, Ui.SERIF))
		tx.addView(Ui.text(c, (if (code > 0) "Version $v ($code)" else "Version $v") + " · by Faisol Kabir", 14f, Ui.MUTED))
		ident.addView(tx)
		box.addView(ident)
		box.addView(Ui.text(c, "An independent, free & open-source project (AGPL-3.0), built by a user, enthusiast and educator — for readers, students and teachers everywhere.", 14f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 10f)) })
		box.addView(aboutRow(R.drawable.ic_n_comment, "Feedback") { promptFeedbackBrowser() })
		box.addView(aboutRow(R.drawable.ic_doc, "Licence (GNU AGPL 3.0)") { showLicence() })
		box.addView(aboutRow(R.drawable.ic_link, "Source code") { openBrowser(SOURCE_URL) })
		box.addView(aboutRow(R.drawable.ic_open, "Website") { openBrowser(WEBSITE_URL) })
		box.addView(aboutRow(R.drawable.ic_doc, "Releases") { openBrowser(RELEASES_URL) })
		box.addView(aboutRow(R.drawable.ic_copy, "Copy version & device info") { copyDiagnostics() })
		box.addView(aboutRow(R.drawable.ic_view, "Diagnostics") { showDiagnosticLog() })
		return box
	}

	/** An About row with larger label text than the standard Sheets row. */
	private fun aboutRow(icon: Int, label: String, run: () -> Unit): View =
		Sheets.row(this, icon, label, run).also { v ->
			((v as? LinearLayout)?.getChildAt(1) as? TextView)?.textSize = 17f
			v.minimumHeight = Ui.dp(this, 56f)
		}

	private fun showDiagnosticLog() {
		val log = AppDiagnostics.read(this)
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("App activity & crash log")
			.setMessage(log)
			.setPositiveButton("Copy") { _, _ -> copyFullDiagnosticLog() }
			.setNegativeButton("Close", null)
			.setNeutralButton("Clear") { _, _ ->
				AlertDialog.Builder(this, Ui.dialogStyle(this))
					.setTitle("Clear diagnostic log?")
					.setMessage("This cannot be undone.")
					.setNegativeButton("Cancel", null)
					.setPositiveButton("Clear") { _, _ -> AppDiagnostics.clear(this); toast("Diagnostic log cleared") }
					.show()
			}
			.show()
	}

	private fun copyFullDiagnosticLog() {
		try {
			val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
			cm?.setPrimaryClip(ClipData.newPlainText("Indexium diagnostic log", AppDiagnostics.read(this)))
			toast("Diagnostic log copied. Share it only if you choose.")
		} catch (_: Throwable) { toast("Copy unavailable") }
	}

	/** Live versionName + versionCode (0 when the lookup fails, so the UI just shows the name). */
	private fun versionNameCode(): Pair<String, Long> {
		val name = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }
		val code = try {
			val info = packageManager.getPackageInfo(packageName, 0)
			if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
		} catch (_: Throwable) { 0L }
		return name to code
	}

	/** Opens [url] in the browser (try/catch + toast, as Feedback always did). The app itself stays offline: no INTERNET permission, nothing is sent. */
	private fun openBrowser(url: String) {
		try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
		catch (_: Throwable) { toast("No app can open this link") }
	}

	/** Licence summary, readable offline; the full AGPL text opens in the browser. */
	private fun showLicence() {
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Licence — GNU AGPL 3.0")
			.setMessage("Indexium is free software under the GNU Affero General Public License v3. You may use, study, share and modify it — if you pass Indexium (or a modified version) to anyone, you must also give them its full source code under the same licence.\n\nBuilt on MuPDF 1.28.5 (Artifex Software, also AGPL-3.0), following Artifex's mupdf-android-viewer.")
			.setPositiveButton("Full licence text") { _, _ -> openBrowser(LICENCE_URL) }
			.setNegativeButton("Close", null)
			.show()
	}

	/**
	 * Version + device info onto the clipboard, for pasting into a feedback
	 * message. Clipboard only — the app sends nothing anywhere.
	 */
	private fun copyDiagnostics() {
		val (v, code) = versionNameCode()
		val device = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" ")
		val text = "Indexium $v ($code) · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · $device · MuPDF 1.28.5"
		try {
			val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
			cm?.setPrimaryClip(ClipData.newPlainText("Indexium version & device info", text))
			toast("Copied — paste it into the feedback form. Nothing was sent.")
		} catch (_: Throwable) { toast("Copy unavailable") }
	}

	private fun promptFeedbackBrowser() {
		AlertDialog.Builder(this, Ui.dialogStyle(this))
			.setTitle("Send feedback")
			.setMessage("Feedback is collected on Indexium's webpage. Your browser will open — the app itself stays offline and sends nothing. No account is needed to send a message.")
			.setPositiveButton("Open browser") { _, _ -> openBrowser(FEEDBACK_URL) }
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

}
