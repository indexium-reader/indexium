package com.indexium.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/** Settings: reading defaults, notebooks, tools, saving.
 *  Annotation colours are edited on the reader's tool strip (see annotationToolsSection). */
class SettingsActivity : Activity() {

	private companion object {
		const val REQ_NB_FOLDER = 33
		const val FEEDBACK_URL = "https://indexium-reader.github.io/indexium/#feedback"
		const val SOURCE_URL = "https://github.com/indexium-reader/indexium"
		const val WEBSITE_URL = "https://indexium-reader.github.io/indexium/"
		const val RELEASES_URL = "https://github.com/indexium-reader/indexium/releases"
		const val LICENCE_URL = "https://github.com/indexium-reader/indexium/blob/main/COPYING"
	}

	private lateinit var body: LinearLayout
	private var scrollView: ScrollView? = null
	private var notebookCardView: LinearLayout? = null
	private var notebookSectionView: LinearLayout? = null
	private var notebookScrolled = false
	/** Scroll position to restore after recreate() (theme change). */
	private var restoreScrollY = 0

	override fun onSaveInstanceState(out: Bundle) {
		super.onSaveInstanceState(out)
		out.putInt("scrollY", scrollView?.scrollY ?: 0)
	}

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		AppDiagnostics.log(this, "SETTINGS OPEN")
		val appliedDark = Ui.applyTheme(this)
		if (appliedDark) setTheme(R.style.IndexiumThemeDark)
		restoreScrollY = saved?.getInt("scrollY", 0) ?: 0
		val c = this
		val root = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 12f), 0)
			minimumHeight = Ui.dp(c, 56f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { finish() })
		top.addView(Ui.text(c, "Settings", 24f, Ui.INK, Ui.SERIF).apply { setPadding(Ui.dp(c, 8f), 0, 0, 0) })
		root.addView(top)
		body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 20f), Ui.dp(c, 40f)) }
		val sv = ScrollView(c).apply { addView(body) }
		scrollView = sv
		root.addView(sv, Ui.lp(Ui.MATCH, 0, 1f))
		setContentView(root)
		window.statusBarColor = Ui.GROUND
		build()
	}

	private fun header(s: String) = Ui.text(this, s, 13f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(context, 26f), 0, Ui.dp(context, 10f)) }

	private fun card(): LinearLayout = LinearLayout(this).apply {
		orientation = LinearLayout.VERTICAL
		background = Ui.round(Ui.PANEL, Ui.dpf(context, 14f), Ui.dp(context, 1f), Ui.LINE)
		setPadding(Ui.dp(context, 16f), Ui.dp(context, 8f), Ui.dp(context, 16f), Ui.dp(context, 8f))
	}

	/**
	 * The one notebook card (both layouts of Settings use it): opening mode,
	 * auto-hide, direct typing, copied-text style (plain lines / cards), paper,
	 * first-notebook suggestion, and the shared-storage folder for synced copies. Notebooks themselves autosave
	 * continuously inside Indexium; the folder only receives mirrors.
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
		nbc.addView(Ui.text(c, "A docked notebook shows a ⌄ hide button; a floating one hides when the main PDF is touched.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.switchRow(c, "Direct typing on blank pages", Store.directTyping(c)) { Store.setDirectTyping(c, it) })
		nbc.addView(Ui.text(c, "Copied text into notebook", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.segment(c, arrayOf("Plain lines", "Cards"), if (Store.notebookPlainCopies(c)) 0 else 1) { Store.setNotebookPlainCopies(c, it == 0) })
		nbc.addView(Ui.text(c, "Plain lines land like typed notes with a tiny ↩ page line under them; Cards are the tinted excerpt cards with the full pill label. Copies already in notebooks never change.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 8f)) })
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


	/** Annotation colours are edited in the reader, on the tool strip (tap a colour dot
	 *  twice / hold any dot). Settings carries no colour editing, sets or names anymore. */
	private fun annotationToolsSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("ANNOTATION TOOLS"))
		val tip = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.ACCENT)
			setPadding(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 14f))
		}
		tip.addView(Ui.text(c, "Colours are edited in the reader", 14.5f, Ui.INK, Ui.SANS_MEDIUM))
		tip.addView(Ui.text(c, "Tap a colour dot twice in the tool strip \u2014 or hold any dot \u2014 to change its colour right there.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) })
		wrap.addView(tip)
		return wrap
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

	private fun build() {
		val c = this
		val notebookSectionFirst = intent.getBooleanExtra("notebook_section", false)
		body.removeAllViews()

		// One fixed order for every entry point. Opening from a notebook's menu
		// (notebook_section) scrolls to Notebooks below instead of reordering.
		body.addView(appearanceSection())
		body.addView(annotationToolsSection())
		body.addView(readingSection())
		val nbWrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		nbWrap.addView(header("NOTEBOOKS"))
		val nbCard = notebookCard()
		nbWrap.addView(nbCard)
		notebookCardView = nbCard
		notebookSectionView = nbWrap
		body.addView(nbWrap)
		body.addView(toolsSection())
		body.addView(librarySection())
		body.addView(libraryDisplaySection())
		body.addView(diagnosticsSection())
		body.addView(developerSection())
		body.addView(aboutSection())

		if (notebookSectionFirst && !notebookScrolled) { notebookScrolled = true; scrollToNotebooks() }
		if (restoreScrollY > 0) {
			val y = restoreScrollY; restoreScrollY = 0
			scrollView?.post { scrollView?.scrollTo(0, y) }
		}
	}

	/** App theme: Light/Dark/System. Picking recreates this screen at once (scroll kept);
	 *  Library and the reader recreate on resume when they see the palette changed. */
	private fun appearanceSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("APPEARANCE"))
		val box = card()
		box.addView(Ui.text(c, "App theme", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Light", "Dark", "System"), Store.themeMode(c)) {
			Store.setThemeMode(c, it)
			Ui.applyTheme(c)
			recreate()
		})
		box.addView(Ui.text(c, "System follows the device's light/dark setting. This recolours the app's chrome only — the default page colour in Reading is a separate setting for PDF pages.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, 0) })
		wrap.addView(box)
		return wrap
	}

	/** Notebook-menu entry: scroll to the Notebooks card and flash it briefly. */
	private fun scrollToNotebooks() {
		val sv = scrollView ?: return
		val card = notebookCardView ?: return
		val section = notebookSectionView ?: return
		sv.post {
			if (isFinishing) return@post
			sv.smoothScrollTo(0, (section.top - Ui.dp(this, 8f)).coerceAtLeast(0))
			val orig = card.background
			card.background = Ui.round(Ui.ACCENT_SOFT, Ui.dpf(this, 14f), Ui.dp(this, 2f), Ui.ACCENT)
			card.postDelayed({ if (!isFinishing) card.background = orig }, 1600)
		}
	}

	private fun readingSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("READING"))
		val box = card()
		box.addView(Ui.text(c, "Page slider", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Horizontal (bottom)", "Vertical (right edge)"), if (Store.sliderVertical(c)) 1 else 0) { Store.setSliderVertical(c, it == 1) })
		box.addView(Ui.text(c, "Tool dock position", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Bottom", "Left edge"), Store.toolDockPos(c)) { Store.setToolDockPos(c, it) })
		box.addView(Ui.text(c, "Layout for PDFs opened for the first time (the layout button at the top changes the open PDF: layout, page colour)", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Scroll", "Single page", "Two pages"), Store.defaultLayout(c)) { Store.setDefaultLayout(c, it) })
		box.addView(Ui.text(c, "Default page colour for PDFs opened for the first time", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.segment(c, arrayOf("Day", "Sepia", "Night", "Black"), Store.defaultColour(c).coerceIn(0, 3)) { Store.setDefaultColour(c, it) })
		box.addView(Sheets.switchRow(c, "Hide bars while scrolling", Store.hideBars(c)) { Store.setHideBars(c, it) })
		box.addView(Sheets.switchRow(c, "Keep the screen on while reading", Store.keepScreenOn(c)) { Store.setKeepScreenOn(c, it) })
		wrap.addView(box)
		return wrap
	}

	private fun toolsSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("TOOLS"))
		wrap.addView(Ui.text(c, "Bottom bar: " + Store.mainBar(c).size + " / 6 tools · Long-press text: " + Store.textMenu(c).size + " / 7 · Empty space: " + Store.emptyMenu(c).size + " / 8. Also the long-press menus on text and on an empty place.", 13f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		wrap.addView(card().apply {
			addView(Sheets.row(c, R.drawable.ic_settings, "Customize Tools") { Tools.open(c) { build() } })
			addView(Ui.line(c))
			addView(Sheets.switchRow(c, "Floating capture button", Store.floatingCapture(c)) { Store.setFloatingCapture(c, it) })
			addView(Ui.line(c))
			addView(Sheets.row(c, R.drawable.ic_crop, "Reset capture button position") { Store.setCaptureBtnPosition(c, Float.NaN, Float.NaN); toast("Capture button position reset") })
		})
		return wrap
	}

	private fun librarySection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("LIBRARY, STORAGE & PERFORMANCE"))
		val sv = card()
		sv.addView(Sheets.switchRow(c, "Find new PDFs when Indexium opens (Library → ↻ does it any time)", Store.autoScan(c)) { Store.setAutoScan(c, it) })
		sv.addView(Sheets.switchRow(c, "Sort PDFs by subject automatically", Store.subjectsOn(c)) { Store.setSubjectsOn(c, it) })
		sv.addView(Ui.text(c, "Off: the Subjects tab stays empty until you turn this on (or tap Turn on there). Indexium reads each PDF once, in the background.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		sv.addView(Ui.text(c, "Initial preview batch (pages)", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		val batches = listOf(30, 60, 100)
		sv.addView(Sheets.segment(c, batches.map { it.toString() }.toTypedArray(), batches.indexOf(Store.initialRenderBatch(c)).coerceAtLeast(0)) { Store.setInitialRenderBatch(c, batches[it]) })
		sv.addView(Sheets.switchRow(c, "Save automatically", Store.autoSave(c)) { Store.setAutoSave(c, it) })
		sv.addView(Ui.text(c, "On: PDFs up to 80 MB are saved a few seconds after each change. Larger PDFs, and all PDFs when this is off, are saved when you switch tabs, close a PDF or leave the app.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		wrap.addView(sv)
		return wrap
	}

	/** Mirrors the Library toolbar toggles (A−/A+ and Tiles/List) — same Store keys, both places stay in sync. */
	private fun libraryDisplaySection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("LIBRARY DISPLAY"))
		val box = card()
		box.addView(Sheets.switchRow(c, "Larger text on folder and subject rows", Store.largeFolderText(c)) { Store.setLargeFolderText(c, it) })
		box.addView(Sheets.switchRow(c, "PDFs as a list instead of tiles", Store.libraryList(c)) { Store.setLibraryList(c, it) })
		box.addView(Ui.text(c, "Same toggles as in Library (A− / A+ and Tiles / List).", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		wrap.addView(box)
		return wrap
	}

	/** Local-only activity and crash history. Nothing is uploaded automatically. */
	private fun diagnosticsSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("DIAGNOSTICS"))
		val box = card()
		box.addView(Ui.text(c, "Recent app activity, PDF opening failures, tool activation errors and fatal crash stack traces. The log stays on this device.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.row(c, R.drawable.ic_doc, "View app activity & crash log") { showDiagnosticLog() })
		box.addView(Ui.line(c))
		box.addView(Sheets.row(c, R.drawable.ic_copy, "Copy full diagnostic log") { copyFullDiagnosticLog() })
		box.addView(Ui.line(c))
		box.addView(Sheets.row(c, R.drawable.ic_trash, "Clear diagnostic log") {
			AlertDialog.Builder(c, Ui.dialogStyle(c))
				.setTitle("Clear diagnostic log?")
				.setMessage("This removes the saved activity history and crash reports from this device.")
				.setNegativeButton("Cancel", null)
				.setPositiveButton("Clear") { _, _ -> AppDiagnostics.clear(c); toast("Diagnostic log cleared") }
				.show()
		})
		wrap.addView(box)
		return wrap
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

	/**
	 * Who builds Indexium, and where the project lives. Project links live
	 * ONLY here (no repeats in About — see ABOUT_AND_DEVELOPER_PLAN.md §3.5);
	 * the app's own facts (version, licence) live in About below.
	 */
	private fun developerSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("DEVELOPER"))
		val box = card()
		box.addView(Ui.text(c, "Indexium Reader project by Faisol Kabir", 14.5f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 2f)) })
		box.addView(Ui.text(c, "Built by a user, enthusiast and educator — an independent, free & open-source project (AGPL-3.0), for readers, students and teachers everywhere.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		box.addView(Sheets.row(c, R.drawable.ic_link, "Source code") { openBrowser(SOURCE_URL) })
		box.addView(Sheets.row(c, R.drawable.ic_open, "Website") { openBrowser(WEBSITE_URL) })
		box.addView(Sheets.row(c, R.drawable.ic_doc, "Releases") { openBrowser(RELEASES_URL) })
		box.addView(Sheets.row(c, R.drawable.ic_copy, "Copy version & device info") { copyDiagnostics() })
		wrap.addView(box)
		return wrap
	}

	/** The app itself: identity, version, licence, feedback. About stays last. */
	private fun aboutSection(): LinearLayout {
		val c = this
		val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		wrap.addView(header("ABOUT"))
		val box = card()
		val (v, code) = versionNameCode()
		val ident = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER_HORIZONTAL
			setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 4f))
		}
		ident.addView(ImageView(c).apply {
			setImageResource(R.drawable.ic_launcher)
			contentDescription = "Indexium app icon"
		}, LinearLayout.LayoutParams(Ui.dp(c, 56f), Ui.dp(c, 56f)))
		ident.addView(Ui.text(c, "Indexium", 22f, Ui.INK, Ui.SERIF).apply {
			gravity = Gravity.CENTER
			setPadding(0, Ui.dp(c, 8f), 0, 0)
		})
		ident.addView(Ui.text(c, if (code > 0) "Version $v ($code)" else "Version $v", 12.5f, Ui.MUTED).apply { gravity = Gravity.CENTER })
		ident.addView(Ui.text(c, "Offline PDF reader & study notebooks for Android — no account, nothing leaves your device.", 13f).apply {
			gravity = Gravity.CENTER
			setPadding(0, Ui.dp(c, 8f), 0, 0)
		})
		box.addView(ident)
		box.addView(Sheets.row(c, R.drawable.ic_doc, "Licence (GNU AGPL 3.0)") { showLicence() })
		box.addView(Sheets.row(c, R.drawable.ic_n_comment, "Feedback") { promptFeedbackBrowser() })
		box.addView(Ui.text(c, "Indexium $v — built on MuPDF. Licence: GNU AGPL 3.0. If you give this app to anyone, you must also give them its full source code.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 8f)) })
		wrap.addView(box)
		return wrap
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
