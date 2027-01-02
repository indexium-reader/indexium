package com.indexium.linux.core

import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A PDF in the Library, known by where it is. */
class Book(val path: String) {
	var page = 0
	/** 0 until it has been opened once. */
	var pages = 0
	/** When it was last opened, or 0. */
	var opened = 0L
	var added = 0L
	var favourite = false
	var finished = false
	/** Chosen by hand; empty when Indexium finds it. */
	var subject = ""
	/** Words from inside the PDF, for finding its subject. */
	var words: String? = null
	/** How it was last looked at; -1 for the default. */
	var layout = -1
	var colour = -1
	/** The notebook its notes go to. */
	var notebook = ""
	/** Your copy of this book, made when a blank page was added to it; empty until then. */
	var copy = ""
	/** The name shown instead of the file's. */
	var title = ""
	/** Hides the margins: found by itself, or [cropOdd] and [cropEven] set by hand ("left,top,right,bottom" as parts of the page). */
	var crop = false
	var cropOdd = ""
	var cropEven = ""

	val file get() = File(path)
	val name get() = title.ifEmpty { prettyName(file.name) }
	val isNew get() = opened == 0L
	val isFinished get() = finished || (pages > 1 && page >= pages - 1)
	val progress get() = if (pages <= 1) 0f else (page + 1f) / pages

	internal fun json() = JSONObject().put("path", path).put("page", page).put("pages", pages).put("opened", opened).put("added", added)
		.put("fav", favourite).put("finished", finished).put("subject", subject).put("words", words)
		.put("layout", layout).put("colour", colour).put("notebook", notebook).put("copy", copy)
		.put("title", title).put("crop", crop).put("cropOdd", cropOdd).put("cropEven", cropEven)

	internal companion object {
		fun parse(o: JSONObject) = Book(o.getString("path")).apply {
			page = o.optInt("page"); pages = o.optInt("pages"); opened = o.optLong("opened"); added = o.optLong("added")
			favourite = o.optBoolean("fav"); finished = o.optBoolean("finished"); subject = o.optString("subject")
			words = if (o.has("words")) o.getString("words") else null
			layout = o.optInt("layout", -1); colour = o.optInt("colour", -1); notebook = o.optString("notebook"); copy = o.optString("copy")
			title = o.optString("title"); crop = o.optBoolean("crop"); cropOdd = o.optString("cropOdd"); cropEven = o.optString("cropEven")
		}
	}
}

/** What Indexium remembers about a notebook. */
class NotebookInfo(val path: String) {
	/** The page it was left on. */
	var page = 0
	/** The book it was made for; empty for a notebook shared by the books of a subject. */
	var book = ""
	var shared = false

	internal fun json() = JSONObject().put("path", path).put("page", page).put("book", book).put("shared", shared)
	fun copy(path: String) = NotebookInfo(path).also { it.page = page; it.book = book; it.shared = shared }
}

/** A place in a book that was taken into a notebook, shown as a small corner mark on the page. */
class Mark(val book: String, val page: Int, val rect: RectF, val notebook: String, val notebookPage: Int, val y: Float)

/** The books Indexium knows, kept in [file]; [covers] holds pictures that can be made again. Used on one thread, except [prepare] and [scan]. */
class Library(private val file: File, private val covers: File) {
	private val books = LinkedHashMap<String, Book>()
	val folders = ArrayList<String>()
	val subjects = ArrayList<Subject>()
	/** Words found from the books put in a subject by hand. */
	val learned = HashMap<String, List<String>>()
	/** New names the user gave to Indexium's own subjects. */
	val aliases = HashMap<String, String>()
	private val notebooks = LinkedHashMap<String, NotebookInfo>()
	val marks = ArrayList<Mark>()
	/** PDFs the user made with Indexium, such as saved copies and chapters. Only these and notebooks may have their pages moved in place. */
	private val made = LinkedHashSet<String>()
	/** What went wrong when reading [file], if anything. The unreadable file is kept beside it. */
	var problem: String? = null
		private set

	val all: Collection<Book> get() = books.values
	val recent: List<Book> get() = books.values.filter { it.opened > 0 }.sortedByDescending { it.opened }

	init {
		if (file.exists()) try {
			val o = JSONObject(file.readText())
			for (b in o.getJSONArray("books").objects()) Book.parse(b).let { books[it.path] = it }
			o.getJSONArray("folders").forEach { folders.add(it as String) }
			for (s in o.getJSONArray("subjects").objects()) subjects.add(Subject(s.getString("name"), s.getJSONArray("words").map { it as String }))
			o.optJSONArray("notebooks")?.objects()?.forEach { n -> notebooks[n.getString("path")] = NotebookInfo(n.getString("path")).apply { page = n.optInt("page"); book = n.optString("book"); shared = n.optBoolean("shared") } }
			o.optJSONArray("marks")?.objects()?.forEach { m ->
				fun f(k: String) = m.getDouble(k).toFloat()
				marks.add(Mark(m.getString("b"), m.getInt("p"), RectF(f("l"), f("t"), f("r"), f("bt")), m.getString("nb"), m.getInt("np"), f("ny")))
			}
			o.optJSONArray("made")?.forEach { made.add(it as String) }
			o.optJSONObject("learned")?.let { l -> for (k in l.keySet()) learned[k] = l.getJSONArray(k).map { it as String } }
			o.optJSONObject("aliases")?.let { a -> for (k in a.keySet()) aliases[k] = a.getString(k) }
		} catch (t: Exception) {
			val kept = File(file.path + ".unreadable")
			file.copyTo(kept, overwrite = true)
			problem = "The Library list could not be read, so it starts again. The old one is kept as ${kept.path}."
		}
	}

	private fun JSONArray.objects() = map { it as JSONObject }

	fun save() = writeText(file, JSONObject()
		.put("books", JSONArray(books.values.map { it.json() }))
		.put("folders", JSONArray(folders))
		.put("subjects", JSONArray(subjects.map { JSONObject().put("name", it.name).put("words", JSONArray(it.words)) }))
		.put("notebooks", JSONArray(notebooks.values.map { it.json() }))
		.put("marks", JSONArray(marks.takeLast(MAX_MARKS).map { JSONObject().put("b", it.book).put("p", it.page).put("l", it.rect.left.toDouble()).put("t", it.rect.top.toDouble())
			.put("r", it.rect.right.toDouble()).put("bt", it.rect.bottom.toDouble()).put("nb", it.notebook).put("np", it.notebookPage).put("ny", it.y.toDouble()) }))
		.put("made", JSONArray(made))
		.put("learned", JSONObject(learned as Map<*, *>)).put("aliases", JSONObject(aliases as Map<*, *>))
		.toString(1))

	fun find(f: File): Book? = books[key(f)]
	fun add(f: File): Book = books.getOrPut(key(f)) { Book(key(f)).apply { added = System.currentTimeMillis() } }
	/** Takes a book off the list. The PDF itself stays. */
	fun remove(b: Book) { books.remove(b.path); cover(b).delete() }

	/** After a file was renamed or moved. */
	fun moved(b: Book, to: File): Book {
		val n = Book.parse(b.json().put("path", key(to)))
		books.remove(b.path)
		books[n.path] = n
		return n
	}

	private fun key(f: File) = try { f.canonicalPath } catch (_: IOException) { f.absolutePath }

	fun subjectOf(b: Book): String = b.subject.ifEmpty { Subjects.classify(prettyName(b.file.name) + " " + b.name + " " + b.words.orEmpty(), subjects, learned) }.let { aliases[it] ?: it }

	/** Every subject a book can be put in, by the names shown. */
	fun allSubjects(): List<String> = Subjects.all(subjects).map { aliases[it] ?: it }.distinct()
	private fun original(shown: String) = aliases.entries.firstOrNull { it.value == shown }?.key ?: shown

	/** Puts a book in a subject by hand ("" lets Indexium decide again), and learns from it. */
	fun moveTo(b: Book, shown: String) {
		b.subject = original(shown)
		if (b.subject.isEmpty() || b.subject == Subjects.OTHER) return
		val have = learned[b.subject].orEmpty()
		val new = Subjects.learn(b.subject, books.values.filter { it.subject == b.subject }.map { prettyName(it.file.name) + " " + it.words.orEmpty() }, subjects, have)
		if (new.isNotEmpty()) learned[b.subject] = have + new
	}

	/** Gives a subject another name. Returns what is wrong with the name, or null. */
	fun renameSubject(shown: String, name: String): String? {
		val new = name.trim()
		if (new.isEmpty() || new == shown) return null
		if (allSubjects().any { it.equals(new, true) && !it.equals(shown, true) } || Subjects.own.any { it.equals(new, true) && it != original(shown) }) return "That name already belongs to a subject"
		val i = subjects.indexOfFirst { it.name == shown }
		if (i < 0) { aliases[original(shown)] = new; return null }
		subjects[i] = Subject(new, subjects[i].words)
		for (b in books.values) if (b.subject == shown) b.subject = new
		learned.remove(shown)?.let { learned[new] = it }
		return null
	}

	fun deleteSubject(s: Subject) {
		subjects.remove(s)
		learned.remove(s.name)
		for (b in books.values) if (b.subject == s.name) b.subject = ""
	}

	fun notebook(f: File): NotebookInfo = notebooks.getOrPut(key(f)) { NotebookInfo(key(f)) }

	/** The [notebooks] that suit a book: its own, then those of its subject. The one used last comes first. */
	fun notebooksFor(b: Book, notebooks: List<File>, folder: (File) -> String): List<File> {
		val subject = subjectOf(b).takeIf { it != Subjects.OTHER }
		fun sameSubject(f: File) = subject != null && (folder(f).equals(Notebooks.safe(subject), true) || prettyName(f.name).equals(subject, true) ||
			books.values.any { it.notebook == key(f) && subjectOf(it) == subject })
		return notebooks.filter { f -> b.notebook == key(f) || notebook(f).let { if (it.shared) sameSubject(f) else it.book == b.path } }
			.sortedWith(compareBy({ key(it) != b.notebook }, { notebook(it).shared }))
	}

	/** After a notebook was renamed ([to]) or deleted (null). */
	fun notebookMoved(from: File, to: File?) {
		val old = key(from)
		val info = notebooks.remove(old)
		val new = to?.let(::key).orEmpty()
		if (info != null && to != null) notebooks[new] = info.copy(new)
		for (b in books.values) if (b.notebook == old) b.notebook = new
		val moved = marks.mapNotNull { m -> if (m.notebook != old) m else if (to == null) null else Mark(m.book, m.page, m.rect, new, m.notebookPage, m.y) }
		marks.clear()
		marks.addAll(moved)
	}

	/** After the pages of a notebook were put in another [order], so the marks still lead to the right one. */
	fun notebookArranged(f: File, order: List<Int>) {
		val path = key(f)
		val moved = marks.mapNotNull { m -> if (m.notebook != path) m else order.indexOf(m.notebookPage).takeIf { it >= 0 }?.let { Mark(m.book, m.page, m.rect, path, it, m.y) } }
		marks.clear()
		marks.addAll(moved)
	}

	fun isMade(f: File) = key(f) in made
	fun setMade(f: File) { made.add(key(f)) }

	/** Remembers the copy made from [from] when a blank page was added to it. */
	fun setCopyOf(from: File, to: File) { find(from)?.let { it.copy = key(to) } }

	/** The copy remembered for [from], when it is still there. */
	fun copyOf(from: File): File? = find(from)?.copy?.let(::File)?.takeIf { it.isFile }

	/** Follows notes taken from [from] into its copy [to], where one page was added after [after] in [to]. */
	fun copyMarks(from: File, to: File, after: Int) {
		val a = key(from); val b = key(to)
		val moved = marks.map { m -> if (m.book != a) m else Mark(b, if (m.page > after) m.page + 1 else m.page, m.rect, m.notebook, m.notebookPage, m.y) }
		marks.clear(); marks.addAll(moved)
	}

	/** After the pages of a book were put in another [order]. */
	fun bookArranged(f: File, order: List<Int>) {
		val path = key(f)
		val moved = marks.mapNotNull { m -> if (m.book != path) m else order.indexOf(m.page).takeIf { it >= 0 }?.let { Mark(path, it, m.rect, m.notebook, m.notebookPage, m.y) } }
		marks.clear()
		marks.addAll(moved)
	}

	/** The same PDF in the Library, for a link made on another device or before the file moved. */
	fun findNamed(name: String): Book? = books.values.firstOrNull { it.file.name == name && it.file.exists() }

	/** Every PDF in [folders] that exists now. Takes a while. */
	fun scan(folders: List<String>): List<File> = folders.flatMap { root ->
		File(root).walkTopDown().maxDepth(10)
			.onEnter { !it.name.startsWith(".") && (it.path == root || !java.nio.file.Files.isSymbolicLink(it.toPath())) }
			.filter { it.isFile && !it.name.startsWith(".") && it.name.endsWith(".pdf", true) && it.length() > 0 }
			.take(MAX_FILES).toList()
	}.distinct()

	fun cover(b: Book): File =
		File(covers, MessageDigest.getInstance("SHA-1").digest(b.path.toByteArray()).joinToString("") { "%02x".format(it) } + ".jpg")

	/** Draws the cover when there is none yet, and returns the words for sorting the book by subject. Any thread. */
	fun prepare(b: Book, width: Int = 300): String {
		val d = Document.openDocument(b.path)
		try {
			if (d.needsPassword()) return ""
			val out = cover(b)
			if (!out.exists()) {
				val page = d.loadPage(0)
				try {
					val r = page.bounds
					val scale = width / (r.x1 - r.x0)
					val pix = page.toPixmap(Matrix(scale, scale), ColorSpace.DeviceRGB, false, true)
					try {
						covers.mkdirs()
						val tmp = File.createTempFile("cover-", ".jpg", covers)
						pix.saveAsJPEG(tmp.path, 82)
						replace(tmp, out)
					} finally { pix.destroy() }
				} finally { page.destroy() }
			}
			return Subjects.harvest(d, b.file.name)
		} finally { d.destroy() }
	}

	companion object {
		private const val MAX_FILES = 20_000
		private const val MAX_MARKS = 5000

		/** Writes a text file in one step, so a crash can't leave half of it. */
		fun writeText(f: File, text: String) {
			f.absoluteFile.parentFile.mkdirs()
			val tmp = File.createTempFile("." + f.name + "-", "", f.absoluteFile.parentFile)
			try { tmp.writeText(text); replace(tmp, f) } finally { tmp.delete() }
		}
	}
}
