package com.indexium.linux.core

import com.artifex.mupdf.fitz.PDFAnnotation
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/* What Indexium keeps inside a PDF. The keys and JSON must stay the same as in the Android app. */

/** One styled part of a text: [type] 'c' colour, 'b' bold (1/0), 'i' italic (1/0), 'p' size in points. */
class TSpan(var start: Int, var end: Int, val type: Char, val v: Int)

/** How a piece of text looks: colour, bold, italic, size in points, and styled parts. */
class TextStyle(
	var color: Int = 0xFF1C1B19.toInt(),
	var bold: Boolean = false,
	var italic: Boolean = false,
	var pt: Int = 11,
	val spans: MutableList<TSpan> = ArrayList(),
	/** 0 sans, 1 comic (hand-written look), 2 serif. */
	var font: Int = 0,
) {
	fun copy() = TextStyle(color, bold, italic, pt, spans.map { TSpan(it.start, it.end, it.type, it.v) }.toMutableList(), font)

	/** Only the base look (no styled parts), e.g. to remember for the next note. */
	fun base() = TextStyle(color, bold, italic, pt, ArrayList(), font)

	fun json(): String {
		val o = JSONObject().put("c", color).put("b", if (bold) 1 else 0).put("i", if (italic) 1 else 0).put("pt", pt)
		if (font != 0) o.put("f", font)
		if (spans.isNotEmpty()) {
			val a = JSONArray()
			for (s in spans) a.put(JSONArray().put(s.start).put(s.end).put(s.type.toString()).put(s.v))
			o.put("sp", a)
		}
		return o.toString()
	}

	/** Colour, bold, italic and size at [pos] (the last styled part wins). */
	fun at(pos: Int): IntArray {
		val r = intArrayOf(color, if (bold) 1 else 0, if (italic) 1 else 0, pt)
		for (s in spans) if (pos >= s.start && pos < s.end) when (s.type) {
			'c' -> r[0] = s.v; 'b' -> r[1] = s.v; 'i' -> r[2] = s.v; 'p' -> r[3] = s.v
		}
		return r
	}

	/**
	 * After [old] was edited into [new], with the cursor now at [caret]: moves the styled parts along with
	 * their words. What is typed takes the look of the letter before it.
	 */
	fun follow(old: String, new: String, caret: Int = 0) {
		if (spans.isEmpty() || old == new) return
		val most = minOf(old.length, new.length)
		var tail = 0
		while (tail < minOf(most, new.length - caret) && old[old.length - 1 - tail] == new[new.length - 1 - tail]) tail++
		var head = 0
		while (head < most - tail && old[head] == new[head]) head++
		val end = old.length - tail
		val grown = new.length - old.length
		fun move(p: Int) = when { p >= end -> p + grown; p <= head -> p; else -> minOf(p, new.length - tail) }
		for (s in spans) { s.start = move(s.start); s.end = move(s.end) }
		spans.removeAll { it.start >= it.end }
	}

	/** Gives part of the text a look of its own; [type] and [v] as in [TSpan]. */
	fun set(start: Int, end: Int, type: Char, v: Int) {
		val cut = ArrayList<TSpan>()
		for (s in spans) {
			if (s.type != type || s.end <= start || s.start >= end) { cut.add(s); continue }
			if (s.start < start) cut.add(TSpan(s.start, start, type, s.v))
			if (s.end > end) cut.add(TSpan(end, s.end, type, s.v))
		}
		spans.clear()
		spans.addAll(cut)
		spans.add(TSpan(start, end, type, v))
	}

	/** The text as PDF rich text (XHTML), so Adobe and others show the same style. */
	fun rich(text: String): String {
		val cuts = sortedSetOf(0, text.length)
		for (s in spans) { cuts.add(s.start.coerceIn(0, text.length)); cuts.add(s.end.coerceIn(0, text.length)) }
		val sb = StringBuilder()
		val list = cuts.toList()
		for (k in 0 until list.size - 1) {
			val a = list[k]; val b = list[k + 1]
			if (a >= b) continue
			val v = at(a)
			val css = "font-size:" + v[3] + "pt;color:" + String.format("#%06X", v[0] and 0xFFFFFF) +
				(if (v[1] == 1) ";font-weight:bold" else "") + (if (v[2] == 1) ";font-style:italic" else "")
			sb.append("<span style=\"").append(css).append("\">").append(esc(text.substring(a, b))).append("</span>")
		}
		val base = "font-size:" + pt + "pt;color:" + String.format("#%06X", color and 0xFFFFFF)
		return "<?xml version=\"1.0\"?><body xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:xfa=\"http://www.xfa.org/schema/xfa-data/1.0/\" xfa:APIVersion=\"Acrobat:11.0.0\" xfa:spec=\"2.0.2\"><p style=\"$base\">$sb</p></body>"
	}

	private fun esc(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br/>")

	companion object {
		const val KEY = "MgnStyle"

		fun parse(js: String?): TextStyle? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				val pt = if (o.has("pt")) o.optInt("pt", 11) else when (o.optInt("s", 1)) { 0 -> 8; 2 -> 15; else -> 11 }
				val st = TextStyle(o.optInt("c", 0xFF1C1B19.toInt()), o.optInt("b") == 1, o.optInt("i") == 1, pt.coerceIn(4, 96), ArrayList(), o.optInt("f"))
				val a = o.optJSONArray("sp")
				if (a != null) for (k in 0 until a.length()) {
					val x = a.getJSONArray(k)
					st.spans.add(TSpan(x.getInt(0), x.getInt(1), x.getString(2).firstOrNull() ?: 'c', x.getInt(3)))
				}
				st
			}
		} catch (_: Throwable) { null }
	}
}

/** Where a note points: a website, or a place in this or another PDF (known by its Library key). */
class NoteLink(val kind: Char, val url: String = "", val key: String = "", val name: String = "", val page: Int = 0, val y: Float = 0f, val label: String = "",
	/** The PDF's address (content:// or file://), to find it when its Library key changed. */
	val uri: String = "") {
	val isWeb: Boolean get() = kind == 'u'

	/** What the chip shows. */
	fun chip(currentKey: String?): String = when {
		isWeb -> url.removePrefix("https://").removePrefix("http://").take(40)
		label.isNotEmpty() && key == currentKey -> label
		label.isNotEmpty() -> prettyName(name).take(24) + " · " + label
		key == currentKey -> "p." + (page + 1)
		else -> prettyName(name).take(24) + " · p." + (page + 1)
	}

	fun json(): String = ascii(JSONObject().put("k", kind.toString()).put("u", url).put("key", key).put("n", name)
		.put("p", page).put("y", y.toDouble()).put("l", label).put("uri", uri).toString())

	/** As clipboard text. */
	fun clip(): String = if (isWeb) url else "margin://link?d=" + URLEncoder.encode(json(), Charsets.UTF_8).replace("+", "%20")

	companion object {
		const val KEY = "MgnLink"

		private fun scheme(s: String): String? = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(s)?.groupValues?.get(1)

		/** Only these schemes may be opened from a PDF or a note link; anything else (intent:, javascript:, app deep links) is refused. */
		fun isSafeWeb(u: String?): Boolean {
			val s = u?.trim() ?: return false
			if (s.isEmpty() || s.length > 2000 || s.any { it.isWhitespace() || it.code < 32 }) return false
			return when (scheme(s)?.lowercase()) { "http", "https", "mailto" -> true; else -> false }
		}

		/** A link stored in a PDF comes from whoever made the PDF: web links must be safe, PDF addresses content:// or file://. */
		fun parse(js: String?): NoteLink? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				val k = o.optString("k", "p").firstOrNull() ?: 'p'
				val u = o.optString("u")
				var uri = o.optString("uri")
				if (uri.isNotEmpty() && scheme(uri)?.lowercase() !in setOf("content", "file")) uri = ""
				if (k == 'u' && !isSafeWeb(u)) null
				else NoteLink(k, u, o.optString("key"), o.optString("n"),
					o.optInt("p"), o.optDouble("y", 0.0).toFloat(), o.optString("l"), uri)
			}
		} catch (_: Throwable) { null }

		/** A link from clipboard text: an Indexium place link or a web address. */
		fun fromClip(t: String?): NoteLink? {
			val s = t?.trim() ?: return null
			if (s.startsWith("margin://link?d=")) return parse(URLDecoder.decode(s.removePrefix("margin://link?d=").replace("+", "%2B"), Charsets.UTF_8))
			if ((s.startsWith("http://") || s.startsWith("https://")) && !s.contains(' ') && s.length < 2000) return NoteLink('u', url = s)
			return null
		}
	}
}

/**
 * Indexium's own objects on a page: text boxes, typewriter text, pictures and stamps.
 * They are saved as standard annotations (FreeText or Stamp) whose look Indexium draws itself;
 * these details are kept in the annotation (key [KEY]) so Indexium can edit them again.
 */
class Obj(
	var kind: Int,
	var box: RectF,
	var tipX: Float = Float.NaN,
	var tipY: Float = Float.NaN,
	var color: Int = Rgb.BLACK,
	var style: TextStyle = TextStyle(),
	var solid: Boolean = false,
	var design: Int = 0,
	/** A text box that belongs to a picture (moves with it): the picture's annotation id. */
	var group: Int = 0,
	var label: String = "",
	var text: String = "",
	var pics: Int = 0,
	/** A label on the box ("Exam", "Tip"…) */
	var tag: String = "",
	var locked: Boolean = false,
	/** Arrow to [tipX]/[tipY]: on/off, 0 straight / 1 elbow / 2 curved, elbow point; anchored = target stays put when the box moves. */
	var arrowOn: Boolean = false,
	var arrowMode: Int = 1,
	var elbowX: Float = Float.NaN,
	var elbowY: Float = Float.NaN,
	var arrowAnchored: Boolean = false,
) {
	val hasTip: Boolean get() = !tipX.isNaN()
	/** The arrow is shown only with a target point to point at. */
	val hasArrow: Boolean get() = arrowOn && hasTip
	val isText: Boolean get() = kind == TEXTBOX || kind == TYPEWRITER

	fun copy() = Obj(kind, RectF(box), tipX, tipY, color, style.copy(), solid, design, group, label, text, pics, tag, locked, arrowOn, arrowMode, elbowX, elbowY, arrowAnchored)

	fun json(): String = JSONObject()
		.put("v", 5).put("k", kind)
		.put("bx", box.left.toDouble()).put("by", box.top.toDouble()).put("bw", box.width().toDouble()).put("bh", box.height().toDouble())
		.put("t", if (hasTip) 1 else 0).put("tx", if (hasTip) tipX.toDouble() else 0.0).put("ty", if (hasTip) tipY.toDouble() else 0.0)
		.put("c", color).put("st", style.json()).put("so", if (solid) 1 else 0).put("d", design).put("g", group)
		.put("tg", tag)
		.put("l", label).put("locked", locked)
		.put("ar", if (arrowOn) 1 else 0).put("am", arrowMode)
		.put("aa", if (arrowAnchored) 1 else 0)
		.apply { if (!elbowX.isNaN() && !elbowY.isNaN()) { put("ex", elbowX.toDouble()); put("ey", elbowY.toDouble()) } }
		.toString().let { ascii(it) }

	companion object {
		const val KEY = "MgnObj"
		const val TEXTBOX = 1
		const val TYPEWRITER = 2
		const val PICTURE = 3
		const val STAMP = 4

		fun parse(js: String?, text: String): Obj? = try {
			if (js.isNullOrEmpty()) null else {
				val o = JSONObject(js)
				val bx = o.getDouble("bx").toFloat(); val by = o.getDouble("by").toFloat()
				val tip = o.optInt("t") == 1
				Obj(o.optInt("k"), RectF(bx, by, bx + o.getDouble("bw").toFloat(), by + o.getDouble("bh").toFloat()),
					if (tip) o.getDouble("tx").toFloat() else Float.NaN, if (tip) o.getDouble("ty").toFloat() else Float.NaN,
					o.optInt("c", Rgb.BLACK), TextStyle.parse(o.optString("st")) ?: TextStyle(), o.optInt("so") == 1,
					o.optInt("d"), o.optInt("g"),
					o.optString("l").replace(Regex("\\\\u([0-9a-fA-F]{4})")) { m -> m.groupValues[1].toInt(16).toChar().toString() },
					text, 0,
					o.optString("tg").replace(Regex("\\\\u([0-9a-fA-F]{4})")) { m -> m.groupValues[1].toInt(16).toChar().toString() }).apply {
					locked = o.optBoolean("locked")
					// v4 files carried a tip with no arrow flag: show it now (elbow mode, free target).
					arrowOn = o.optInt("ar", if (tip) 1 else 0) == 1
					arrowMode = o.optInt("am", 1)
					if (o.has("ex") && o.has("ey")) { elbowX = o.getDouble("ex").toFloat(); elbowY = o.getDouble("ey").toFloat() }
					arrowAnchored = o.optInt("aa") == 1
				}
			}
		} catch (_: Throwable) { null }
	}
}

/** A file name without its ".pdf". */
fun prettyName(name: String) = name.removeSuffix(".pdf").removeSuffix(".PDF")

/** JSON with every non-ASCII character escaped (PDF strings stay plain ASCII). */
fun ascii(s: String): String {
	val sb = StringBuilder(s.length + 16)
	for (ch in s) if (ch.code < 128) sb.append(ch) else sb.append(String.format("\\u%04x", ch.code))
	return sb.toString()
}

/**
 * An arrow from a note to a page point, kept on the annotation itself.
 * [mode] 0 straight, 1 elbow, 2 curved; [tx]/[ty] the target the head points at,
 * [ex]/[ey] the elbow (may be NaN until placed); [anchored] targets pinned to
 * highlighted text stay put when the host moves.
 */
class ArrowVal(
	var mode: Int = 1,
	var tx: Float, var ty: Float,
	var ex: Float = Float.NaN, var ey: Float = Float.NaN,
	var anchored: Boolean = false,
) {
	fun copy() = ArrowVal(mode, tx, ty, ex, ey, anchored)

	fun json(): String = ascii(JSONObject()
		.put("am", mode).put("tx", tx.toDouble()).put("ty", ty.toDouble())
		.put("a", if (anchored) 1 else 0)
		.apply { if (!ex.isNaN() && !ey.isNaN()) { put("ex", ex.toDouble()); put("ey", ey.toDouble()) } }
		.toString())

	companion object {
		const val KEY = "MgnArrow"

		fun parse(js: String?): ArrowVal? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				ArrowVal(o.optInt("am", 1), o.optDouble("tx").toFloat(), o.optDouble("ty").toFloat(),
					if (o.has("ex")) o.getDouble("ex").toFloat() else Float.NaN,
					if (o.has("ey")) o.getDouble("ey").toFloat() else Float.NaN,
					o.optInt("a") == 1)
			}
		} catch (_: Throwable) { null }
	}
}

/** An annotation, known by its PDF object number so it can be found again after other edits. */
class Annot(
	val id: Int, val type: Int, val rect: RectF, val quads: List<FloatArray>,
	val color: Int, val hidden: Boolean, val contents: String,
	/** Pen strokes: x,y,x,y… in page points. */
	val ink: List<FloatArray>,
	/** Indexium's text box / typewriter / picture / stamp details. */
	val obj: Obj?,
	/** Style of a note's text. */
	val style: TextStyle?,
	/** Number of pictures kept in this note. */
	val pics: Int,
	/** For a reply: the id of the note it answers. */
	val replyTo: Int,
	val icon: String,
	val fileName: String,
	/** For lines and arrows: x0, y0, x1, y1. */
	val line: FloatArray?,
	/** Names of files kept inside this note. */
	val files: List<String> = emptyList(),
	/** Where this note points (a website or a place in a PDF). */
	val link: NoteLink? = null,
	/** The user's own note kind (sticky notes). */
	val cat: String = "",
	/** The note's arrow, when it has one (text boxes carry theirs in [Obj]). */
	val arrow: ArrowVal? = null
) {
	val isMarkup: Boolean get() = type == PDFAnnotation.TYPE_HIGHLIGHT || type == PDFAnnotation.TYPE_UNDERLINE ||
		type == PDFAnnotation.TYPE_SQUIGGLY || type == PDFAnnotation.TYPE_STRIKE_OUT
	val isNote: Boolean get() = type == PDFAnnotation.TYPE_TEXT && replyTo == 0
	val isReply: Boolean get() = replyTo != 0
	val isInk: Boolean get() = type == PDFAnnotation.TYPE_INK
	val isObj: Boolean get() = obj != null
	val isPicture: Boolean get() = obj?.kind == Obj.PICTURE
	val isAttachment: Boolean get() = type == PDFAnnotation.TYPE_FILE_ATTACHMENT
	val isShape: Boolean get() = type == PDFAnnotation.TYPE_SQUARE || type == PDFAnnotation.TYPE_CIRCLE || type == PDFAnnotation.TYPE_LINE
	/** Things that can be dragged to another place. */
	val movable: Boolean get() = obj?.locked != true && (isNote || isObj || isAttachment || isShape || isInk)
	/** Pen strokes and shapes can be made larger or smaller with a corner handle. */
	val resizable: Boolean get() = isInk || isNote || type == PDFAnnotation.TYPE_SQUARE || type == PDFAnnotation.TYPE_CIRCLE || type == PDFAnnotation.TYPE_LINE
	/** Where the text of a note lives (sticky note, highlight, object…). */
	val text: String get() = obj?.text ?: contents
}

/** A form field. */
class Widget(
	val id: Int, val type: Int, val rect: RectF, val value: String, val options: Array<String>,
	val readOnly: Boolean, val multiline: Boolean, val name: String
)

/** Changes to a note's files, link and kind, done together with the edit that adds or changes it. */
class Extras(
	val link: NoteLink? = null, val setLink: Boolean = false,
	val cat: String? = null,
	val files: List<File> = emptyList(), val removeFiles: List<Int> = emptyList(),
	/** Sticky-note icon size in points (20 is the standard size). */
	val size: Int? = null,
	/** Arrow for a new note; [setArrow] writes it (or removes it, when [arrow] is null). */
	val arrow: ArrowVal? = null, val setArrow: Boolean = false,
) {
	val empty: Boolean get() = !setLink && cat == null && files.isEmpty() && removeFiles.isEmpty() && size == null && !setArrow
}

