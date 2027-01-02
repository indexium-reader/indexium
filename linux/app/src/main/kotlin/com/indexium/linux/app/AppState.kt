package com.indexium.linux.app

import com.indexium.linux.core.PageOps
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import com.indexium.linux.core.Annot
import com.indexium.linux.core.Art
import com.indexium.linux.core.ArrowVal
import com.indexium.linux.core.Book
import com.indexium.linux.core.Extras
import com.indexium.linux.core.Hits
import com.indexium.linux.core.Library
import com.indexium.linux.core.Mark
import com.indexium.linux.core.NoteLink
import com.indexium.linux.core.Notebooks
import com.indexium.linux.core.Obj
import com.indexium.linux.core.PagePicture
import com.indexium.linux.core.PdfEngine
import com.indexium.linux.core.Pictures
import com.indexium.linux.core.PxRect
import com.indexium.linux.core.RectF
import com.indexium.linux.core.Subject
import com.indexium.linux.core.TextStyle
import com.indexium.linux.core.Widget
import com.indexium.linux.core.prettyName
import java.awt.Desktop
import java.awt.EventQueue
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.Executors
import javax.swing.Timer
import kotlin.math.roundToInt

/** Searching in one document. */
class Search {
	var doc by mutableStateOf<DocState?>(null)
		private set
	val hits = mutableStateListOf<PdfEngine.Hit>()
	var current by mutableStateOf<PdfEngine.Hit?>(null)
		private set
	var running by mutableStateOf(false)
		private set
	var query = ""
		private set
	private var token: PdfEngine.SearchToken? = null

	fun start(d: DocState, q: String) {
		stop()
		if (q.isBlank()) return
		doc = d
		query = q
		running = true
		val from = d.currentPage
		var mine: PdfEngine.SearchToken? = null
		mine = d.engine?.search(q, from, { h ->
			if (token !== mine || hits.size >= MAX) return@search
			// Found from the current page on, listed in page order.
			val at = hits.indexOfFirst { it.page > h.page }.let { if (it < 0) hits.size else it }
			hits.add(at, h)
			if (current == null) show(h)
		}, { _, _ -> }, { if (token === mine) running = false })
		token = mine
	}

	fun show(h: PdfEngine.Hit) {
		current = h
		doc?.jump(h.page, h.quads.firstOrNull()?.get(1) ?: 0f)
	}

	fun step(by: Int) {
		if (hits.isEmpty()) return
		show(hits[(hits.indexOf(current) + by).mod(hits.size)])
	}

	fun stop() {
		token?.stopped = true
		token = null
		hits.clear()
		current = null
		doc = null
		running = false
		query = ""
	}

	private companion object { const val MAX = 2000 }
}

/** A question or form shown over the window. */
sealed interface Dialog {
	/** Writing a new note or changing [note]. */
	class Write(
		val doc: DocState, val title: String, val text: String, val style: TextStyle, val note: Annot? = null, val page: Int = 0,
		val sticky: Boolean = false,
		/** What the note is about, on its page: the card stands beside it. */
		val place: RectF? = null, val done: (Written) -> Unit
	) : Dialog
	class Ask(val title: String, val label: String, val text: String, val action: String = "OK", val done: (String) -> Unit) : Dialog
	class Confirm(val title: String, val text: String, val action: String, val cancelled: () -> Unit = {}, val other: Pair<String, () -> Unit>? = null, val done: () -> Unit) : Dialog
	class Fill(val doc: DocState, val page: Int, val field: Widget) : Dialog
	/** Asks which notebook, for the book in front or to put something in. */
	class PickNotebook(val then: (File) -> Unit) : Dialog
	class NewNotebook(val shared: Boolean = false, val then: (File) -> Unit) : Dialog
	class Crop(val doc: DocState) : Dialog
	class Settings(val page: SettingsPage = SettingsPage.READING) : Dialog
}

/** What came out of [Dialog.Write]. */
class Written(val text: String, val style: TextStyle, val icon: String, val pictures: List<ByteArray>, val files: List<File>, val link: NoteLink?, val linkChanged: Boolean, val kind: NoteKind? = null, val colour: Int? = null)

/** A place on a page, and where that is in the view. */
class PlaceOnPage(val doc: DocState, val at: Offset, val page: Int, val x: Float, val y: Float)

/** Everything the window shows: the Library, the open books, and the notebook beside them. UI thread only. */
class AppState(val settings: Settings, val library: Library) {
	val tools = ToolBox(settings)
	val search = Search()
	val tabs = mutableStateListOf<DocState>()
	/** The book in front, or null for the Library. */
	var book by mutableStateOf<DocState?>(null)
		private set
	var notebook by mutableStateOf<DocState?>(null)
		private set
	/** The one the toolbar and the keyboard work on. */
	private var focused by mutableStateOf<DocState?>(null)
	val active: DocState? get() = focused?.takeIf { it === book || it === notebook } ?: book
	var panel by mutableStateOf<Panel?>(null)
	var dialog by mutableStateOf<Dialog?>(null)
	/** Pictures shown large over everything else. */
	var preview by mutableStateOf<Preview?>(null)
	/** Nothing is asked or shown over the window, so keys are for the page. */
	val quiet get() = dialog == null && preview == null
	var message by mutableStateOf<String?>(null)
		private set
	var spaceHeld = false
	var density = 1f
	/** Goes up when the Library changes. */
	var libraryChanges by mutableIntStateOf(0)
		private set
	var scanning by mutableStateOf(false)
		private set
	/** Something being dragged to the notebook, and where it is in the window. */
	var dragging by mutableStateOf<Offset?>(null)
	/** Where the menu of the right mouse button is open. */
	var pageMenu by mutableStateOf<PlaceOnPage?>(null)
	/** The notebook is open but put away. */
	var notebookHidden by mutableStateOf(false)
	/** Only the pages are shown. */
	var fullScreen by mutableStateOf(false)
	/** The pages ticked in the Pages panel, and whose they are. */
	val chosenPages = mutableStateListOf<Int>()
	var choosing: DocState? = null
	var selectPages by mutableStateOf(false)
	/** Pages copied in the Pages panel, to paste into a notebook. */
	var copiedPages by mutableStateOf<Pair<File, List<Int>>?>(null)

	private val hide = Timer(4500) { message = null }.apply { isRepeats = false }
	private val background = Executors.newSingleThreadExecutor { Thread(it, "library").apply { isDaemon = true } }

	init { library.problem?.let(::say) }

	fun say(s: String) { message = s; hide.restart() }

	/* ---------- books ---------- */

	fun open(f: File, page: Int? = null, y: Float = 0f) {
		val file = try { f.canonicalFile } catch (_: IOException) { f.absoluteFile }
		if (!file.isFile) { say("${file.name} is not there any more"); return }
		val doc = tabs.firstOrNull { it.file == file } ?: notebook?.takeIf { it.file == file }
			?: DocState(file, settings, isNotebook(file), ::say).also(tabs::add)
		if (doc !== notebook) show(doc)
		if (page != null) doc.onReady { doc.jump(page, y) }
	}

	fun isNotebook(f: File) = f.path.startsWith(File(settings.notebooksFolder).path + "/")

	/** The copies folder: PDFs there are yours to change pages in, like notebooks. */
	fun isCopy(f: File) = f.path.startsWith(File(Places.copies.path).path + "/")

	fun show(doc: DocState?) {
		finishTyping()
		if (doc !== book) { remember(); search.stop() }
		book = doc
		focused = doc
		if (doc == null) return
		start(doc)
		if (doc.isNotebook) return
		val b = library.add(doc.file)
		b.opened = System.currentTimeMillis()
		libraryChanged()
	}

	/** Opens the file of a tab when it is looked at for the first time. */
	private fun start(doc: DocState) {
		if (doc.engine != null) return
		val b = library.find(doc.file)
		if (doc.isNotebook) { doc.open(library.notebook(doc.file).page); return }
		if (b != null) {
			doc.title = b.name
			if (b.crop) { val odd = cropOf(b.cropOdd); val even = cropOf(b.cropEven); doc.onReady { doc.crop(odd, even) } }
		}
		doc.open(b?.page ?: 0, b?.layout ?: -1, b?.colour ?: -1)
	}

	fun focus(doc: DocState) {
		if (focused !== doc) focused = doc
		if (doc === book && notebook != null && settings.notebookPlace == Place.FLOAT && settings.notebookAutoHide) hideNotebook()
	}

	/** Runs a [change] of the usual page colour, and shows it in the open books that had the old one. */
	fun usualLook(change: () -> Unit) {
		val usual = tabs.filter { !it.isNotebook && it.colour == it.usualColour }
		change()
		for (d in usual) d.colour = d.usualColour
	}

	/** Makes a subject of the user's own, or changes [old]. */
	fun editSubject(old: Subject?, then: () -> Unit = {}, new: Boolean = false) {
		dialog = Dialog.Ask(if (old == null || new) "New subject" else "Change the subject", "Name: words that find its books, with commas", old?.let { it.name + ": " + it.words.joinToString(", ") } ?: "", "Save") { t ->
			val name = t.substringBefore(':').trim()
			val words = t.substringAfter(':', name).split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
			if (name.isNotEmpty()) {
				if (old != null && !new && old.name != name) library.renameSubject(old.name, name)?.let { say(it); return@Ask }
				library.subjects.removeAll { it.name.equals(name, true) }
				library.subjects.add(Subject(name, words))
				libraryChanged()
			}
			then()
		}
	}

	fun renameSubject(shown: String, then: (String) -> Unit) {
		dialog = Dialog.Ask("Rename subject", "Name", shown, "Rename") { name ->
			val problem = library.renameSubject(shown, name)
			if (problem != null) say(problem) else { libraryChanged(); if (name.isNotBlank()) then(name.trim()) }
		}
	}

	fun renameBook(b: Book) {
		dialog = Dialog.Ask("Rename in the Library", "Name (the file keeps its own)", b.name, "Rename") { name ->
			b.title = name.trim().takeIf { it != prettyName(b.file.name) }.orEmpty()
			tabs.firstOrNull { it.file.path == b.path }?.title = b.name
			libraryChanged()
		}
	}

	fun usualLayout(l: Layout) {
		for (d in tabs) if (!d.isNotebook && d.mode == d.usualMode) d.changeMode(l)
		settings.layout = l
	}

	private fun cropOf(s: String) = s.split(',').mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 4 }?.let { RectF(it[0], it[1], it[2], it[3]) }
	private fun RectF?.asCrop() = if (this == null) "" else "$left,$top,$right,$bottom"

	/** Shows only parts of the pages of a book from now on, or whole pages again (nulls). */
	fun crop(doc: DocState, odd: RectF?, even: RectF?) {
		doc.crop(odd, even)
		library.find(doc.file)?.let { it.crop = odd != null || even != null; it.cropOdd = odd.asCrop(); it.cropEven = even.asCrop(); saveLibrary() }
	}

	fun cropMargins(doc: DocState) {
		say("Looking for the margins…")
		doc.findMargins { crop(doc, doc.cropOdd, doc.cropEven); say(if (doc.cropOdd == null && doc.cropEven == null) "No margins to hide" else "Margins hidden. “More” shows whole pages again.") }
	}

	/** Notes down where the open books are. */
	fun remember() {
		for (d in tabs + listOfNotNull(notebook)) if (d.isNotebook && d.engine != null && d.layout != null) library.notebook(d.file).page = d.currentPage
		for (d in tabs) {
			val b = library.find(d.file) ?: continue
			val e = d.engine ?: continue
			if (d.layout == null) continue
			b.page = d.currentPage
			b.pages = e.pageCount
			b.layout = if (d.mode == d.usualMode) -1 else d.mode.ordinal
			b.colour = if (d.colour == d.usualColour) -1 else d.colour.ordinal
		}
		settings.tabs = tabs.map { it.file.path }
		saveLibrary()
	}

	private fun saveLibrary() = try { library.save() } catch (e: IOException) { say("The Library could not be saved: ${e.message}") }

	fun libraryChanged() { libraryChanges++; saveLibrary() }

	fun closeTab(doc: DocState) = finish(doc) {
		remember()
		if (search.doc === doc) search.stop()
		val i = tabs.indexOf(doc)
		tabs.remove(doc)
		if (book === doc) show(tabs.getOrNull(i.coerceAtMost(tabs.size - 1)))
		settings.tabs = tabs.map { it.file.path }
	}

	/** Saves and closes, or asks what to do when that is not possible. */
	private fun finish(doc: DocState, then: () -> Unit) {
		if (doc.typing != null) finishTyping()
		fun lose() { doc.close(); then() }
		fun save() = doc.finish { error ->
			if (error == null) then()
			else dialog = Dialog.Confirm("“${doc.title}” could not be saved", "$error\n\nCancel and use “Save a copy” to keep your changes.", "Close without saving") { lose() }
		}
		if ((doc.dirty || doc.engine?.pendingEdits == true) && !settings.autosave && !doc.isNotebook)
			dialog = Dialog.Confirm("Save the changes to “${doc.title}”?", "They will be written into the PDF.", "Save", other = "Don't save" to ::lose) { save() }
		else save()
	}

	fun quit(then: () -> Unit) {
		remember()
		val left = ArrayDeque(tabs + listOfNotNull(notebook))
		fun next() {
			val d = left.removeFirstOrNull()
			if (d == null) then() else finish(d) { next() }
		}
		next()
	}

	/** Opens the last tabs again, showing the Library. */
	fun restore() { for (p in settings.tabs) File(p).takeIf { it.isFile }?.let { tabs.add(DocState(it, settings, isNotebook(it), ::say)) } }

	/* ---------- the library ---------- */

	fun addFolder() {
		val f = Files.chooseFolder("Add a folder of PDFs") ?: return
		if (f.path !in library.folders) library.folders.add(f.path)
		libraryChanged()
		update()
	}

	/** Looks for new PDFs in the Library's folders, and then draws covers and finds subjects. */
	fun update() {
		if (scanning) return
		scanning = true
		val folders = library.folders.toList()
		background.execute {
			val found = try { library.scan(folders) } catch (_: Exception) { emptyList() }
			EventQueue.invokeLater {
				val before = library.all.size
				found.filter { !isNotebook(it) }.forEach(library::add)
				val new = library.all.size - before
				if (new > 0) say(if (new == 1) "1 new book" else "$new new books")
				libraryChanged()
				prepare(library.all.filter { (it.words == null || !library.cover(it).exists()) && it.file.isFile })
			}
		}
	}

	private fun prepare(books: List<Book>) {
		background.execute {
			for ((i, b) in books.withIndex()) {
				val words = try { library.prepare(b) } catch (_: Exception) { "" }
				EventQueue.invokeLater { b.words = words; if (i % 12 == 11) libraryChanged() }
			}
			EventQueue.invokeLater { scanning = false; libraryChanged() }
		}
	}

	fun addBooks(files: List<File>) {
		files.forEach(library::add)
		libraryChanged()
		update()
	}

	/* ---------- the notebook ---------- */

	fun notebookFolder() = File(settings.notebooksFolder)
	fun notebooks(): List<File> = notebookFolder().takeIf { it.isDirectory }?.let(Notebooks::list).orEmpty()

	/** The folder inside the notebooks folder that [f] is in, or "" when it is not in one. */
	fun folderOf(f: File): String = f.parentFile.path.removePrefix(notebookFolder().path).trim('/')

	/** The book's own notebook, when it still exists. */
	fun ownNotebook(): File? = book?.let { library.find(it.file)?.notebook }?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }

	/** Shows or puts away the notebook of the book in front, or asks which one it is. */
	fun toggleNotebook() {
		val d = notebook
		when {
			d == null -> withNotebook { }
			notebookHidden -> { notebookHidden = false; focused = d }
			else -> hideNotebook()
		}
	}

	fun hideNotebook() {
		finishTyping()
		notebookHidden = true
		if (focused === notebook) focused = book
		notebook?.save()
	}

	/** Runs [then] with a notebook open: the one there is, the book's own, or the one the user picks. */
	private fun withNotebook(then: () -> Unit) {
		if (notebook != null) { then(); return }
		val f = ownNotebook()
		if (f != null) openNotebook(f, then) else dialog = Dialog.PickNotebook { openNotebook(it, then) }
	}

	/** Opens [f] with the book in front; it becomes that book's notebook. */
	fun openNotebook(f: File, then: () -> Unit = {}) {
		fun open() {
			val file = f.canonicalFile
			val tab = tabs.firstOrNull { it.file == file }
			if (tab != null) {
				// One file can't be open twice, or the two would overwrite each other's changes.
				finish(tab) { tabs.remove(tab); if (book === tab) show(tabs.firstOrNull { !it.isNotebook }); open(file, then) }
			} else open(file, then)
		}
		if (notebook?.file == f.canonicalFile) { notebookHidden = false; then(); return }
		closeNotebook(::open)
	}

	private fun open(f: File, then: () -> Unit) {
		val d = DocState(f, settings, true, ::say)
		notebook = d
		notebookHidden = false
		focused = d
		d.open(library.notebook(f).page, colour = PageColour.DAY.ordinal)
		d.onReady(then)
		settings.lastNotebook = f.path
		book?.let { library.find(it.file) }?.let { b ->
			b.notebook = f.path
			library.notebook(f).let { if (it.book.isEmpty() && !it.shared) it.book = b.path }
			saveLibrary()
		}
	}

	fun closeNotebook(then: () -> Unit = {}) {
		val d = notebook ?: return then()
		finish(d) { remember(); if (search.doc === d) search.stop(); if (focused === d) focused = book; notebook = null; then() }
	}

	/** The book a notebook belongs to, or one that uses it. */
	fun bookOf(nb: File): Book? = library.notebook(nb).book.takeIf { it.isNotEmpty() }?.let { library.find(File(it)) } ?: library.all.firstOrNull { it.notebook == nb.path }

	/** From a notebook in a tab to its book, with the notebook beside it. */
	fun backToBook(nb: DocState) {
		val b = bookOf(nb.file)?.takeIf { it.file.isFile } ?: return say("The book of this notebook is not in the Library")
		open(b.file)
		openNotebook(nb.file)
	}

	fun deleteNotebook(f: File) {
		val users = library.all.count { it.notebook == f.path }
		val more = if (users > 1) " It is used with $users books." else ""
		dialog = Dialog.Confirm("Delete “${prettyName(f.name)}”?", "The notebook goes to the wastebasket.$more The books themselves are not changed.", "Delete") {
			fun go() {
				try { Files.trash(f) } catch (e: IOException) { say("Not deleted: ${e.message}"); return }
				library.notebookMoved(f, null)
				if (settings.lastNotebook == f.path) settings.lastNotebook = ""
				libraryChanged()
				say("Moved to the wastebasket")
			}
			val tab = tabs.firstOrNull { it.file == f }
			when {
				notebook?.file == f -> closeNotebook(::go)
				tab != null -> finish(tab) { tabs.remove(tab); if (book === tab) show(tabs.firstOrNull()); go() }
				else -> go()
			}
		}
	}

	/** Puts a notebook in a folder inside the notebooks folder. */
	fun moveNotebook(f: File) {
		dialog = Dialog.Ask("Move “${prettyName(f.name)}”", "Folder (empty for none)", folderOf(f), "Move") { name ->
			val into = if (name.isBlank()) notebookFolder() else File(notebookFolder(), Notebooks.safe(name))
			val to = File(into, f.name)
			fun go() {
				into.mkdirs()
				if (to.exists() || !f.renameTo(to)) { say("Not moved. A notebook with this name may be there already."); return }
				library.notebookMoved(f, to)
				if (settings.lastNotebook == f.path) settings.lastNotebook = to.path
				libraryChanged()
			}
			val tab = tabs.firstOrNull { it.file == f }
			if (to != f) when {
				notebook?.file == f -> closeNotebook { go(); openNotebook(to) }
				tab != null -> finish(tab) { tabs.remove(tab); if (book === tab) show(null); go() }
				else -> go()
			}
		}
	}

	/** Changes which pages a notebook has: [order] lists the old pages, with -1 for each new one. */
	fun arrange(nb: DocState, order: List<Int>, show: Int?, then: () -> Unit = {}, start: PdfEngine.(done: (String?) -> Unit) -> Unit) {
		// The rule itself, not only hidden menus: pages change only in notebooks, your copies and your own PDFs.
		if (!mayArrange(nb)) { say("Pages can only change in a notebook or in your copy"); return }
		finishTyping()
		nb.editPages(show, start) { library.notebookArranged(nb.file, order); library.bookArranged(nb.file, order); saveLibrary(); then() }
	}

	private fun pagesOf(nb: DocState) = (0 until nb.engine!!.pageCount).toList()

	fun addPage(nb: DocState, after: Int = nb.currentPage, then: () -> Unit = {}) {
		val all = pagesOf(nb)
		arrange(nb, all.take(after + 1) + -1 + all.drop(after + 1), after + 1, then) { addPage(after, settings.paper, it) }
	}

	/** Adds one empty page after [after] for notes. In an original the page goes into your copy in Indexium Copies, made on the first such add. */
	fun addBlankPage(nb: DocState, after: Int = nb.currentPage, then: () -> Unit = {}) {
		if (!settings.blankPages) { say("Turn on “Blank pages in a book” in Settings, Reading, first"); return }
		if (nb.isNotebook || mayArrange(nb)) { addPage(nb, after, then); return }
		finishTyping()
		fun inCopy(copy: File, fresh: Boolean) {
			open(copy, after + 1)
			val madeDoc = tabs.firstOrNull { it.file == (try { copy.canonicalFile } catch (_: IOException) { copy.absoluteFile }) } ?: return
			madeDoc.onReady {
				addPage(madeDoc, after) {
					if (fresh) {
						library.copyMarks(nb.file, copy, after)
						library.find(copy)?.let { it.notebook = library.find(nb.file)?.notebook.orEmpty() }
						saveLibrary()
					}
					then()
				}
			}
		}
		library.copyOf(nb.file)?.takeIf { isCopy(it) || library.isMade(it) }?.let { inCopy(it, false); return }
		val folder = Places.copies
		val dest = freeCopyFile(folder, nb)
		dialog = Dialog.Confirm("Add a blank page to your copy?", "“${nb.title}” is an original, so its pages stay as they are. Your copy will be saved in ${folder.path} with a blank page after page ${after + 1}, and opened.", "Add the blank page to my copy") {
			val e = nb.engine
			if (e == null) { say("This PDF is not open"); return@Confirm }
			fun convert() {
				e.saveCopy(dest) { error ->
					if (error != null) say("Not saved: $error")
					else {
						library.setMade(dest); library.setCopyOf(nb.file, dest); saveLibrary()
						inCopy(dest, true)
					}
				}
			}
			if (nb.dirty || e.pendingEdits) nb.save { if (it == null) convert() else say("Not saved: $it") } else convert()
		}
	}

	/** A name in Indexium Copies that is not taken, for the copy of [nb]. */
	private fun freeCopyFile(folder: File, nb: DocState): File {
		folder.mkdirs()
		val stem = nb.file.nameWithoutExtension + " (with my blank pages)"
		return generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) "$stem.pdf" else "$stem $it.pdf") }.first { !it.exists() }
	}

	fun deletePages(nb: DocState, pages: List<Int>, then: () -> Unit = {}) {
		val left = pagesOf(nb) - pages.toSet()
		if (left.isEmpty()) { say("At least one page has to stay"); return }
		val what = if (pages.size == 1) "page ${pages[0] + 1}" else "${pages.size} pages"
		dialog = Dialog.Confirm("Delete $what?", "Everything on ${if (pages.size == 1) "it" else "them"} goes too. Undo brings it back.", "Delete") {
			arrange(nb, left, left.indexOfLast { it <= pages.min() }.coerceAtLeast(0), then) { arrangePages(left, it) }
		}
	}

	/** Notebooks, copies in Indexium Copies and PDFs made with Indexium may have their pages changed. Every other PDF is somebody's original. */
	fun mayArrange(doc: DocState) = doc.isNotebook || isCopy(doc.file) || library.isMade(doc.file)

	/** Moves [pages] to the place of page [target]: in the file itself when it is the user's own, otherwise in a new PDF. */
	fun movePages(doc: DocState, pages: List<Int>, target: Int) {
		val all = pagesOf(doc)
		val order = PageOps.moved(all.size, pages, target)
		if (order == all) return
		val show = order.indexOf(pages.min())
		if (mayArrange(doc)) { arrange(doc, order, show, { chosenPages.clear() }) { arrangePages(order, it) }; return }
		val what = if (pages.size == 1) "page ${pages[0] + 1}" else "${pages.size} pages"
		dialog = Dialog.Confirm("Save as a new PDF to move $what?", "“${doc.title}” is an original, so it stays as it is. The new PDF gets the new order, with all your notes, and opens in a tab. There you can move pages freely.", "Save as…") {
			finishTyping()
			val to = Files.saveTo("Save the new PDF", doc.file.nameWithoutExtension + " (my order).pdf", doc.file.parentFile)?.let { if (it.name.endsWith(".pdf", true)) it else File(it.path + ".pdf") } ?: return@Confirm
			if (openHere(to)) { say("${to.name} is open. Choose another name."); return@Confirm }
			doc.engine?.saveArranged(order, to) { error ->
				if (error != null) { say("Not saved: $error"); return@saveArranged }
				chosenPages.clear()
				library.setMade(to)
				open(to, show)
				say("Saved as ${to.name}. The original is unchanged.")
			}
		}
	}

	private fun openHere(f: File) = f.canonicalFile.let { c -> (tabs + listOfNotNull(notebook)).any { it.file == c } }

	/** Pastes the copied pages after page [after], or at the end. */
	fun pastePages(nb: DocState, after: Int? = null) {
		val (from, pages) = copiedPages ?: return say("Copy pages in the Pages panel first")
		val all = pagesOf(nb)
		val at = if (after == null) all.size else after + 1
		val source = (tabs + nb).firstOrNull { it.file == from }
		fun go() = arrange(nb, all.take(at) + pages.map { -1 } + all.drop(at), at, { say("Added ${count(pages.size, "page")}") }) { insertPages(at, from, pages, it) }
		// Read from the file, so what is on screen has to be in it first.
		if (source?.engine != null) source.save { if (it == null) go() } else go()
	}

	fun copyPages(doc: DocState, pages: List<Int>) {
		copiedPages = doc.file to pages
		say("Copied ${count(pages.size, "page")}. Paste ${if (pages.size == 1) "it" else "them"} into a notebook.")
	}

	fun count(n: Int, what: String) = "$n $what" + if (n == 1) "" else "s"

	/** Makes the notebook beside the book the page in front. */
	fun notebookToTab() { val f = notebook?.file ?: return; closeNotebook { open(f) } }

	fun renameNotebook(f: File) {
		dialog = Dialog.Ask("Rename notebook", "Name", prettyName(f.name), "Rename") { name ->
			val open = notebook?.takeIf { it.file == f } ?: tabs.firstOrNull { it.file == f }
			fun go() {
				val to = try { Notebooks.rename(f, name) } catch (e: IOException) { say(e.message ?: "That did not work"); f }
				library.notebookMoved(f, to)
				if (settings.lastNotebook == f.path) settings.lastNotebook = to.path
				libraryChanged()
				if (open != null) openNotebook(to)
			}
			when (open) { null -> go(); notebook -> closeNotebook(::go); else -> finish(open) { tabs.remove(open); if (book === open) show(null); go() } }
		}
	}

	/** The notebooks that suit a book or are meant for its subject, the one used last first. */
	fun notebooksFor(doc: DocState): List<File> = library.find(doc.file)?.let { b -> library.notebooksFor(b, notebooks(), ::folderOf) }.orEmpty().filter { it.path != doc.file.path }

	/** Runs [then] with the notebook meant for [doc]: the only one that suits it, or the one the user picks. */
	fun whichNotebook(doc: DocState, then: (File) -> Unit) = notebooksFor(doc).singleOrNull()?.let(then) ?: run { dialog = Dialog.PickNotebook(then) }

	/** Puts words or a picture from [place] of the book in notebook [into], with a line that leads back to it. */
	fun toNotebook(from: DocState, into: File, page: Int, place: RectF, text: String, picture: BufferedImage? = null, at: Offset? = null) {
		val nb = notebook
		if (nb == null || nb.file != into.canonicalFile) {
			if (into.canonicalFile == from.file) say("This is already in the notebook") else openNotebook(into) { toNotebook(from, into, page, place, text, picture) }
			return
		}
		if (nb === from) { say("This is already in the notebook"); return }
		notebookHidden = false
		nb.onReady {
			val b = library.find(from.file)
			val label = "${from.title.take(40)} · p.${page + 1}"
			val link = NoteLink('p', key = from.file.name + "|" + from.file.length(), name = from.file.name, page = page, y = place.top, uri = from.file.toURI().toString())
			val ex = Extras(link = link, setLink = true)
			val drop = at?.let { nb.toPage(it) }?.let { (p, x, dy) -> Triple(p, x.coerceIn(20f, nb.pageSize(p).width - 120f), dy.coerceIn(20f, nb.pageSize(p).height - 40f)) }
			val here = drop?.first ?: nb.currentPage
			val size = nb.pageSize(here)
			val x = drop?.second ?: 36f
			val o = if (picture != null) null else Obj(Obj.TEXTBOX, RectF(x, 0f, maxOf(x + 90f, size.width - 36f), 20f), color = SOURCE, design = Art.PLAIN_SRC, label = label, text = text.trim()).also { it.style = TextStyle(pt = 14) }
			o?.let(Art::fit)
			val long = picture?.let { if (it.width >= it.height) minOf(300f, size.width - x - 30f) else 260f } ?: 0f
			val height = o?.box?.height() ?: (picture!!.height * long / maxOf(picture.width, picture.height) + 12f)

			fun put(p: Int, top: Float) {
				val keep: (Int) -> Unit = {
					nb.goToPage(p, top)
					library.marks.add(Mark(from.file.path, page, place, nb.file.path, p, top))
					if (b != null && b.notebook.isEmpty()) b.notebook = nb.file.path
					libraryChanged()
					say("Added to ${nb.title}")
				}
				if (o != null) { o.box.offset(0f, top - o.box.top); nb.edit(p, keep) { addObj(p, o, emptyList(), ex, it) } }
				else nb.edit(p, keep) { addPicture(p, x, top, Pictures.jpeg(picture!!), picture.width, picture.height, long, label, ex, Art.PLAIN_SRC, it) }
			}
			if (drop != null) { put(drop.first, drop.third); return@onReady }
			// Under what is already there, or on a new page when it doesn't fit.
			nb.engine!!.annots(here) { notes ->
				val top = (notes.filter { !it.hidden }.maxOfOrNull { Hits.box(it).bottom } ?: 48f) + 8f
				if (top + height <= size.height - 30f || notes.isEmpty()) put(here, top) else addPage(nb, here) { put(here + 1, 60f) }
			}
		}
	}

	/** The places of a page of a book that were taken into a notebook. */
	fun marksOn(doc: DocState, page: Int): List<Mark> = libraryChanges.let { library.marks.filter { it.page == page && it.book == doc.file.path } }

	/** The corner mark under a point of the page. */
	fun markAt(doc: DocState, page: Int, x: Float, y: Float): Mark? {
		if (doc !== book) return null
		val near = MARK_SIZE * density / doc.zoom
		return marksOn(doc, page).firstOrNull { kotlin.math.abs(x - it.rect.right) < near && kotlin.math.abs(y - it.rect.top) < near }
	}

	fun openMark(m: Mark) {
		val f = File(m.notebook)
		if (!f.isFile) { say("That notebook is gone"); return }
		openNotebook(f) { notebook?.jump(m.notebookPage, m.y) }
	}

	/** The selected words, highlight or area of the book, to notebook [into]. */
	fun selectionToNotebook(doc: DocState, into: File, at: Offset? = null) {
		val sel = doc.textSel
		val area = doc.area
		val note = doc.selectedNote
		when {
			sel != null -> toNotebook(doc, into, sel.page, around(doc.selectedQuads), doc.selectedText, at = at)
			area != null -> picture(doc, area) { toNotebook(doc, into, area.first, area.second, "", it, at) }
			note != null -> {
				val page = doc.selected!!.first
				val words = doc.wordsOf(page, note)
				if (words.isBlank()) say("There are no words to take over") else toNotebook(doc, into, page, RectF(note.rect), words, at = at)
			}
		}
		doc.clearSelection()
	}

	private fun around(quads: List<FloatArray>) = RectF.empty().also { r -> for (q in quads) for (k in 0 until 8 step 2) r.union(q[k], q[k + 1]) }

	/** A sharp picture of part of a page. */
	fun picture(doc: DocState, area: Pair<Int, RectF>, done: (BufferedImage) -> Unit) {
		val (page, r) = area
		val size = doc.pageSize(page)
		val scale = minOf(3f, 2400f / maxOf(r.width(), r.height()))
		val full = (size.width * scale).roundToInt()
		val region = PxRect(
			(r.left * scale).roundToInt().coerceIn(0, full), (r.top * scale).roundToInt().coerceAtLeast(0),
			(r.right * scale).roundToInt().coerceIn(0, full), (r.bottom * scale).roundToInt().coerceAtMost((size.height * scale).roundToInt())
		)
		if (region.width < 1 || region.height < 1) return
		doc.engine?.render(page, full, region) { p -> if (p == null) say("The picture could not be made") else done(p.toBuffered()) }
	}

	private fun PagePicture.toBuffered() = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also { im ->
		val px = IntArray(width * height) { i ->
			val o = i * 4
			(bgra[o + 2].toInt() and 255 shl 16) or (bgra[o + 1].toInt() and 255 shl 8) or (bgra[o].toInt() and 255)
		}
		im.setRGB(0, 0, width, height, px, 0, width)
	}

	/* ---------- links ---------- */

	fun follow(l: NoteLink) {
		if (l.isWeb) { askToBrowse(l.url); return }
		val direct = try { if (l.uri.startsWith("file:")) File(URI(l.uri)) else null } catch (_: Exception) { null }
		val f = direct?.takeIf { it.isFile } ?: library.findNamed(l.name)?.file
		if (f == null) say("“${prettyName(l.name)}” is not in the Library") else open(f, l.page, l.y)
	}

	/** Shows the whole address before opening it: the words of a link can say something else. */
	fun askToBrowse(url: String) {
		if (!NoteLink.isSafeWeb(url)) browse(url) else dialog = Dialog.Confirm("Open this link?", url.trim(), "Open", other = "Copy it" to { Files.copy(url); say("Copied") }) { browse(url) }
	}

	/** Opens a web or mail address. Anything else a PDF asks for is refused. */
	fun browse(url: String) {
		if (!NoteLink.isSafeWeb(url)) { say("This link is not a web address, so it was not opened"); return }
		// xdg-open works on every desktop; Java's own way needs GNOME libraries.
		try { ProcessBuilder("xdg-open", url).start() } catch (_: IOException) {
			try { Desktop.getDesktop().browse(URI(url)) } catch (_: Exception) { Files.copy(url); say("No browser was found. The address is copied.") }
		}
	}

	fun showInFolder(f: File) {
		try { ProcessBuilder("xdg-open", f.parent).start() } catch (_: IOException) { Files.copy(f.path); say("The path is copied: ${f.path}") }
	}

	/* ---------- notes ---------- */

	fun mark(doc: DocState, page: Int, quads: List<FloatArray>, kind: MarkKind, colour: Int, note: Written? = null) =
		doc.edit(page) { done -> addMarkup(page, kind.type, quads, colour, note?.text, note?.style, note?.pictures.orEmpty(), note?.let(::extras), done) }

	private fun extras(w: Written) = Extras(link = w.link, setLink = w.linkChanged, files = w.files)

	private fun write(d: Dialog.Write) { dialog = d }

	/** A sticky note at a point; [towards] a place on the page it points at. */
	fun newNote(doc: DocState, page: Int, x: Float, y: Float, towards: Offset? = null) = write(Dialog.Write(doc, "New note", "", settings.textStyle.copy(), page = page, sticky = true, place = RectF(x, y, x + 20f, y + 20f)) { w ->
		val arrow = towards?.let { ArrowVal(0, it.x, it.y, anchored = true) }
		val ex = Extras(link = w.link, setLink = w.linkChanged, files = w.files, cat = w.kind?.name, arrow = arrow, setArrow = arrow != null)
		doc.edit(page, { doc.selected = page to it }) { done -> addNote(page, x, y, w.colour ?: tools.colour(Tool.NOTE), w.text, w.style, w.icon, w.pictures, ex, done) }
		tools.tool = Tool.SELECT
	})

	/** A note in the margin beside the selected words, with an arrow to them. */
	fun noteWithArrow(doc: DocState) {
		val sel = doc.textSel ?: return
		val r = around(doc.selectedQuads)
		doc.clearSelection()
		newNote(doc, sel.page, doc.pageSize(sel.page).width - 34f, maxOf(4f, r.centerY() - 10f), Offset(r.right + 2f, r.centerY()))
	}

	/** Copies a link to a place in this PDF, which can be put in a note anywhere. */
	fun copyLink(doc: DocState, page: Int, y: Float) {
		Files.copy(NoteLink('p', key = doc.file.name + "|" + doc.file.length(), name = doc.file.name, page = page, y = y, uri = doc.file.toURI().toString()).clip())
		say("Link to page ${page + 1} copied. Add it to a note with the link button.")
	}

	/* ---------- typing on the page ---------- */

	/** Starts typing at a point of the page: plain text up to the right margin, or in a [box]. */
	fun typeAt(doc: DocState, page: Int, x: Float, y: Float, box: Boolean = false) {
		val size = doc.pageSize(page)
		val style = settings.textStyle.copy()
		// Room for a few words, also when the click was near the right edge.
		val left = x.coerceIn(4f, maxOf(4f, size.width - 160f))
		val top = (if (box) y else y - style.pt * 0.7f).coerceIn(2f, maxOf(2f, size.height - 24f))
		val right = if (box) minOf(size.width - 8f, left + 190f) else size.width - 12f
		doc.clearSelection()
		doc.typing = Typing(page, Obj(if (box) Obj.TEXTBOX else Obj.TYPEWRITER, RectF(left, top, right, top + style.pt * 1.6f), color = tools.colour(Tool.TEXT), style = style), null)
		tools.tool = Tool.SELECT
	}

	/** Puts what is being typed on its page. */
	fun finishTyping() {
		for (doc in setOfNotNull(book, notebook)) {
			val t = doc.typing ?: continue
			doc.typing = null
			val o = t.obj
			o.text = t.text.value.text.trimEnd()
			o.style = t.text.style
			settings.textStyle = o.style.base()
			val note = t.note
			val blank = o.text.isBlank()
			if (note != null) doc.hide(emptySet(), t.page)
			when {
				note == null && blank -> { }
				note == null -> {
					Art.autoSize(o, 24f, o.box.width())
					doc.edit(t.page) { addObj(t.page, o, emptyList(), onDone = it) }
				}
				blank && note.pics == 0 && note.files.isEmpty() -> doc.edit(t.page) { deleteAnnots(t.page, listOf(note.id), it) }
				o.text != note.text || o.style.json() != note.obj?.style?.json() -> { Art.fit(o); doc.edit(t.page) { updateObj(t.page, note.id, o, it) } }
			}
		}
	}

	/** Ends typing without keeping it; a note that was there before is deleted. */
	fun dropTyping(doc: DocState) {
		val t = doc.typing ?: return
		doc.typing = null
		t.note?.let { n -> doc.hide(emptySet(), t.page); doc.edit(t.page) { deleteAnnots(t.page, listOf(n.id), it) } }
	}

	/** Goes on with the text in the large form, where pictures, files and a link can be added. */
	fun typingToDialog(doc: DocState) {
		val t = doc.typing ?: return
		doc.typing = null
		val o = t.obj
		o.text = t.text.value.text
		if (t.note != null) { doc.hide(emptySet(), t.page); writeNote(doc, t.page, t.note, o.text, t.text.style); return }
		write(Dialog.Write(doc, "New text box", o.text, t.text.style, page = t.page, place = RectF(o.box)) { w ->
			if (w.text.isBlank() && w.pictures.isEmpty()) return@Write
			o.text = w.text; o.style = w.style
			Art.autoSize(o, 40f, o.box.width())
			doc.edit(t.page, { doc.selected = t.page to it }) { done -> addObj(t.page, o, w.pictures, extras(w), done) }
		})
	}

	/** A highlight with a note in it. */
	fun markWithNote(doc: DocState) {
		val sel = doc.textSel ?: return
		val quads = doc.selectedQuads
		write(Dialog.Write(doc, "Note on “${doc.selectedText.take(40)}”", "", settings.textStyle.copy(), page = sel.page, place = around(quads)) { w ->
			mark(doc, sel.page, quads, MarkKind.HIGHLIGHT, settings.colours[0], w)
			doc.clearSelection()
		})
	}

	/** A text box in the free space beside the selected words, with an arrow to them. */
	fun textWithArrow(doc: DocState) {
		val sel = doc.textSel ?: return
		val r = around(doc.selectedQuads)
		write(Dialog.Write(doc, "Text with an arrow to “${doc.selectedText.take(40)}”", "", settings.textStyle.copy(), page = sel.page, place = around(doc.selectedQuads)) { w ->
			if (w.text.isBlank()) return@Write
			val size = doc.pageSize(sel.page)
			val o = Obj(Obj.TEXTBOX, RectF(0f, 0f, 0f, 0f), color = tools.colour(Tool.TEXT), style = w.style, text = w.text)
			Art.autoSize(o, 40f, 150f)
			val taken = doc.notes[sel.page].orEmpty().map(Hits::box)
			val bw = o.box.width()
			val bh = o.box.height()
			fun free(b: RectF) = b.top >= 4 && b.bottom <= size.height - 4 && taken.none { b.left < it.right && b.right > it.left && b.top < it.bottom && b.bottom > it.top }
			val left = size.width - bw - 6f
			// The nearest free height in the right margin.
			val top = generateSequence(0f) { if (it > 0) -it else -it + 12f }.take(150).map { r.centerY() - bh / 2 + it }.firstOrNull { free(RectF(left, it, left + bw, it + bh)) }
				?: (r.centerY() - bh / 2).coerceIn(4f, maxOf(4f, size.height - bh - 4f))
			o.box = RectF(left, top, left + bw, top + bh)
			o.arrowOn = true; o.arrowMode = 0; o.arrowAnchored = true
			o.tipX = minOf(r.right + 2f, left - 14f); o.tipY = r.centerY()
			doc.edit(sel.page, { doc.selected = sel.page to it }) { done -> addObj(sel.page, o, w.pictures, extras(w), done) }
			doc.clearSelection()
		})
	}

	fun editNote(doc: DocState, page: Int, a: Annot) {
		if (a.isInk || a.isShape || a.isAttachment || a.isPicture) return
		if (a.obj?.kind == Obj.STAMP) {
			dialog = Dialog.Ask("Change the stamp", "Words", a.obj!!.label) { t -> if (t.isNotBlank()) doc.edit(page) { updateObj(page, a.id, a.obj!!.copy().apply { label = t.trim() }, it) } }
			return
		}
		if (a.obj?.isText == true && a.obj!!.design != Art.PLAIN_SRC) {
			doc.selected = null
			doc.typing = Typing(page, a.obj!!.copy(), a)
			doc.hide(setOf(a.id), page)
			return
		}
		writeNote(doc, page, a, a.text, (a.obj?.style ?: a.style ?: TextStyle()).copy())
	}

	private fun writeNote(doc: DocState, page: Int, a: Annot, text: String, style: TextStyle) {
		write(Dialog.Write(doc, "Edit note", text, style, a, page, a.isNote, Hits.box(a)) { w ->
			val id = a.id
			val o = a.obj?.copy()
			// One step per kind of change, each on the id the last one gave.
			fun rest(id: Int) {
				doc.selected = page to id
				if (w.pictures.isNotEmpty()) doc.edit(page, { doc.selected = page to it }) { addPictures(page, id, w.pictures, it) }
				if (w.linkChanged || w.files.isNotEmpty() || w.kind?.name.orEmpty() != a.cat)
					doc.edit(page) { setExtras(page, id, Extras(link = w.link, setLink = w.linkChanged, files = w.files, cat = w.kind?.name ?: ""), it) }
				if (a.isNote && (w.icon != a.icon || w.colour != null)) doc.edit(page) { setIcon(page, id, w.icon, w.colour, it) }
			}
			if (o != null) { o.text = w.text; o.style = w.style; doc.edit(page, ::rest) { updateObj(page, id, o, it) } }
			else doc.edit(page, ::rest) { setText(page, id, w.text, w.style, it) }
		})
	}

	fun reply(doc: DocState, page: Int, a: Annot) {
		dialog = Dialog.Ask("Reply", "Your reply", "", "Reply") { t -> if (t.isNotBlank()) doc.edit(page) { addReply(page, a.id, t, it) } }
	}

	/** Adds an arrow, changes its shape, or takes it away: straight, bent, curved, none. */
	fun nextArrow(doc: DocState, page: Int, a: Annot) {
		val box = Hits.box(a)
		val old = Hits.arrowOf(a)
		val arrow = when {
			old == null -> ArrowVal(0, if (box.left > 90) box.left - 60 else box.right + 60, box.centerY() + 30)
			old.mode == 2 -> null
			else -> old.copy().apply {
				mode++
				if (ex.isNaN()) { ex = (box.centerX() + tx) / 2; ey = ty }
			}
		}
		doc.edit(page, { doc.selected = page to it }) { setArrow(page, a.id, arrow, it) }
	}

	fun recolour(doc: DocState, page: Int, a: Annot, c: Int) = doc.edit(page, { doc.selected = page to it }) { recolor(page, a.id, c, it) }

	fun delete(doc: DocState) {
		val (page, _) = doc.selected ?: return
		val a = doc.selectedNote ?: return
		val replies = doc.notes[page].orEmpty().filter { it.replyTo == a.id }.map { it.id }
		doc.selected = null
		doc.edit(page) { deleteAnnots(page, replies + a.id, it) }
	}

	fun duplicate(doc: DocState, page: Int, a: Annot) {
		val o = a.obj?.copy() ?: return
		o.box.offset(12f, 12f)
		if (o.hasTip && !o.arrowAnchored) { o.tipX += 12f; o.tipY += 12f }
		doc.edit(page, { doc.selected = page to it }) { duplicateObj(page, a.id, o, it) }
	}

	private fun addPicture(doc: DocState, page: Int, x: Float, y: Float, im: BufferedImage) {
		val size = doc.pageSize(page)
		val long = minOf(220f, size.width - x - 10f).coerceAtLeast(40f)
		doc.edit(page, { doc.selected = page to it }) { addPicture(page, x, y, Pictures.jpeg(im), im.width, im.height, long, onDone = it) }
		tools.tool = Tool.SELECT
	}

	/** Shows a picture on the page large. */
	fun showPicture(doc: DocState, page: Int, a: Annot) {
		doc.engine?.loadPictures(page, a.id) { l ->
			if (l.isNotEmpty()) preview = Preview(l.map(::Shown))
			else picture(doc, page to RectF(Hits.box(a))) { preview = Preview(listOf(Shown(Pictures.png(it)))) }
		}
	}

	fun placePicture(doc: DocState, page: Int, x: Float, y: Float) {
		for ((i, f) in Files.choosePictures().withIndex()) try {
			addPicture(doc, page, x + i * 14, y + i * 14, Pictures.load(f))
		} catch (e: Exception) { say("${f.name} could not be read as a picture") }
	}

	fun placeStamp(doc: DocState, page: Int, x: Float, y: Float) {
		val s = tools.stamp
		val o = Obj(Obj.STAMP, RectF(x, y, x, y + 24f), color = s.colour, design = s.design, label = s.label)
		doc.edit(page, { doc.selected = page to it }) { addObj(page, o, emptyList(), onDone = it) }
		// One stamp for each time the tool is taken.
		tools.tool = Tool.SELECT
	}

	fun placeFile(doc: DocState, page: Int, x: Float, y: Float) {
		val f = Files.chooseAny().firstOrNull() ?: return
		doc.edit(page, { doc.selected = page to it }) { addAttachment(page, x, y, f, settings.colours[2], it) }
		tools.tool = Tool.SELECT
	}

	/** Pastes a picture or words at [place], or in the middle of what is on screen. */
	fun paste(doc: DocState, place: Triple<Int, Float, Float>? = null) {
		val (page, x, y) = place?.let { (p, x, y) -> Triple(p, x + 100, y) } ?: doc.toPage(Offset(doc.view.width / 2, doc.view.height / 3)) ?: return
		val picture = Files.pastedPicture()
		if (picture != null) { addPicture(doc, page, maxOf(10f, x - 100), y, picture); return }
		val text = Files.pastedText()?.takeIf { it.isNotBlank() } ?: return
		val o = Obj(Obj.TEXTBOX, RectF(maxOf(10f, x - 100), y, 0f, 0f), color = tools.colour(Tool.TEXT), style = settings.textStyle.copy(), text = text.trim().take(5000))
		Art.autoSize(o, 40f, 260f)
		doc.edit(page, { doc.selected = page to it }) { addObj(page, o, emptyList(), onDone = it) }
	}

	fun saveAttached(name: String?, bytes: ByteArray?) {
		if (name == null || bytes == null) { say("The file could not be read from the PDF"); return }
		val to = Files.saveTo("Save the attached file", name) ?: return
		try { to.writeBytes(bytes); say("Saved as ${to.name}") } catch (e: IOException) { say("Not saved: ${e.message}") }
	}

	fun fillIn(doc: DocState, page: Int, w: Widget) {
		if (w.type == com.artifex.mupdf.fitz.PDFWidget.TYPE_CHECKBOX || w.type == com.artifex.mupdf.fitz.PDFWidget.TYPE_RADIOBUTTON) setField(doc, page, w, null)
		else dialog = Dialog.Fill(doc, page, w)
	}

	fun setField(doc: DocState, page: Int, w: Widget, value: String?) = doc.edit(page, { doc.engine?.widgets(page) { doc.widgets[page] = it } }) { setWidget(page, w.id, value, it) }

	/* ---------- files ---------- */

	fun saveAs(doc: DocState) {
		val to = Files.saveTo("Save a copy", doc.file.name) ?: return
		doc.engine?.saveCopy(to) { error -> made(to, error); say(if (error == null) "Saved as ${to.name}" else "Not saved: $error") }
	}

	/** Remembers that the user made this PDF, so its pages can be moved later. */
	private fun made(f: File, error: String?) { if (error == null) { library.setMade(f); saveLibrary() } }

	fun saveText(name: String, text: String) {
		val to = Files.saveTo("Save as", name) ?: return
		try { to.writeText(text); say("Saved as ${to.name}") } catch (e: IOException) { say("Not saved: ${e.message}") }
	}

	fun export(doc: DocState, pages: List<Int>) {
		val to = Files.saveTo("Save the pages as a new PDF", doc.title + if (pages.size == 1) " p.${pages[0] + 1}.pdf" else " pages.pdf") ?: return
		doc.engine?.exportPages(pages, to) { error -> made(to, error); say(if (error == null) "Saved ${pages.size} pages as ${to.name}" else "Not saved: $error") }
	}

	/** The pages that have notes, as a PDF of their own. */
	fun exportNoted(doc: DocState) {
		val pages = doc.marks.indices.filter { doc.marks[it] != 0 }
		if (pages.isEmpty()) say("Nothing is marked in this PDF yet") else export(doc, pages)
	}

	fun closeAll() {
		val left = ArrayDeque(tabs.toList())
		fun next() { val d = left.removeFirstOrNull(); if (d == null) show(null) else finish(d) { tabs.remove(d); if (book === d) show(null); next() } }
		remember()
		next()
	}

	/** Whole pages, with their notes, at the end of the notebook. */
	fun pagesToNotebook(doc: DocState, pages: List<Int>) = whichNotebook(doc) { f ->
		openNotebook(f) {
			val nb = notebook!!
			copiedPages = doc.file to pages
			nb.onReady { pastePages(nb) }
		}
	}

	companion object { const val SOURCE = 0xFF0F766E.toInt() }
}

enum class Panel(val label: String) { CONTENTS("Contents"), PAGES("Pages"), NOTES("Notes"), SEARCH("Search") }
