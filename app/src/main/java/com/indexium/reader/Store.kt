package com.indexium.reader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Files {
	/** [modified] is the source's last-modified time in ms, or -1 when the provider does not report one. */
	class Meta(val name: String, val size: Long, val modified: Long = -1L)

	fun meta(ctx: Context, uri: Uri): Meta {
		var name: String? = null
		var size = -1L
		var modified = -1L
		if (uri.scheme == "content") {
			try {
				ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
					if (c.moveToFirst()) {
						val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
						if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
						val si = c.getColumnIndex(OpenableColumns.SIZE)
						if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
						// DocumentsContract reports last_modified (ms); MediaStore reports date_modified (seconds).
						val mi = c.getColumnIndex("last_modified")
						if (mi >= 0 && !c.isNull(mi)) modified = c.getLong(mi)
						else {
							val di = c.getColumnIndex("date_modified")
							if (di >= 0 && !c.isNull(di)) modified = c.getLong(di) * 1000L
						}
					}
				}
			} catch (_: Throwable) { }
			if (size < 0) try {
				ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
			} catch (_: Throwable) { }
		} else if (uri.scheme == "file") {
			val f = File(uri.path ?: "")
			name = f.name
			size = f.length()
			modified = f.lastModified()
		}
		var n = name ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "Document.pdf")
		// DISPLAY_NAME comes from another app's provider: strip separators/control chars so it can never
		// act as a path when embedded into a PDF or used as a library key.
		n = n.map { if (it == '/' || it == '\\' || it.code < 32 || it.code == 127) '_' else it }.joinToString("").take(255)
		if (n.isEmpty() || n == "." || n == "..") n = "Document.pdf"
		return Meta(n, size, modified)
	}

	/** Keeps permission to read (and, if Android allows, write) the file after a restart. */
	fun keepAccess(ctx: Context, uri: Uri) {
		if (uri.scheme != "content") return
		val rw = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
		try { ctx.contentResolver.takePersistableUriPermission(uri, rw); return } catch (_: Throwable) { }
		try { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) { }
	}

	/**
	 * A private, writable working copy of a VIEW-intent file (N1): incoming VIEW grants are
	 * read-only and temporary, so annotations could neither be saved into the original nor
	 * survive the grant expiring. The copy lives in filesDir/work (not cache, which the system
	 * may purge), is reused across reopens without touching the provider again, and is only
	 * re-copied when the original's size/modified changed. Only for files that [canSave] says no to. Returns null when no copy is possible
	 * (caller then falls back to opening the original uri as before).
	 */
	fun workingCopy(ctx: Context, uri: Uri): Uri? {
		if (uri.scheme != "content") return null
		val dir = File(ctx.filesDir, "work").apply { mkdirs() }
		val hash = Integer.toHexString(uri.toString().hashCode())
		val existing = dir.listFiles()?.filter { it.name.startsWith("doc-$hash-") }?.maxByOrNull { it.lastModified() }
		val meta = try { meta(ctx, uri) } catch (_: Throwable) { null }
		if (existing != null) {
			if (meta == null || meta.size < 0) return Uri.fromFile(existing)
			if (existing.name.startsWith("doc-$hash-${meta.size}-${meta.modified}")) return Uri.fromFile(existing)
		}
		if (meta == null) return existing?.let { Uri.fromFile(it) }
		val ext = meta.name.substringAfterLast('.', "pdf").lowercase().take(5)
		val out = File(dir, "doc-$hash-${meta.size}-${meta.modified}.$ext")
		try {
			ctx.contentResolver.openInputStream(uri).use { inp ->
				if (inp == null) return existing?.let { Uri.fromFile(it) }
				java.io.FileOutputStream(out).use { os -> inp.copyTo(os, 256 * 1024) }
			}
		} catch (_: Throwable) { return existing?.let { Uri.fromFile(it) } }
		// An older copy that was written to holds notes that are nowhere else, so it stays.
		dir.listFiles()?.forEach {
			val untouched = it.name.startsWith("doc-$hash-${it.length()}-")
			if (it.name.startsWith("doc-$hash-") && it.absolutePath != out.absolutePath && untouched) it.delete()
		}
		return Uri.fromFile(out)
	}

	/** True when Indexium may write to [uri] now and after a restart: a file or folder the person picked. */
	fun canSave(ctx: Context, uri: Uri): Boolean {
		if (uri.scheme == "file") return File(uri.path ?: "").canWrite()
		if (uri.scheme != "content") return false
		return try {
			val kept = ctx.contentResolver.persistedUriPermissions.any { it.isWritePermission && (it.uri == uri || inTree(it.uri, uri)) }
			kept && ctx.contentResolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use {
				it.moveToFirst() && (it.getInt(0) and android.provider.DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
			} == true
		} catch (_: Throwable) { false }
	}

	/** Whether [uri] was reached through the picked folder [tree]. */
	private fun inTree(tree: Uri, uri: Uri): Boolean {
		val a = tree.pathSegments
		val b = uri.pathSegments
		return tree.authority == uri.authority && a.size >= 2 && b.size >= 2 && a[0] == "tree" && b[0] == "tree" && a[1] == b[1]
	}

	/**
	 * Earlier versions kept the notes of some books only in a private working copy, although the
	 * book itself could be written. This writes such a copy into the book. The book must be as it was
	 * when the copy was made. True when no copy is left to use, false when the caller should keep using it.
	 */
	fun putBackWorkingCopy(ctx: Context, uri: Uri): Boolean {
		val dir = File(ctx.filesDir, "work")
		val hash = Integer.toHexString(uri.toString().hashCode())
		// Under this name while it is written: an interrupted write is found here and done again.
		val back = File(dir, "back-$hash.pdf")
		if (!back.exists()) {
			val copy = existingWorkingCopy(ctx, uri)?.path?.let { File(it) } ?: return true
			val now = meta(ctx, uri)
			// Without a size and a date there is no telling whether the book changed since.
			if (now.size <= 0 || now.modified <= 0) return false
			if (copy.length() < 5 || !copy.renameTo(back)) return false
		}
		try {
			ctx.contentResolver.openFileDescriptor(uri, "rw").use { fd ->
				val f = (fd ?: throw java.io.IOException("Android gave no file to write")).fileDescriptor
				var pos = 0L
				back.inputStream().use { inp ->
					val buf = ByteArray(256 * 1024)
					while (true) {
						val n = inp.read(buf)
						if (n <= 0) break
						var off = 0
						while (off < n) { val w = android.system.Os.pwrite(f, buf, off, n - off, pos); off += w; pos += w }
					}
				}
				android.system.Os.ftruncate(f, pos)
				try { f.sync() } catch (_: Throwable) { }
				if (android.system.Os.fstat(f).st_size != back.length()) throw java.io.IOException("the book was not written completely")
			}
			back.delete()
			return true
		} catch (_: Throwable) {
			// Keep using the copy, under the name that belongs to the book as it is now.
			val now = try { meta(ctx, uri) } catch (_: Throwable) { return false }
			back.renameTo(File(dir, "doc-$hash-${now.size}-${now.modified}.pdf"))
			return false
		}
	}

	/** The working copy for [uri] if one already exists (and still matches the original), without creating one. */
	fun existingWorkingCopy(ctx: Context, uri: Uri): Uri? {
		if (uri.scheme != "content") return null
		val dir = File(ctx.filesDir, "work")
		val hash = Integer.toHexString(uri.toString().hashCode())
		val existing = dir.listFiles()?.filter { it.name.startsWith("doc-$hash-") }?.maxByOrNull { it.lastModified() } ?: return null
		val meta = try { meta(ctx, uri) } catch (_: Throwable) { null }
		if (meta == null || meta.size < 0) return Uri.fromFile(existing)
		return if (existing.name.startsWith("doc-$hash-${meta.size}-${meta.modified}")) Uri.fromFile(existing) else null
	}

	/** A PDF is known by "name|size", the same key the old Indexium used for links between PDFs. */
	fun key(m: Meta) = m.name + "|" + m.size

	fun prettyName(name: String) = name.removeSuffix(".pdf").removeSuffix(".PDF")
}

/** One PDF in the Library. */
class Book(
	var key: String,
	var uri: String,
	var name: String,
	var size: Long,
	var page: Int = 0,
	var pages: Int = 0,
	var opened: Long = 0,
	var fav: Boolean = false,
	var notes: Int = 0,
	/** Page colour for this PDF, or -1 for the default. */
	var colour: Int = -1,
	/** Layout (Store.SCROLL / SINGLE / TWO), or -1 for the default. */
	var layout: Int = -1,
	var crop: Boolean = false,
	/** Marked as finished by hand. */
	var finished: Boolean = false,
	/** The folder it is in on the tablet ("Download", "Telegram/Books"…), from Update library. */
	var folder: String = "",
	/** Its subject (Surgery, Medicine…): found by Indexium, or chosen by hand ([subjectManual]). */
	var subject: String = "",
	var subjectManual: Boolean = false,
	/** Title, subject and keywords written inside the PDF (read once, for sorting by subject). */
	var meta: String = "",
	var evenCrop: Boolean = false,
	var cropPages: String = "", // legacy
	var oddManualCrop: String = "",
	var evenManualCrop: String = "",
) {
	/** The file is gone from its place (only known for files found by Update library). */
	val isMissing: Boolean get() = uri.startsWith("file://") && !java.io.File(android.net.Uri.parse(uri).path ?: "").exists()
	/** Read to the end, or marked as finished. */
	val isFinished: Boolean get() = finished || (pages > 1 && page >= pages - 1)
	/** Added but never opened. */
	val isNew: Boolean get() = pages == 0
	val progress: Float get() = if (pages <= 1) 0f else (page + 1f) / pages

	fun toJson(): JSONObject = JSONObject()
		.put("key", key).put("uri", uri).put("name", name).put("size", size)
		.put("page", page).put("pages", pages).put("opened", opened)
		.put("fav", fav).put("notes", notes).put("colour", colour)
		.put("layout", layout).put("crop", crop).put("finished", finished)
			.put("folder", folder).put("subject", subject).put("subjectManual", subjectManual).put("meta", meta)
		.put("evenCrop", evenCrop).put("cropPages", cropPages).put("oddManualCrop", oddManualCrop).put("evenManualCrop", evenManualCrop)

	companion object {
		fun from(j: JSONObject) = Book(
			j.optString("key"), j.optString("uri"), j.optString("name"), j.optLong("size", -1),
			j.optInt("page"), j.optInt("pages"), j.optLong("opened"), j.optBoolean("fav"),
			j.optInt("notes"), j.optInt("colour", -1), j.optInt("layout", -1), j.optBoolean("crop"), j.optBoolean("finished"),
			j.optString("folder"), j.optString("subject"), j.optBoolean("subjectManual"), j.optString("meta"),
			j.optBoolean("evenCrop"), j.optString("cropPages"), j.optString("oddManualCrop"), j.optString("evenManualCrop")
		)
	}
}

class FolderRef(val uri: String, val name: String)

object Store {
	const val DAY = 0
	const val SEPIA = 1
	const val NIGHT = 2
	const val BLACK = 3

	private var books: MutableList<Book>? = null

	private fun prefs(ctx: Context) = ctx.getSharedPreferences("margin", Context.MODE_PRIVATE)

	fun books(ctx: Context): MutableList<Book> {
		books?.let { return it }
		val list = ArrayList<Book>()
		try {
			val a = JSONArray(prefs(ctx).getString("books", "[]"))
			// Self-heal: notebook working copies (files/notebook-pdfs/…) once leaked into the
			// books list through a stale put() guard; they belong to the Notebooks tab only.
			for (i in 0 until a.length()) {
				val b = Book.from(a.getJSONObject(i))
				// Deleted-file entries an earlier scan picked up are dropped, unless they hold notes or were opened.
				val junk = b.opened == 0L && b.notes == 0 && Shelf.isDeleted(b.name, b.folder)
				if (!b.uri.contains("/notebook-pdfs/") && !junk) list.add(b)
			}
		} catch (_: Throwable) { }
		books = list
		return list
	}

	private fun saveBooks(ctx: Context) {
		val a = JSONArray()
		for (b in books(ctx)) a.put(b.toJson())
		prefs(ctx).edit().putString("books", a.toString()).apply()
	}

	fun recent(ctx: Context): List<Book> = books(ctx).sortedByDescending { it.opened }

	fun find(ctx: Context, key: String): Book? = books(ctx).firstOrNull { it.key == key }

	fun findByUri(ctx: Context, uri: String): Book? = books(ctx).firstOrNull { it.uri == uri }

	/** Adds or replaces many books at once (Update library). */
	fun putAll(ctx: Context, l: List<Book>) {
		val list = books(ctx)
		for (b in l) { val i = list.indexOfFirst { it.key == b.key }; if (i >= 0) list[i] = b else list.add(b) }
		saveBooks(ctx)
	}

	/** Find new PDFs on the tablet when the Library opens. */
	fun autoScan(ctx: Context) = prefs(ctx).getBoolean("autoScan", false)
	/** Turning the scan on also lets the Library ask for file access again. */
	fun setAutoScan(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("autoScan", v).putBoolean("storageAsked", false).apply()
	/** Whether the Library already asked for file access by itself. */
	fun storageAsked(ctx: Context) = prefs(ctx).getBoolean("storageAsked", false)
	fun setStorageAsked(ctx: Context) = prefs(ctx).edit().putBoolean("storageAsked", true).apply()
	/** Sorting PDFs into subjects is the user's choice: off on fresh installs (the Subjects tab prompts instead); installs that already harvested books (marked meta present) default on. */
	fun subjectsOn(ctx: Context): Boolean {
		val p = prefs(ctx)
		return if (p.contains("subjectsOn")) p.getBoolean("subjectsOn", false) else p.getString("books", "[]")?.contains("\u0001") == true
	}
	fun setSubjectsOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("subjectsOn", v).apply()
	/** Library: larger text on folder/subject rows; PDFs as a list instead of tiles. */
	fun largeFolderText(ctx: Context) = prefs(ctx).getBoolean("largeFolderText", false)
	fun setLargeFolderText(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("largeFolderText", v).apply()
	/** New layout (default) or the previous "Classic" one: Settings › Reader layout. */
	fun readerClassic(ctx: Context) = prefs(ctx).getBoolean("readerClassic", false)
	fun setReaderClassic(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("readerClassic", v).apply()
	fun libraryList(ctx: Context) = prefs(ctx).getBoolean("libraryList", false)
	fun setLibraryList(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("libraryList", v).apply()

	/** Subjects made by the user: name and the words that find its books. */
	class Subject(val name: String, val words: List<String>)

	fun subjects(ctx: Context): MutableList<Subject> {
		val out = ArrayList<Subject>()
		try {
			val a = JSONArray(prefs(ctx).getString("subjects", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); val w = o.getJSONArray("w"); out.add(Subject(o.getString("n"), (0 until w.length()).map { w.getString(it) })) }
		} catch (_: Throwable) { }
		return out
	}

	fun setSubjects(ctx: Context, l: List<Subject>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("n", x.name).put("w", JSONArray(x.words)))
		prefs(ctx).edit().putString("subjects", a.toString()).apply()
	}

	/** Words learned from books the user put in a subject by hand (subject name -> words) — subject intelligence Phase 1. Empty on installs that predate it. */
	fun learnedWords(ctx: Context): Map<String, List<String>> {
		val out = LinkedHashMap<String, List<String>>()
		try {
			val o = JSONObject(prefs(ctx).getString("learnedWords", "{}"))
			for (k in o.keys()) { val a = o.getJSONArray(k); out[k] = (0 until a.length()).map { a.getString(it) } }
		} catch (_: Throwable) { }
		return out
	}

	fun setLearnedWords(ctx: Context, m: Map<String, List<String>>) {
		val o = JSONObject()
		for ((k, v) in m) o.put(k, JSONArray(v))
		prefs(ctx).edit().putString("learnedWords", o.toString()).apply()
	}

	/** Display-name aliases for Indexium's own subjects (canonical name -> shown name), so built-in subjects can be renamed without changing what classify/learned words key on. */
	fun subjectAliases(ctx: Context): Map<String, String> {
		val out = LinkedHashMap<String, String>()
		try {
			val o = JSONObject(prefs(ctx).getString("subjectAliases", "{}"))
			for (k in o.keys()) out[k] = o.getString(k)
		} catch (_: Throwable) { }
		return out
	}

	fun setSubjectAliases(ctx: Context, m: Map<String, String>) {
		val o = JSONObject()
		for ((k, v) in m) o.put(k, v)
		prefs(ctx).edit().putString("subjectAliases", o.toString()).apply()
	}

	fun put(ctx: Context, b: Book) {
		if (b.uri.contains("/notebook-pdfs/")) return // a notebook is not a book of the Library (Notebooks.dir)
		if (b.uri.contains("/notebooks/")) return // legacy notebook folder, kept for old copies
		val list = books(ctx)
		val i = list.indexOfFirst { it.key == b.key }
		if (i >= 0) list[i] = b else list.add(b)
		saveBooks(ctx)
	}

	fun remove(ctx: Context, key: String) {
		books(ctx).removeAll { it.key == key }
		saveBooks(ctx)
		thumb(ctx, key).delete()
	}

	/**
	 * Renames a book as Indexium knows it: stored name and key ("name|size") change, and everything
	 * keyed on the old ones follows — cover thumb file, notebooks' bookKey, "nbFor:" links and
	 * "marks:" entries. The file on the tablet is not touched (its uri stays the same, so opening
	 * the book is unaffected). Returns false without changing anything if another book already
	 * has the new key.
	 */
	fun renameBook(ctx: Context, b: Book, newName: String): Boolean {
		val oldKey = b.key
		val oldName = b.name
		val newKey = newName + "|" + b.size
		if (newKey == oldKey) return false
		val list = books(ctx)
		if (list.any { it.key == newKey }) return false
		val i = list.indexOfFirst { it.key == oldKey }
		b.name = newName
		b.key = newKey
		if (i >= 0) list[i] = b
		saveBooks(ctx)
		try {
			val oldT = thumb(ctx, oldKey)
			val newT = thumb(ctx, newKey)
			if (oldT.exists() && !newT.exists()) oldT.renameTo(newT)
		} catch (_: Throwable) { }
		val nbs = notebooks(ctx)
		var nbChanged = false
		for (nb in nbs) if (nb.bookKey == oldKey) { nb.bookKey = newKey; nbChanged = true }
		if (nbChanged) setNotebooks(ctx, nbs)
		val p = prefs(ctx)
		val ed = p.edit()
		for ((oldK, newK) in listOf("nbFor:" + oldName to "nbFor:" + newName, "nbFor:" + oldKey to "nbFor:" + newKey, "marks:" + oldName to "marks:" + newName)) {
			val v = p.getString(oldK, null) ?: continue
			ed.remove(oldK)
			if (!p.contains(newK)) ed.putString(newK, v)
		}
		ed.apply()
		return true
	}

	fun thumb(ctx: Context, key: String): File =
		File(File(ctx.filesDir, "thumbs"), Integer.toHexString(key.hashCode()) + ".jpg")

	/* ---------- folders added in the Library ---------- */

	fun folders(ctx: Context): List<FolderRef> {
		val out = ArrayList<FolderRef>()
		try {
			val a = JSONArray(prefs(ctx).getString("folders", "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				out.add(FolderRef(o.getString("uri"), o.getString("name")))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun addFolder(ctx: Context, f: FolderRef) {
		val list = folders(ctx).filter { it.uri != f.uri } + f
		val a = JSONArray()
		for (x in list) a.put(JSONObject().put("uri", x.uri).put("name", x.name))
		prefs(ctx).edit().putString("folders", a.toString()).apply()
	}

	fun removeFolder(ctx: Context, uri: String) {
		val a = JSONArray()
		for (x in folders(ctx)) if (x.uri != uri) a.put(JSONObject().put("uri", x.uri).put("name", x.name))
		prefs(ctx).edit().putString("folders", a.toString()).apply()
	}

	/* ---------- settings ---------- */

	fun defaultColour(ctx: Context) = prefs(ctx).getInt("colour", DAY)
	fun setDefaultColour(ctx: Context, c: Int) = prefs(ctx).edit().putInt("colour", c).apply()

	/* App theme (chrome/UI palette, not the page colour above).
	 * Missing pref = LIGHT, so an upgrade keeps today's exact look. */
	const val THEME_LIGHT = 0
	const val THEME_DARK = 1
	const val THEME_SYSTEM = 2

	fun themeMode(ctx: Context) = prefs(ctx).getInt("themeMode", THEME_LIGHT).coerceIn(THEME_LIGHT, THEME_SYSTEM)
	fun setThemeMode(ctx: Context, m: Int) = prefs(ctx).edit().putInt("themeMode", m.coerceIn(THEME_LIGHT, THEME_SYSTEM)).apply()

	/** A stylus has touched this device (shared by both reader panes, kept across
	 *  launches): from then on a finger navigates in the pen tools and only the
	 *  stylus draws — the GoodNotes/Samsung Notes split. Touch‑only devices never
	 *  set it, so finger drawing keeps working there. */
	fun stylusSeen(ctx: Context) = prefs(ctx).getBoolean("stylusSeen", false)
	fun setStylusSeen(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("stylusSeen", v).apply()

	fun hideBars(ctx: Context) = prefs(ctx).getBoolean("hideBars", true)
	fun setHideBars(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("hideBars", v).apply()

	fun keepScreenOn(ctx: Context) = prefs(ctx).getBoolean("screenOn", true)
	fun setKeepScreenOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("screenOn", v).apply()

	/** Volume keys turn pages in the reader (off by default: they keep adjusting volume). */
	fun volumeTurn(ctx: Context) = prefs(ctx).getBoolean("volumeTurn", false)
	fun setVolumeTurn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("volumeTurn", v).apply()

	/** Page colour for new PDFs follows the app theme (Dark → Night pages, else Day). */
	fun followThemeColour(ctx: Context) = prefs(ctx).getBoolean("followTheme", false)
	fun setFollowThemeColour(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("followTheme", v).apply()

	/** Remember each book's orientation (portrait/landscape) and restore it on open. */
	fun orientPerBook(ctx: Context) = prefs(ctx).getBoolean("orientPerBook", false)
	fun setOrientPerBook(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("orientPerBook", v).apply()
	fun bookOrientation(ctx: Context, key: String) = prefs(ctx).getInt("orient_$key", 0)
	fun setBookOrientation(ctx: Context, key: String, v: Int) = prefs(ctx).edit().putInt("orient_$key", v).apply()

	/** First-run welcome wizard has been shown. */
	fun wizardSeen(ctx: Context) = prefs(ctx).getBoolean("wizardSeen", false)
	fun setWizardSeen(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("wizardSeen", v).apply()

	/* ---------- open tabs in the reader ---------- */

	fun tabs(ctx: Context): List<String> {
		val out = ArrayList<String>()
		try {
			val a = JSONArray(prefs(ctx).getString("tabs", "[]"))
			for (i in 0 until a.length()) out.add(a.getString(i))
		} catch (_: Throwable) { }
		return out
	}

	fun activeTab(ctx: Context): String? = prefs(ctx).getString("activeTab", null)

	fun setTabs(ctx: Context, uris: List<String>, active: String?) {
		val a = JSONArray()
		for (u in uris) a.put(u)
		prefs(ctx).edit().putString("tabs", a.toString()).putString("activeTab", active).apply()
	}

	const val SCROLL = 0
	const val SINGLE = 1
	const val TWO = 2

	/* ---------- the four colours (chosen in Settings) ---------- */

	class ColourSet(val id: String, val name: String, val colours: IntArray)

	val PRESETS = listOf(
		ColourSet("builtin-classic", "Classic", intArrayOf(0xFFFFD60A.toInt(), 0xFF34C759.toInt(), 0xFF4AA3FF.toInt(), 0xFFFF5FA2.toInt())),
		ColourSet("builtin-soft", "Soft", intArrayOf(0xFFFFE58A.toInt(), 0xFFA8E6B8.toInt(), 0xFFA9D4F5.toInt(), 0xFFF5B8CF.toInt())),
		ColourSet("builtin-bright", "Bright", intArrayOf(0xFFFFEB3B.toInt(), 0xFF00E676.toInt(), 0xFF2979FF.toInt(), 0xFFFF4081.toInt())),
		ColourSet("builtin-study", "Study", intArrayOf(0xFFFFD60A.toInt(), 0xFFFF6B5E.toInt(), 0xFF34C759.toInt(), 0xFFB07CF0.toInt())),
		ColourSet("builtin-ink", "Ink", intArrayOf(0xFF1C1B19.toInt(), 0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF0F766E.toInt())),
	)

	fun colours(ctx: Context): IntArray {
		try {
			val a = JSONArray(prefs(ctx).getString("colours", null) ?: return PRESETS[0].colours.copyOf())
			if (a.length() == 4) return IntArray(4) { a.getInt(it) }
		} catch (_: Throwable) { }
		return PRESETS[0].colours.copyOf()
	}

	fun setColours(ctx: Context, c: IntArray) {
		val a = JSONArray(); for (x in c) a.put(x)
		prefs(ctx).edit().putString("colours", a.toString()).apply()
	}

	/** Optional names for the four colours (e.g. "Important"), used by the Notes panel's filter. */
	fun colourNames(ctx: Context): Array<String> {
		try {
			val a = JSONArray(prefs(ctx).getString("colourNames", "[]"))
			return Array(4) { if (it < a.length()) a.getString(it) else "" }
		} catch (_: Throwable) { }
		return Array(4) { "" }
	}

	fun setColourNames(ctx: Context, n: Array<String>) {
		val a = JSONArray(); for (x in n) a.put(x)
		prefs(ctx).edit().putString("colourNames", a.toString()).apply()
	}

	/** Colour sets the user saved as favourites. */
	fun favouriteSets(ctx: Context): MutableList<ColourSet> {
		val out = ArrayList<ColourSet>()
		try {
			val a = JSONArray(prefs(ctx).getString("colourSets", "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				try {
					val id = o.getString("id")
					val c = o.getJSONArray("c")
					out.add(ColourSet(id, o.getString("n"), IntArray(4) { c.getInt(it) }))
				} catch (_: Throwable) {
					// skip corrupted item, continue with others
				}
			}
		} catch (_: Throwable) { }
		return out
	}

	fun setFavouriteSets(ctx: Context, sets: List<ColourSet>) {
		val a = JSONArray()
		for (s in sets) { val c = JSONArray(); for (x in s.colours) c.put(x); a.put(JSONObject().put("id", s.id).put("n", s.name).put("c", c)) }
		prefs(ctx).edit().putString("colourSets", a.toString()).apply()
	}

	/** Which of the four colours the highlighter / pen / notes use now (0..3). */
	fun toolColour(ctx: Context, tool: String) = prefs(ctx).getInt("tc_" + tool, 0).coerceIn(0, 3)
	fun setToolColour(ctx: Context, tool: String, i: Int) = prefs(ctx).edit().putInt("tc_" + tool, i).apply()

	/** Per-tool custom colour (the strip's "+" dot): exact RGB for one family only.
	 *  [toolUseCustom] says the family uses it instead of its slot; tapping a slot dot clears it. */
	fun toolCustomColour(ctx: Context, tool: String) = prefs(ctx).getInt("tcCustom_" + tool, 0)
	fun setToolCustomColour(ctx: Context, tool: String, v: Int) = prefs(ctx).edit().putInt("tcCustom_" + tool, v).apply()
	fun toolUseCustom(ctx: Context, tool: String) = prefs(ctx).getBoolean("tcUseCustom_" + tool, false)
	fun setToolUseCustom(ctx: Context, tool: String, v: Boolean) = prefs(ctx).edit().putBoolean("tcUseCustom_" + tool, v).apply()

	/** Colours recently applied in the picker (newest first) and colours starred in the picker. */
	fun recentColours(ctx: Context): MutableList<Int> = intList(ctx, "recentColours")
	fun setRecentColours(ctx: Context, l: List<Int>) = setIntList(ctx, "recentColours", l)
	fun favouriteColours(ctx: Context): MutableList<Int> = intList(ctx, "favColours")
	fun setFavouriteColours(ctx: Context, l: List<Int>) = setIntList(ctx, "favColours", l)

	/** A saved pen style: kind 0 pen, 1 highlighter pen; one of the four colours; thin or thick.
	 *  [rgb] != 0 means an exact custom colour instead of the slot (older styles have none). */
	class PenStyle(val kind: Int, val colour: Int, val wide: Boolean, val rgb: Int = 0)

	fun penStyles(ctx: Context): MutableList<PenStyle> {
		val out = ArrayList<PenStyle>()
		try {
			val a = JSONArray(prefs(ctx).getString("penStyles", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(PenStyle(o.getInt("k"), o.getInt("c"), o.getBoolean("w"), o.optInt("rgb", 0))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setPenStyles(ctx: Context, l: List<PenStyle>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("k", x.kind).put("c", x.colour).put("w", x.wide).put("rgb", x.rgb))
		prefs(ctx).edit().putString("penStyles", a.toString()).apply()
	}

	/** A saved marker style: mark kind (0 highlight..3 squiggly), slot, optional exact custom RGB. */
	class MarkerStyle(val mark: Int, val colour: Int, val rgb: Int = 0)

	fun markerStyles(ctx: Context): MutableList<MarkerStyle> {
		val out = ArrayList<MarkerStyle>()
		try {
			val a = JSONArray(prefs(ctx).getString("markerStyles", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(MarkerStyle(o.optInt("m", 0), o.getInt("c"), o.optInt("rgb", 0))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setMarkerStyles(ctx: Context, l: List<MarkerStyle>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("m", x.mark).put("c", x.colour).put("rgb", x.rgb))
		prefs(ctx).edit().putString("markerStyles", a.toString()).apply()
	}

	/** A saved note colour choice: slot, optional exact custom RGB. */
	class NoteStyle(val colour: Int, val rgb: Int = 0)

	fun noteStyles(ctx: Context): MutableList<NoteStyle> {
		val out = ArrayList<NoteStyle>()
		try {
			val a = JSONArray(prefs(ctx).getString("noteStyles", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(NoteStyle(o.getInt("c"), o.optInt("rgb", 0))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setNoteStyles(ctx: Context, l: List<NoteStyle>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("c", x.colour).put("rgb", x.rgb))
		prefs(ctx).edit().putString("noteStyles", a.toString()).apply()
	}

	/** Highlighter tool: 0 highlight, 1 underline, 2 strike-out, 3 squiggly. */
	fun markKind(ctx: Context) = prefs(ctx).getInt("markKind", 0)
	fun setMarkKind(ctx: Context, v: Int) = prefs(ctx).edit().putInt("markKind", v).apply()

	/** A stamp made by the user: its text (with an optional symbol), colour and design (0 box, 1 text only, 2 round). */
	class Stamp(val label: String, val colour: Int, val design: Int)

	fun stamps(ctx: Context): MutableList<Stamp> {
		val out = ArrayList<Stamp>()
		try {
			val a = JSONArray(prefs(ctx).getString("stamps", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(Stamp(o.getString("l"), o.getInt("c"), o.optInt("d"))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setStamps(ctx: Context, l: List<Stamp>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("l", x.label).put("c", x.colour).put("d", x.design))
		prefs(ctx).edit().putString("stamps", a.toString()).apply()
	}

	/* ---------- labels (kept so labels on existing notes still filter) ---------- */

	/** A label ("Exam", "Tip"…), with its colour. */
	class Tag(val name: String, val colour: Int)

	val TAGS_DEFAULT = listOf(Tag("Definition", 0xFF1E5EFF.toInt()), Tag("Exam", 0xFFD7263D.toInt()), Tag("Tip 💡", 0xFFE08A00.toInt()),
		Tag("Remember", 0xFF2E9E5B.toInt()), Tag("Mnemonic", 0xFF7C3AED.toInt()), Tag("Doubt ?", 0xFF6B6B6B.toInt()))

	fun tags(ctx: Context): MutableList<Tag> {
		val s = prefs(ctx).getString("tags", null) ?: return TAGS_DEFAULT.toMutableList()
		val out = ArrayList<Tag>()
		try { val a = JSONArray(s); for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(Tag(o.getString("n"), o.getInt("c"))) } } catch (_: Throwable) { return TAGS_DEFAULT.toMutableList() }
		return out
	}

	fun setTags(ctx: Context, l: List<Tag>) {
		val a = JSONArray(); for (x in l) a.put(JSONObject().put("n", x.name).put("c", x.colour))
		prefs(ctx).edit().putString("tags", a.toString()).apply()
	}

	/** Page slider: false along the bottom, true down the right edge. */
	fun sliderVertical(ctx: Context) = prefs(ctx).getBoolean("sliderVertical", false)
	fun setSliderVertical(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("sliderVertical", v).apply()

	/** Tool-dock position: 0 in the bottom bar, 1 as a vertical dock on the left edge. */
	fun toolDockPos(ctx: Context) = prefs(ctx).getInt("toolDockPos", 0).coerceIn(0, 1)
	fun setToolDockPos(ctx: Context, v: Int) = prefs(ctx).edit().putInt("toolDockPos", v.coerceIn(0, 1)).apply()

	/** The height new stamps get (the last size used), in points. */
	fun stampH(ctx: Context) = prefs(ctx).getFloat("stampH", 24f)
	fun setStampH(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("stampH", v.coerceIn(10f, 160f)).apply()

	/** Sticky-note icon size for new notes, in points (20 standard). */
	fun noteSize(ctx: Context) = prefs(ctx).getInt("noteSize", 40)
	fun setNoteSize(ctx: Context, v: Int) = prefs(ctx).edit().putInt("noteSize", v).apply()

	/* ---------- remembered looks for new text (per kind: "textbox", "typewriter", "note") ---------- */

	fun lastStyle(ctx: Context, kind: String): TextStyle? = TextStyle.parse(prefs(ctx).getString("st_" + kind, null))
	fun setLastStyle(ctx: Context, kind: String, st: TextStyle) = prefs(ctx).edit().putString("st_" + kind, st.base().json()).apply()
	fun lastSolid(ctx: Context, kind: String) = prefs(ctx).getBoolean("so_" + kind, false)
	fun setLastSolid(ctx: Context, kind: String, v: Boolean) = prefs(ctx).edit().putBoolean("so_" + kind, v).apply()

	/** Text colours the user added to the palette. */
	fun textColours(ctx: Context): MutableList<Int> = intList(ctx, "textColours")
	fun setTextColours(ctx: Context, l: List<Int>) = setIntList(ctx, "textColours", l)

	private fun intList(ctx: Context, key: String): MutableList<Int> {
		val out = ArrayList<Int>()
		try { val a = JSONArray(prefs(ctx).getString(key, "[]")); for (i in 0 until a.length()) out.add(a.getInt(i)) } catch (_: Throwable) { }
		return out
	}

	private fun setIntList(ctx: Context, key: String, l: List<Int>) {
		val a = JSONArray(); for (x in l) a.put(x)
		prefs(ctx).edit().putString(key, a.toString()).apply()
	}

	/* ---------- sticky-note kinds made by the user ---------- */

	/** A note kind: its name, the standard PDF icon it uses, and its colour. */
	class NoteCat(val name: String, val icon: String, val colour: Int)

	fun noteCats(ctx: Context): MutableList<NoteCat> {
		val out = ArrayList<NoteCat>()
		try {
			val a = JSONArray(prefs(ctx).getString("noteCats", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(NoteCat(o.getString("n"), o.optString("i", "Note"), o.optInt("c", 0xFFFFD60A.toInt()))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setNoteCats(ctx: Context, l: List<NoteCat>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("n", x.name).put("i", x.icon).put("c", x.colour))
		prefs(ctx).edit().putString("noteCats", a.toString()).apply()
	}

	/* ---------- the bottom bar and the long-press menus, arranged in Settings ---------- */

	fun initialRenderBatch(ctx: Context) = prefs(ctx).getInt("initialRenderBatch", 30).coerceIn(30, 100)
	fun setInitialRenderBatch(ctx: Context, count: Int) = prefs(ctx).edit().putInt("initialRenderBatch", count.coerceIn(30, 100)).apply()
	fun notebookFloating(ctx: Context) = prefs(ctx).getBoolean("notebookFloating", true)
	fun setNotebookFloating(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("notebookFloating", value).apply()

	/** Notebook placements. The menu and Settings write this one pref (no session-only state). */
	const val PLACE_FLOAT = 0
	const val PLACE_RIGHT = 1
	const val PLACE_BOTTOM = 2

	/** Where the notebook sits: floating over the book, docked right, or docked below it. Legacy boolean migrates. */
	fun notebookPlacement(ctx: Context): Int {
		val p = prefs(ctx)
		if (!p.contains("notebookPlace")) return if (p.getBoolean("notebookFloating", true)) PLACE_FLOAT else PLACE_RIGHT
		return p.getInt("notebookPlace", PLACE_FLOAT).coerceIn(PLACE_FLOAT, PLACE_BOTTOM)
	}

	fun setNotebookPlacement(ctx: Context, v: Int) = prefs(ctx).edit().putInt("notebookPlace", v.coerceIn(PLACE_FLOAT, PLACE_BOTTOM)).apply()

	/** Most recently opened notebook (send-to-notebook's "current" fallback). */
	fun lastNotebookId(ctx: Context): String? = prefs(ctx).getString("nbLastId", null)
	fun setLastNotebookId(ctx: Context, id: String) = prefs(ctx).edit().putString("nbLastId", id).apply()

	/** Dock-below height as a fraction of the space between the bars (portrait/phone reading). */
	fun dockBottomHeight(ctx: Context) = prefs(ctx).getFloat("nbDockBottomH", 0.42f).coerceIn(0.28f, 0.7f)
	fun setDockBottomHeight(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("nbDockBottomH", v.coerceIn(0.28f, 0.7f)).apply()
	fun notebookAutoHide(ctx: Context) = prefs(ctx).getBoolean("notebookAutoHide", true)
	fun setNotebookAutoHide(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("notebookAutoHide", value).apply()
	fun directTyping(ctx: Context) = prefs(ctx).getBoolean("directTyping", true)
	fun setDirectTyping(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("directTyping", value).apply()
	/** Pieces sent to a notebook land as plain lines (tiny source line) instead of excerpt cards. Default on. */
	fun notebookPlainCopies(ctx: Context) = prefs(ctx).getBoolean("notebookPlainCopies", true)
	fun setNotebookPlainCopies(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("notebookPlainCopies", value).apply()
	/** Everything that can be in the bottom bar (More is always last and is not listed). */
	val BAR_ITEMS = listOf("contents", "highlighter", "pen", "note", "notebook", "textbox", "typewriter", "picture", "stamp", "file", "capture", "goto", "search", "undo", "pages")
	val BAR_DEFAULT = listOf("contents", "highlighter", "pen", "note", "notebook")

	/** Long-press on selected text (the colours always come first). */
	// No "share"/"capture" here by decision: the highlighting (selection) menu
	// stays for marking text; sharing/capturing live elsewhere (Notes, capture bar, dock/More, floating button).
	val TEXT_ITEMS = listOf("tonote", "underline", "strike", "squiggly", "note", "arrownote", "arrowbox", "copy", "copylink", "search")
	val TEXT_DEFAULT = listOf("tonote", "underline", "strike", "squiggly", "note", "copy")

	/** Long-press on an empty place. */
	val EMPTY_ITEMS = listOf("note", "textbox", "typewriter", "picture", "file", "stamp", "copylink", "capture")
	val EMPTY_DEFAULT = listOf("note", "textbox", "typewriter", "picture", "file", "stamp")

	private fun strList(ctx: Context, key: String, all: List<String>, def: List<String>): List<String> {
		val s = prefs(ctx).getString(key, null) ?: return def
		return try { val a = JSONArray(s); (0 until a.length()).map { a.getString(it) }.filter { it in all }.distinct() } catch (_: Throwable) { def }
	}

	private fun setStrList(ctx: Context, key: String, l: List<String>) {
		val a = JSONArray(); for (x in l) a.put(x)
		prefs(ctx).edit().putString(key, a.toString()).apply()
	}

	/** Once, for lists saved before 1.0: put the notebook items in. */
	private fun with10(ctx: Context, key: String, l: List<String>, item: String, at: Int): List<String> {
		val p = prefs(ctx)
		if (p.getBoolean("v10:" + key, false)) return l
		p.edit().putBoolean("v10:" + key, true).apply()
		if (p.getString(key, null) == null || item in l) return l
		val out = l.toMutableList(); out.add(minOf(at, out.size), item)
		setStrList(ctx, key, out)
		return out
	}

	fun mainBar(ctx: Context) = with10(ctx, "mainBar", strList(ctx, "mainBar", BAR_ITEMS, BAR_DEFAULT), "notebook", 4)
	fun setMainBar(ctx: Context, l: List<String>) = setStrList(ctx, "mainBar", l.filter { it in BAR_ITEMS }.distinct())
	fun textMenu(ctx: Context) = with10(ctx, "textMenu", strList(ctx, "textMenu", TEXT_ITEMS, TEXT_DEFAULT), "tonote", 0)
	fun setTextMenu(ctx: Context, l: List<String>) = setStrList(ctx, "textMenu", l.filter { it in TEXT_ITEMS }.distinct())
	fun emptyMenu(ctx: Context) = strList(ctx, "emptyMenu", EMPTY_ITEMS, EMPTY_DEFAULT)
	fun setEmptyMenu(ctx: Context, l: List<String>) = setStrList(ctx, "emptyMenu", l.filter { it in EMPTY_ITEMS }.distinct())

	/** What each item is called (bar, menus, Settings). */
	fun itemLabel(id: String): String = when (id) {
		"gesture" -> "Gesture select"
		"contents" -> "Contents"; "highlighter" -> "Highlighter"; "pen" -> "Pen"; "note" -> "Note"
		"textbox" -> "Text box"; "typewriter" -> "Typewriter"; "picture" -> "Picture"; "stamp" -> "Stamp"; "file" -> "File"
		"capture" -> "Capture"; "goto" -> "Go to page"; "search" -> "Search"; "undo" -> "Undo"; "pages" -> "Pages"
		"underline" -> "Underline"; "strike" -> "Strike-out"; "squiggly" -> "Squiggly"; "copy" -> "Copy"
		"copylink" -> "Copy link"; "share" -> "Share text"; "notebook" -> "Notebook"; "tonote" -> "To notebook"
		"arrownote" -> "Note + arrow"; "arrowbox" -> "Text box + arrow"
		else -> id
	}

	/** Shorter dock wording for narrow screens, where "Highlighter" etc. would
	 *  otherwise have to shrink below reading size (the full label is still
	 *  used in menus and Settings, and back in the dock when it is wide). */
	fun itemShortLabel(id: String): String = when (id) {
		"gesture" -> "Gesture"; "highlighter" -> "Highlight"; "typewriter" -> "Type"; "goto" -> "Go to"
		else -> itemLabel(id)
	}

	fun itemIcon(id: String): Int = when (id) {
		"gesture" -> R.drawable.ic_gesture_select
		"contents" -> R.drawable.ic_outline; "highlighter" -> R.drawable.ic_highlighter; "pen" -> R.drawable.ic_pen
		"note" -> R.drawable.ic_note; "textbox" -> R.drawable.ic_textbox
		"typewriter" -> R.drawable.ic_type; "picture" -> R.drawable.ic_image; "stamp" -> R.drawable.ic_stamp
		"file" -> R.drawable.ic_attach; "capture" -> R.drawable.ic_crop; "goto" -> R.drawable.ic_goto
		"search" -> R.drawable.ic_search; "undo" -> R.drawable.ic_undo; "copy" -> R.drawable.ic_copy; "pages" -> R.drawable.ic_pages
		"copylink" -> R.drawable.ic_link; "share" -> R.drawable.ic_share; "notebook" -> R.drawable.ic_notebook; "tonote" -> R.drawable.ic_tonote
		"arrownote" -> R.drawable.ic_note; "arrowbox" -> R.drawable.ic_textbox
		else -> R.drawable.ic_more
	}

	fun eraserPartial(ctx: Context) = prefs(ctx).getBoolean("eraserPartial", false)
	fun setEraserPartial(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("eraserPartial", v).apply()

	fun shapeKind(ctx: Context) = prefs(ctx).getInt("shapeKind", 0)
	fun setShapeKind(ctx: Context, v: Int) = prefs(ctx).edit().putInt("shapeKind", v).apply()

	fun penWide(ctx: Context) = prefs(ctx).getBoolean("penWide", false)
	fun setPenWide(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("penWide", v).apply()

	fun autoSave(ctx: Context) = prefs(ctx).getBoolean("autoSave", true)
	fun setAutoSave(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("autoSave", v).apply()

	fun defaultLayout(ctx: Context) = prefs(ctx).getInt("layout", SCROLL)
	fun setDefaultLayout(ctx: Context, v: Int) = prefs(ctx).edit().putInt("layout", v).apply()

	/* ---------- notebooks ---------- */

	/** A notebook: its own PDF in Indexium's folder. [subject] notebooks take notes from several books. */
	class Notebook(val id: String, var name: String, var subject: Boolean, var page: Int = 0, var folder: String = "", var path: String = "", var bookKey: String = "")

	fun notebooks(ctx: Context): MutableList<Notebook> {
		val out = ArrayList<Notebook>()
		try {
			val a = JSONArray(prefs(ctx).getString("notebooks", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(Notebook(o.getString("id"), o.getString("n"), o.optBoolean("s"), o.optInt("p"), o.optString("folder"), o.optString("path"), o.optString("bookKey"))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setNotebooks(ctx: Context, l: List<Notebook>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("id", x.id).put("n", x.name).put("s", x.subject).put("p", x.page).put("folder", x.folder).put("path", x.path).put("bookKey", x.bookKey))
		prefs(ctx).edit().putString("notebooks", a.toString()).apply()
	}

	fun putNotebook(ctx: Context, nb: Notebook) {
		val l = notebooks(ctx)
		val i = l.indexOfFirst { it.id == nb.id }
		if (i >= 0) { if (nb.path.isBlank()) nb.path = l[i].path; l[i] = nb } else l.add(nb)
		setNotebooks(ctx, l)
	}

	/** The notebook a book's notes go to (by the book's name, which stays when the PDF is saved). */
	fun notebookFor(ctx: Context, bookName: String): String? = prefs(ctx).getString("nbFor:" + bookName, null)
	fun setNotebookFor(ctx: Context, bookName: String, id: String) = prefs(ctx).edit().putString("nbFor:" + bookName, id).apply()

	/** Whether the user has been asked where notebooks are saved (at first notebook creation). */
	fun notebookStorageAsked(ctx: Context) = prefs(ctx).getBoolean("nbStorageAsked", false)
	fun setNotebookStorageAsked(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("nbStorageAsked", v).apply()

	/** Notebook paper: 0 plain, 1 lined. (Dotted/squared retired — a stored 2/3 reads as lined.) */
	fun paper(ctx: Context) = prefs(ctx).getInt("paper", 1).coerceIn(0, 1)
	fun setPaper(ctx: Context, v: Int) = prefs(ctx).edit().putInt("paper", v).apply()

	/** New notebooks: false = one for the book, true = one for its subject. */
	fun subjectNotebooks(ctx: Context) = prefs(ctx).getBoolean("nbSubject", false)
	fun setSubjectNotebooks(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("nbSubject", v).apply()

	/** How wide the docked notebook is (part of the screen). */
	fun floatWidth(ctx: Context) = prefs(ctx).getFloat("nbFloatW", .54f)
	fun floatHeight(ctx: Context) = prefs(ctx).getFloat("nbFloatH", .65f)
	fun floatX(ctx: Context) = prefs(ctx).getFloat("nbFloatX", Float.NaN)
	fun floatY(ctx: Context) = prefs(ctx).getFloat("nbFloatY", Float.NaN)
	fun setFloatSize(ctx: Context, w: Float, h: Float) { prefs(ctx).edit().putFloat("nbFloatW", w).putFloat("nbFloatH", h).apply() }
	fun setFloatPosition(ctx: Context, x: Float, y: Float) { prefs(ctx).edit().putFloat("nbFloatX", x).putFloat("nbFloatY", y).apply() }

	/** Floating capture button (Settings › Tools): shown over the page when on.
	 *  Its spot is kept as fractions of the root size (NaN = default spot), like the notebook float above. */
	fun floatingCapture(ctx: Context) = prefs(ctx).getBoolean("floatingCapture", false)
	fun setFloatingCapture(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("floatingCapture", v).apply()
	fun captureBtnX(ctx: Context) = prefs(ctx).getFloat("captureBtnX", Float.NaN)
	fun captureBtnY(ctx: Context) = prefs(ctx).getFloat("captureBtnY", Float.NaN)
	fun setCaptureBtnPosition(ctx: Context, x: Float, y: Float) { prefs(ctx).edit().putFloat("captureBtnX", x).putFloat("captureBtnY", y).apply() }

	fun notebookWidth(ctx: Context) = prefs(ctx).getFloat("nbW", 0.45f)
	fun setNotebookWidth(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("nbW", v).apply()

	/** Places in a book that were taken into a notebook (small corner marks on the page). */
	class Mark(val page: Int, val rect: android.graphics.RectF, val nb: String, val nbPage: Int, val nbY: Float)

	fun marks(ctx: Context, bookName: String): MutableList<Mark> {
		val out = ArrayList<Mark>()
		try {
			val a = JSONArray(prefs(ctx).getString("marks:" + bookName, "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				out.add(Mark(o.getInt("p"), android.graphics.RectF(o.getDouble("l").toFloat(), o.getDouble("t").toFloat(), o.getDouble("r").toFloat(), o.getDouble("b").toFloat()),
					o.getString("nb"), o.optInt("np"), o.optDouble("ny", 0.0).toFloat()))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun addMark(ctx: Context, bookName: String, m: Mark) {
		val l = marks(ctx, bookName)
		l.add(m)
		val a = JSONArray()
		for (x in l.takeLast(2000)) a.put(JSONObject().put("p", x.page).put("l", x.rect.left.toDouble()).put("t", x.rect.top.toDouble())
			.put("r", x.rect.right.toDouble()).put("b", x.rect.bottom.toDouble()).put("nb", x.nb).put("np", x.nbPage).put("ny", x.nbY.toDouble()))
		prefs(ctx).edit().putString("marks:" + bookName, a.toString()).apply()
	}

	/** Drops source-page corner marks that point to a notebook which was deleted. */
	fun dropMarksFor(ctx: Context, id: String) {
		val p = prefs(ctx)
		val edits = ArrayList<Pair<String, String>>()
		for ((k, v) in HashMap(p.all)) {
			if (!k.startsWith("marks:") || v !is String) continue
			val out = JSONArray()
			var parsed = false
			try {
				val a = JSONArray(v)
				for (i in 0 until a.length()) {
					val o = a.getJSONObject(i)
					if (o.optString("nb") != id) out.put(o)
				}
				parsed = true
			} catch (_: Throwable) { }
			if (parsed) edits.add(k to out.toString())
		}
		val e = p.edit()
		for ((k, s) in edits) e.putString(k, s)
		e.apply()
	}

	fun libraryTab(ctx: Context) = prefs(ctx).getInt("tab", 0)
	fun setLibraryTab(ctx: Context, t: Int) = prefs(ctx).edit().putInt("tab", t).apply()
}
