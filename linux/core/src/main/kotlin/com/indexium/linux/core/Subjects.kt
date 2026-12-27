package com.indexium.linux.core

import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Outline

/** A subject the user made, with the words that find its books. */
class Subject(val name: String, val words: List<String>)

/** Sorts books by subject from their name and what is written inside them. The same rules as in the Android app. */
object Subjects {
	/** Marks the parts of a book's harvested words: its title and keywords, then its contents list, then its first pages. */
	private const val META_CONTENTS = "\u0002"
	private const val META_SAMPLE = "\u0003"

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

	// One shared split regex (compiling it per words() call dominated classify before), and sections match keywords by binary search over their sorted unique tokens instead of rescanning every token per keyword.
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

	/** The subject for this text, and why. The user's own subjects come first. */
	fun classifyScored(text: String, custom: List<Subject>, learned: Map<String, List<String>> = emptyMap()): Scored {
		val sections = sectionsOf(text)
		var bestUser: Scored? = null
		for (s in custom) {
			val (score, why) = scoreKeys(sections, s.words + learned[s.name].orEmpty())
			if (score > 0 && (bestUser == null || score > bestUser.score)) bestUser = Scored(s.name, score, why.size, why)
		}
		if (bestUser != null) return bestUser // the user's own subjects come first
		var best: Scored? = null
		for ((name, keys) in BUILTIN) {
			val (score, why) = scoreKeys(sections, keys + learned[name].orEmpty())
			if (score > 0 && (best == null || score > best.score || (score == best.score && why.size > best.hits))) best = Scored(name, score, why.size, why)
		}
		if (best != null && best.score >= 2.0) return best
		val examWhy = sections.flatMap { matchedKeys(it, EXAM_WORDS) }.distinct()
		if (examWhy.isNotEmpty()) return Scored(EXAM, examWhy.size.toDouble(), examWhy.size, examWhy)
		return Scored(OTHER, 0.0, 0, emptyList())
	}

	fun classify(text: String, custom: List<Subject>, learned: Map<String, List<String>> = emptyMap()): String =
		classifyScored(text, custom, learned).subject

	/**
	 * New words for [subject] from the [books] put there by hand: those that come up in at least two of
	 * them and don't belong to a subject yet. So the next book by the same author finds its own way.
	 */
	fun learn(subject: String, books: List<String>, custom: List<Subject>, have: List<String>): List<String> {
		if (books.size < 2) return emptyList()
		val count = HashMap<String, Int>()
		for (b in books) for (w in words(b.substringBefore(META_CONTENTS)).toSet()) count[w] = (count[w] ?: 0) + 1
		val known = (BUILTIN.flatMap { it.second } + EXAM_WORDS + custom.flatMap { it.words }).mapTo(HashSet()) { it.lowercase().trim() }
		custom.forEach { known.addAll(words(it.name)) }
		known.addAll(words(subject) + have)
		return count.entries.filter { it.value >= 2 && it.key.length >= 4 && it.key !in known && it.key !in STOP && !it.key.all(Char::isDigit) }
			.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key }.take(maxOf(0, LEARN_MAX - have.size))
	}

	private const val LEARN_MAX = 24
	/** Indexium's own subjects. */
	val own: List<String> get() = BUILTIN.map { it.first } + EXAM + OTHER

	private val STOP = setOf("the", "and", "for", "with", "from", "edition", "edn", "vol", "volume", "part", "book", "pdf", "new", "complete", "guide", "text", "textbook", "manual", "handbook", "short", "essential", "essentials", "principles", "practice", "chapter", "copy", "final", "updated", "version", "full", "free", "download", "telegram")

	/** The words inside a PDF that say what it is about. The slower parts are read only while they are needed. */
	internal fun harvest(d: Document, name: String): String {
		val head = listOf(Document.META_INFO_TITLE, "info:Subject", "info:Keywords")
			.mapNotNull { k -> try { d.getMetaData(k) } catch (_: Throwable) { null } }
			.filter { it.isNotBlank() }.joinToString(" ").take(400)
		var words = head
		fun enough() = classifyScored(prettyName(name) + " " + words, emptyList()).score >= 2.0
		if (!enough()) words += META_CONTENTS + outlineTitles(d)
		if (!enough()) words += (if (META_CONTENTS in words) "" else META_CONTENTS) + META_SAMPLE + sampleText(d)
		return words.take(2000)
	}

	private fun outlineTitles(d: Document): String {
		val out = ArrayList<String>()
		fun add(list: Array<Outline>, depth: Int) {
			for (node in list) {
				if (out.size >= 48) return
				node.title?.takeIf { it.isNotBlank() }?.let { out.add(it.trim()) }
				if (depth < 4) node.down?.let { add(it, depth + 1) }
			}
		}
		try { d.loadOutline()?.let { add(it, 0) } } catch (_: Throwable) { }
		return out.joinToString(" ").take(800)
	}

	private fun sampleText(d: Document): String {
		val sb = StringBuilder()
		for (i in 0 until minOf(3, d.countPages())) {
			if (sb.length >= 1200) break
			try {
				val pg = d.loadPage(i)
				val st = pg.toStructuredText("preserve-whitespace,preserve-ligatures")
				try { sb.append(st.asText()).append(' ') } finally { st.destroy(); pg.destroy() }
			} catch (_: Throwable) { }
		}
		return sb.toString().replace(Regex("\\s+"), " ").take(1200)
	}

	/** Every subject a book can be put in. */
	fun all(custom: List<Subject>): List<String> = (custom.map { it.name } + BUILTIN.map { it.first } + EXAM + OTHER).distinct()

	/** Words that come up in several books without a subject: ideas for new ones. */
	fun suggestions(names: List<String>): List<String> {
		val count = HashMap<String, Int>()
		for (n in names) for (w in words(n.substringBefore(META_SAMPLE)).toSet()) {
			if (w.length < 4 || w in STOP || w.all { it.isDigit() }) continue
			count[w] = (count[w] ?: 0) + 1
		}
		return count.filter { it.value >= 2 }.toList().sortedByDescending { it.second }.take(8).map { it.first }
	}
}
