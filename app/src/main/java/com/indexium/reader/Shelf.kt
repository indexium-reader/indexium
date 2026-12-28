package com.indexium.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Outline
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.RectI
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.FileOutputStream

/** The Library's helpers: covers, finding PDFs on the tablet, folders and subjects. */
object Shelf {

	/** Marks Book.meta harvested by the subject-intelligence Phase 1 (older meta has no mark and is re-harvested once). Sections inside meta: head (PDF title/subject/keywords), then META_CONTENTS (outline titles), then META_SAMPLE (first-pages text). classify weights them 3/2/1. */
	const val META_MARK = "\u0001"
	const val META_CONTENTS = "\u0002"
	const val META_SAMPLE = "\u0003"

	/* ---------- covers and the words inside a PDF ---------- */

	/**
	 * Opens the PDF once (in the background) to draw its first page as the cover, if there is
	 * none yet, and to harvest the words that classify its subject: the title/subject/keywords
	 * written inside it, its outline (contents) titles, and a capped sample of the first pages'
	 * text. Returns those words (marked, see META_MARK; "" only for a password PDF), or null
	 * when the PDF could not be opened.
	 */
	fun prepare(ctx: Context, b: Book, cover: File, width: Int = 300): String? {
		val u = Uri.parse(b.uri)
		var pfd: ParcelFileDescriptor? = null
		var copy: File? = null
		var doc: Document? = null
		try {
			doc = if (u.scheme == "content") {
				try {
					pfd = ctx.contentResolver.openFileDescriptor(u, "r") ?: return null
					Document.openDocument("/proc/self/fd/" + pfd.fd)
				} catch (t: Throwable) {
					// Some providers' descriptors cannot be reopened by path ("cannot open
					// /proc/self/fd/N: Permission denied") – fall back to a temporary copy, like the reader.
					try { pfd?.close() } catch (_: Throwable) { }
					pfd = null
					val f = File.createTempFile("cover-", ".pdf", ctx.cacheDir)
					copy = f
					ctx.contentResolver.openInputStream(u).use { inp ->
						if (inp == null) throw IllegalStateException("Android could not open the file")
						FileOutputStream(f).use { os -> inp.copyTo(os, 256 * 1024) }
					}
					Document.openDocument(f.absolutePath)
				}
			} else Document.openDocument(u.path ?: return null)
			val d = doc ?: return null
			if (d.needsPassword()) return ""
			// Subject sorting is opt-in: when it's off, prepare() only draws the cover (below) and harvests nothing (meta stays unmarked, so turning it on later harvests then).
			val harvesting = Store.subjectsOn(ctx)
			val head = if (harvesting) listOf(Document.META_INFO_TITLE, "info:Subject", "info:Keywords")
				.mapNotNull { k -> try { d.getMetaData(k) } catch (_: Throwable) { null } }
				.filter { it.isNotBlank() }.joinToString(" ").take(400) else ""
			// Perf: harvest in stages — most books classify confidently from name+metadata alone, so outline/text extraction (the expensive MuPDF work) only runs for books those leave unclassified.
			val subs0 = if (harvesting) Store.subjects(ctx) else emptyList()
			val learned0 = if (harvesting) Store.learnedWords(ctx) else emptyMap()
			val contents = if (!harvesting || classifyScored(Files.prettyName(b.name) + " " + head, subs0, learned0).score >= 2.0) "" else outlineTitles(d)
			val probe = Files.prettyName(b.name) + " " + head + META_CONTENTS + contents
			val sample = if (!harvesting || classifyScored(probe, subs0, learned0).score >= 2.0) "" else sampleText(d)
			val words = if (harvesting) (META_MARK + head + META_CONTENTS + contents + META_SAMPLE + sample).take(2000) else ""
			if (!cover.exists()) {
				val page = d.loadPage(0)
				try {
					val r = page.bounds
					val pw = r.x1 - r.x0
					val ph = r.y1 - r.y0
					if (pw > 0f && ph > 0f) {
						val scale = width / pw
						val h = Math.min(Math.round(ph * scale), width * 2)
						val bm = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
						bm.eraseColor(Color.WHITE)
						val ctm = Matrix(scale, scale)
						val ib = RectI(Rect(r).transform(ctm))
						val dev = AndroidDrawDevice(bm, ib.x0, ib.y0, false)
						try { page.run(dev, ctm, null); dev.close() } finally { dev.destroy() }
						cover.parentFile?.mkdirs()
						FileOutputStream(cover).use { bm.compress(Bitmap.CompressFormat.JPEG, 82, it) }
						bm.recycle()
					}
				} finally { try { page.destroy() } catch (_: Throwable) { } }
			}
			return words
		} catch (_: Throwable) {
			return null
		} catch (_: OutOfMemoryError) {
			return null
		} finally {
			try { doc?.destroy() } catch (_: Throwable) { }
			try { pfd?.close() } catch (_: Throwable) { }
			try { copy?.delete() } catch (_: Throwable) { }
		}
	}

	/** Outline (contents) titles, flat, capped — the middle-weight section for classify. */
	private fun outlineTitles(d: Document): String {
		val out = ArrayList<String>()
		try {
			val ol = d.loadOutline()
			if (ol != null) flattenTitles(ol, 0, out)
		} catch (_: Throwable) { }
		return out.joinToString(" ").take(800)
	}

	private fun flattenTitles(list: Array<Outline>, depth: Int, out: ArrayList<String>) {
		for (node in list) {
			if (out.size >= 48) return
			val t = try { node.title } catch (_: Throwable) { null }
			if (!t.isNullOrBlank()) out.add(t.trim())
			val down = try { node.down } catch (_: Throwable) { null }
			if (down != null && depth < 4) flattenTitles(down, depth + 1, out)
		}
	}

	/** Capped text sample from the first pages (same structured-text API the reader uses to select text). Scanned/image PDFs simply yield "". */
	private fun sampleText(d: Document): String {
		val sb = StringBuilder()
		val pages = try { d.countPages() } catch (_: Throwable) { 0 }
		var i = 0
		while (i < 3 && i < pages && sb.length < 1200) {
			try {
				val pg = d.loadPage(i)
				val st = pg.toStructuredText("preserve-whitespace,preserve-ligatures")
				try {
					val blocks = st.blocks
					if (blocks != null) for (b in blocks) {
						if (sb.length >= 1200) break
						val lines = b?.lines ?: continue
						for (l in lines) {
							if (sb.length >= 1200) break
							val chars = l?.chars ?: continue
							for (c in chars) {
								if (sb.length >= 1200) break
								val ch = c?.c ?: continue
								sb.appendCodePoint(ch)
							}
							sb.append(' ')
						}
					}
				} finally {
					try { st.destroy() } catch (_: Throwable) { }
					try { pg.destroy() } catch (_: Throwable) { }
				}
			} catch (_: Throwable) { }
			i++
		}
		return sb.toString()
	}

	/* ---------- finding PDFs on the tablet ---------- */

	/** A PDF found by scan. Walk-found entries carry a real [file]; MediaStore entries (modern Android, where direct paths are blocked and DATA is redacted) carry [uri]/[name]/[size] instead. */
	class Found(val file: File, val folder: String, val uri: String = "", val size: Long = -1, val name: String = "")

	/** The folder that receives notebook copies (Notebooks.syncPublic). Notebooks are not books of the Library. */
	private const val NOTEBOOK_FOLDER = "Indexium Notebooks"

	/** Every PDF on the tablet's storage and SD card (walks the folders, then asks Android's media list). */
	fun scan(ctx: Context): List<Found> {
		val roots = LinkedHashMap<String, String>() // path → label
		try { roots[Environment.getExternalStorageDirectory().absolutePath] = "" } catch (_: Throwable) { }
		try {
			for (d in ctx.getExternalFilesDirs(null)) {
				val p = d?.absolutePath ?: continue
				val root = p.substringBefore("/Android/")
				if (root.isNotEmpty() && root !in roots) roots[root] = "SD card"
			}
		} catch (_: Throwable) { }
		val out = LinkedHashMap<String, Found>()
		for ((root, label) in roots) walk(File(root), File(root), label, 0, out)
		// Android's media list finds files in places the walk skipped. Modern Android: direct
		// paths are blocked by scoped storage and DATA is redacted for other apps' files, so
		// entries carry the MediaStore content uri + DISPLAY_NAME/SIZE/RELATIVE_PATH instead.
		try {
			val cols = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.SIZE, MediaStore.Files.FileColumns.RELATIVE_PATH, MediaStore.Files.FileColumns.DATA)
			val sel = MediaStore.Files.FileColumns.MIME_TYPE + "=? OR " + MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ?"
			ctx.contentResolver.query(MediaStore.Files.getContentUri("external"), cols, sel, arrayOf("application/pdf", "%.pdf"), null)?.use { c ->
				val idIx = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
				val nameIx = c.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
				val sizeIx = c.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
				val relIx = c.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
				val dataIx = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
				while (c.moveToNext() && out.size < 5000) {
					val id = if (idIx >= 0) c.getLong(idIx) else -1
					val nm = if (nameIx >= 0) c.getString(nameIx) else null
					if (id < 0 || nm.isNullOrEmpty()) continue
					val sz = if (sizeIx >= 0 && !c.isNull(sizeIx)) c.getLong(sizeIx) else -1
					if (sz == 0L) continue
					val p = if (dataIx >= 0) c.getString(dataIx) else null
					if (p != null && p in out) continue
					val rel = if (relIx >= 0) c.getString(relIx) else null
					if ("/$p".contains("/$NOTEBOOK_FOLDER/") || "/$rel".contains("/$NOTEBOOK_FOLDER/")) continue
					if (isDeleted(nm, p ?: rel)) continue
					var folder = rel?.trim('/')?.ifEmpty { null } ?: p?.let { File(it).parentFile?.name ?: "" } ?: ""
					if (p != null) {
						val root = roots.keys.firstOrNull { p.startsWith("$it/") }
						if (root != null) folder = label(File(root), File(p).parentFile, roots[root] ?: "")
					}
					val u = android.content.ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id).toString()
					out[p ?: u] = Found(File(p ?: nm), folder, u, sz, nm)
				}
			}
		} catch (_: Throwable) { }
		return out.values.toList()
	}

	private fun walk(root: File, dir: File, label: String, depth: Int, out: MutableMap<String, Found>) {
		if (depth > 8 || out.size >= 5000) return
		val kids = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
		for (f in kids) {
			val n = f.name
			if (isDeleted(n, null)) continue
			if (f.isDirectory) {
				if (depth == 0 && n == "Android") continue // app data and caches
				if (n == NOTEBOOK_FOLDER) continue
				walk(root, f, label, depth + 1, out)
			} else if (n.endsWith(".pdf", true) && f.length() > 0) {
				out[f.absolutePath] = Found(f, label(root, dir, label))
			}
		}
	}

	private fun label(root: File, dir: File?, prefix: String): String {
		val rel = dir?.absolutePath?.removePrefix(root.absolutePath)?.trim('/') ?: ""
		return when {
			prefix.isEmpty() -> short(rel).ifEmpty { "Main storage" }
			rel.isEmpty() -> prefix
			else -> "$prefix/${short(rel)}"
		}
	}

	/** Hidden, deleted-but-kept (".trashed-…") or in a recycle bin. [path] may be null. */
	fun isDeleted(name: String, path: String?): Boolean {
		val parts = (path?.split('/') ?: emptyList()) + name
		return parts.any { s -> s.startsWith(".") || s.lowercase().replace(Regex("[ _-]"), "").let { it == "recyclebin" || it == "trash" } }
	}

	/** "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents" → "WhatsApp Documents". */
	private fun short(folder: String): String = folder
		.replace(Regex("^Android/media/[^/]+/"), "")
		.replace(Regex("^WhatsApp( Business)?/Media/"), "")

	/** The folder a book is in, also for PDFs opened with Open PDF when Android tells it. */
	fun folderOf(b: Book): String {
		if (b.folder.isNotEmpty()) return short(b.folder)
		val u = Uri.parse(b.uri)
		if (u.scheme == "file") return File(u.path ?: "").parentFile?.name ?: ""
		val id = try { DocumentsContract.getDocumentId(u) } catch (_: Throwable) { return "" }
		if (id.startsWith("raw:")) {
			val p = File(id.removePrefix("raw:")).parent ?: return ""
			val root = try { Environment.getExternalStorageDirectory().absolutePath } catch (_: Throwable) { "" }
			return p.removePrefix(root).trim('/').ifEmpty { "Main storage" }
		}
		val i = id.indexOf(':')
		if (i < 0) return if (u.authority?.contains("downloads") == true) "Download" else ""
		val rel = id.substring(i + 1)
		val dir = rel.substringBeforeLast('/', "")
		return when {
			dir.isNotEmpty() -> dir
			id.startsWith("primary:") -> "Main storage"
			else -> ""
		}
	}

	/* ---------- subjects ---------- */

	const val OTHER = "Other"
	const val EXAM = "Exam prep"

	/** Indexium's own subjects and the words that find them (a word matches the start of a word in the name). */
	val BUILTIN: List<Pair<String, List<String>>> = listOf(
		"Surgery" to listOf("surg", "operative", "bailey", "sabiston", "schwartz", "laparosc", "hernia", "colon", "rectum", "anus", "colorectal", "breast", "thyroid", "trauma", "wound", "appendic", "vascular", "urolog", "neurosurg", "plastic", "burn", "hepatobiliary", "pancrea", "oesophag", "esophag", "anaesth", "anesth", "das"),
		"Orthopedics" to listOf("ortho", "fracture", "spine", "joint", "bone", "maheshwari", "apley", "campbell", "rockwood", "arthro"),
		"Medicine" to listOf("medicine", "harrison", "davidson", "kumar", "clinical", "cardio", "nephro", "gastro", "pulmon", "respirat", "endocrin", "diabet", "neurolog", "rheumat", "haemat", "hemat", "infectious", "internal", "hutchison", "macleod", "oxford handbook"),
		"Pathology" to listOf("patho", "robbins", "histopath", "cytolog", "haematolog", "hematolog"),
		"Anatomy" to listOf("anatomy", "anatomical", "gray", "snell", "netter", "chaurasia", "embryo", "histolog", "neuroanat", "dissect"),
		"Physiology" to listOf("physiol", "guyton", "ganong", "sembulingam"),
		"Biochemistry" to listOf("biochem", "lippincott", "harper", "satyanarayana", "molecular", "genetic"),
		"Pharmacology" to listOf("pharma", "drug", "katzung", "tripathi", "goodman", "rang", "therapeut"),
		"Microbiology" to listOf("micro", "bacter", "virolog", "parasit", "mycolog", "immunol", "ananthanarayan", "jawetz"),
		"Pediatrics" to listOf("pediat", "paediat", "nelson", "ghai", "neonat", "child"),
		"Obstetrics & Gynecology" to listOf("obstet", "gyn", "gynae", "gynec", "dutta", "williams", "pregnan", "obs", "midwif"),
		"Radiology" to listOf("radiol", "imaging", "xray", "x-ray", "ultrasound", "ct", "mri", "sonograph"),
		"Ophthalmology" to listOf("ophthal", "eye", "khurana", "kanski", "parsons", "retina"),
		"ENT" to listOf("ent", "otolaryng", "dhingra", "ear", "nose", "throat", "rhinolog"),
		"Psychiatry" to listOf("psychiat", "psycholog", "mental", "kaplan"),
		"Dermatology" to listOf("dermat", "skin", "venereo", "leprosy"),
		"Forensic & Community" to listOf("forensic", "toxicolog", "community", "preventive", "public health", "park", "epidemiol", "biostat"),
	)

	private val EXAM_WORDS = listOf("mcq", "mcqs", "question", "questions", "recall", "review", "fcps", "mrcs", "mrcp", "usmle", "plab", "neet", "residency", "pretest", "high yield", "high-yield", "board", "exam", "viva", "osce", "notes", "mbbs", "prof", "bcs")

	// Perf: one shared split regex (compiling it per words() call dominated classify before), and sections match keywords by binary search over their sorted unique tokens instead of rescanning every token per keyword.
	private val WORD_SPLIT = Regex("[^\\p{L}\\p{N}]+")

	private fun words(s: String): List<String> = s.lowercase().split(WORD_SPLIT).filter { it.isNotEmpty() }

	/** One weighted section of classifier input. Head = file name + PDF metadata (3), contents = outline titles (2), sample = first-pages text (1). Text without the section marks is all head, as before. */
	private class Section(val text: String, val weight: Double) {
		val ws: List<String> = words(text)
		val joined: String = ws.joinToString(" ")
		val uniq: List<String> = ws.toSet().sorted()
		val tokenSet: Set<String> = uniq.toSet()
	}

	/** Whether any token in [sorted] starts with [k] (lower-bound binary search). */
	private fun prefixHit(sorted: List<String>, k: String): Boolean {
		var lo = 0
		var hi = sorted.size
		while (lo < hi) {
			val mid = (lo + hi) / 2
			if (sorted[mid] < k) lo = mid + 1 else hi = mid
		}
		return lo < sorted.size && sorted[lo].startsWith(k)
	}

	private fun sectionsOf(text: String): List<Section> {
		val head = text.substringBefore(META_CONTENTS)
		val rest = text.substringAfter(META_CONTENTS, "")
		return listOf(Section(head, 3.0), Section(rest.substringBefore(META_SAMPLE), 2.0), Section(rest.substringAfter(META_SAMPLE, ""), 1.0))
	}

	/** The keywords of [keys] that match this section (same matching as before: phrase, short exact word, else word-start). */
	private fun matchedKeys(sec: Section, keys: List<String>): List<String> {
		val out = ArrayList<String>()
		for (k0 in keys) {
			val k = k0.lowercase().trim()
			if (k.isEmpty()) continue
			val hit = when {
				k.contains(' ') || k.contains('-') -> sec.joined.contains(words(k).joinToString(" "))
				k.length <= 3 -> sec.tokenSet.contains(k)
				else -> prefixHit(sec.uniq, k)
			}
			if (hit) out.add(k)
		}
		return out
	}

	/** Weighted score over all sections: each matched word counts at its best section's weight. Returns the score and the matched words. */
	private fun scoreKeys(sections: List<Section>, keys: List<String>): Pair<Double, List<String>> {
		val perSection = sections.map { matchedKeys(it, keys) }
		var score = 0.0
		val why = ArrayList<String>()
		for (k0 in keys) {
			val k = k0.lowercase().trim()
			if (k.isEmpty()) continue
			var bestW = 0.0
			for ((idx, m) in perSection.withIndex()) if (k in m) bestW = maxOf(bestW, sections[idx].weight)
			if (bestW > 0) { score += bestW; why.add(k) }
		}
		return Pair(score, why)
	}

	/** The winning subject and why: score weighted 3/2/1 per matched word, hits the matched-word count, why those words. A built-in subject is accepted only confidently (score >= 2: any head or contents hit, or two sampled-text hits) — one passing mention in sampled body text alone (score 1) falls through to Exam prep / Other. */
	class Scored(val subject: String, val score: Double, val hits: Int, val why: List<String>)

	/** The subject Indexium finds for this text, among the user's subjects and its own. User subjects come first, as before; [learned] words (see Store.learnedWords) count as extra keywords of their subject. */
	fun classifyScored(text: String, custom: List<Store.Subject>, learned: Map<String, List<String>> = emptyMap()): Scored {
		val sections = sectionsOf(text)
		var bestUser: Scored? = null
		for (s in custom) {
			val (score, why) = scoreKeys(sections, s.words + (learned[s.name] ?: emptyList()))
			if (score > 0 && (bestUser == null || score > bestUser.score)) bestUser = Scored(s.name, score, why.size, why)
		}
		if (bestUser != null) return bestUser // the user's own subjects come first
		var best: Scored? = null
		for ((name, keys) in BUILTIN) {
			val (score, why) = scoreKeys(sections, keys + (learned[name] ?: emptyList()))
			if (score > 0 && (best == null || score > best.score || (score == best.score && why.size > best.hits))) best = Scored(name, score, why.size, why)
		}
		if (best != null && best.score >= 2.0) return best
		val examWhy = sections.flatMap { matchedKeys(it, EXAM_WORDS) }.distinct()
		if (examWhy.isNotEmpty()) return Scored(EXAM, examWhy.size.toDouble(), examWhy.size, examWhy)
		return Scored(OTHER, 0.0, 0, emptyList())
	}

	fun classify(text: String, custom: List<Store.Subject>, learned: Map<String, List<String>> = emptyMap()): String =
		classifyScored(text, custom, learned).subject

	// Perf: subjectOf is called for every book on every Subjects/Books redraw — cache its result per book, keyed by the inputs that can change it (name+meta hash, subject/learned signature). String.hashCode is cached by the runtime, so repeat calls are near-free.
	private val subjectCache = java.util.concurrent.ConcurrentHashMap<String, Triple<Int, Int, String>>()

	private fun sigHash(custom: List<Store.Subject>, learned: Map<String, List<String>>, aliases: Map<String, String>): Int {
		var h = 1
		for (s in custom) {
			h = 31 * h + s.name.hashCode()
			for (w in s.words) h = 31 * h + w.hashCode()
		}
		for ((k, v) in learned) {
			h += k.hashCode()
			for (w in v) h += 31 * w.hashCode()
		}
		for ((k, v) in aliases) h = 31 * h + k.hashCode() * 31 + v.hashCode()
		return h
	}

	/** The name a canonical subject is shown under (its alias, or itself). Classify and learned words always key on the canonical name. */
	private fun displaySubject(canonical: String, aliases: Map<String, String>): String = aliases[canonical] ?: canonical

	/** The canonical subject behind a shown (display) name. */
	fun canonicalSubject(display: String, aliases: Map<String, String>): String =
		aliases.entries.firstOrNull { it.value.equals(display, true) }?.key ?: display

	fun subjectOf(b: Book, custom: List<Store.Subject>, learned: Map<String, List<String>> = emptyMap(), aliases: Map<String, String> = emptyMap(), enabled: Boolean = true): String {
		if (b.subjectManual && b.subject.isNotEmpty()) return b.subject
		if (!enabled) return OTHER
		val mh = b.meta.hashCode() * 31 + b.name.hashCode()
		val sh = sigHash(custom, learned, aliases) * 31 + 1
		val hit = subjectCache[b.key]
		if (hit != null && hit.first == mh && hit.second == sh) return hit.third
		val out = displaySubject(classify(Files.prettyName(b.name) + " " + b.meta, custom, learned), aliases)
		if (subjectCache.size > 4096) subjectCache.clear()
		subjectCache[b.key] = Triple(mh, sh, out)
		return out
	}

	/** [subjectOf] with the words that decided it, for the book menu's subject line. A book placed by hand reports its stored subject with no "why". */
	fun subjectScored(b: Book, custom: List<Store.Subject>, learned: Map<String, List<String>> = emptyMap(), aliases: Map<String, String> = emptyMap(), enabled: Boolean = true): Scored {
		if (b.subjectManual && b.subject.isNotEmpty()) return Scored(b.subject, 0.0, 0, emptyList())
		if (!enabled) return Scored(OTHER, 0.0, 0, emptyList())
		val s = classifyScored(Files.prettyName(b.name) + " " + b.meta, custom, learned)
		return Scored(displaySubject(s.subject, aliases), s.score, s.hits, s.why)
	}

	/**
	 * Learns from a book the user just put in a subject by hand: words appearing (in file name or
	 * PDF metadata) in at least two of that subject's hand-placed books, and not already a keyword
	 * of any subject, become learned words of the subject — so the next book by the same author
	 * finds its way there by itself. Capped at 24 learned words per subject.
	 */
	fun learnFromManual(ctx: Context, moved: Book) {
		if (!moved.subjectManual || moved.subject.isEmpty()) return
		val target = canonicalSubject(moved.subject, Store.subjectAliases(ctx))
		val mine = Store.books(ctx).filter { it.subjectManual && (it.subject == moved.subject || it.subject == target) }
		if (mine.size < 2) return
		val counts = HashMap<String, Int>()
		for (b in mine) for (w in words(Files.prettyName(b.name) + " " + b.meta.substringBefore(META_CONTENTS)).toSet()) counts[w] = (counts[w] ?: 0) + 1
		val known = HashSet<String>()
		for ((_, ks) in BUILTIN) for (k in ks) known.add(k.lowercase().trim())
		for (k in EXAM_WORDS) known.add(k)
		for (s in Store.subjects(ctx)) { known.addAll(s.words.map { it.lowercase().trim() }); known.addAll(words(s.name)) }
		known.addAll(words(target))
		known.addAll(words(moved.subject))
		val learned = Store.learnedWords(ctx).toMutableMap()
		val have = (learned[target] ?: emptyList()).toMutableList()
		known.addAll(have)
		val fresh = counts.entries
			.filter { it.value >= 2 && it.key.length >= 4 && it.key !in known && it.key !in STOP && !it.key.all { ch -> ch.isDigit() } }
			.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
			.map { it.key }
			.take(maxOf(0, 24 - have.size))
		if (fresh.isEmpty()) return
		have.addAll(fresh)
		learned[target] = have
		Store.setLearnedWords(ctx, learned)
	}

	/** All subject names in the order the Subjects tab offers them in "Move to…". */
	fun allSubjects(custom: List<Store.Subject>, aliases: Map<String, String> = emptyMap()): List<String> =
		(custom.map { it.name } + BUILTIN.map { displaySubject(it.first, aliases) } + listOf(displaySubject(EXAM, aliases), displaySubject(OTHER, aliases))).distinct()

	private val STOP = setOf("the", "and", "for", "with", "from", "edition", "edn", "vol", "volume", "part", "book", "pdf", "new", "complete", "guide", "text", "textbook", "manual", "handbook", "short", "essential", "essentials", "principles", "practice", "chapter", "copy", "final", "updated", "version", "full", "free", "download", "telegram")

	/** Words that come up in several "Other" PDFs: ideas for new subjects. File name + harvested head/contents only — sampled body text would suggest generic words. */
	fun suggestions(others: List<Book>): List<Pair<String, Int>> {
		val count = HashMap<String, Int>()
		for (b in others) for (w in words(Files.prettyName(b.name) + " " + b.meta.substringBefore(META_SAMPLE)).toSet()) {
			if (w.length < 4 || w in STOP || w.all { it.isDigit() }) continue
			count[w] = (count[w] ?: 0) + 1
		}
		return count.filter { it.value >= 2 }.toList().sortedByDescending { it.second }.take(8)
	}
}
