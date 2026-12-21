package com.indexium.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.MetricAffectingSpan
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/* ---------- rich text: a base style plus styled parts ---------- */

/** One styled part of a text: [type] 'c' colour, 'b' bold (1/0), 'i' italic (1/0), 'p' size in points. */
class TSpan(var start: Int, var end: Int, val type: Char, val v: Int)

/** Text colour (on the whole text) for a part. */
class ColSpan(val c: Int) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.color = c }
}

/**
 * A colour part drawn in [shown] but saved as [saved]: used only inside the
 * editors, where the true colour would vanish on the surface being typed on
 * (e.g. black text in the Dark note panel). [TextStyle.fromSpanned] reads back
 * [saved], so what reaches the PDF is untouched.
 */
class DisplayColSpan(val shown: Int, val saved: Int) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.color = shown }
}

/** The span to draw colour [c] on ground [bg]: true colour, or readable stand-in (see [DisplayColSpan]). */
fun colourSpan(c: Int, bg: Int): Any {
	val shown = Ui.readableOn(c, bg)
	return if (shown == c) ColSpan(c) else DisplayColSpan(shown, c)
}

/** Bold on or off for a part. */
class BoldSpan(val on: Boolean) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) = apply(tp)
	override fun updateMeasureState(tp: TextPaint) = apply(tp)
	private fun apply(tp: TextPaint) = Art.face(tp, on, null)
}

/** Italic on or off for a part. */
class ItalSpan(val on: Boolean) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) = apply(tp)
	override fun updateMeasureState(tp: TextPaint) = apply(tp)
	private fun apply(tp: TextPaint) = Art.face(tp, null, on)
}

/** Size in points for a part; [k] turns points into the units being drawn in (1 on the page). */
class PtSpan(val pt: Int, val k: Float = 1f) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) { tp.textSize = pt * k }
	override fun updateMeasureState(tp: TextPaint) { tp.textSize = pt * k }
}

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

	/**
	 * [text] with this style's parts as Android spans; [k] turns points into drawing units.
	 * With [displayBg] given (editing/preview surfaces only), a colour part that
	 * would vanish on that ground is drawn readable via [DisplayColSpan] while
	 * still saving as itself; without it, spans are the true colours (the page).
	 */
	fun spanned(text: String, k: Float = 1f, displayBg: Int? = null): SpannableString {
		val sp = SpannableString(text)
		for (s in spans) {
			val a = s.start.coerceIn(0, text.length); val b = s.end.coerceIn(0, text.length)
			if (a >= b) continue
			val span: Any = when (s.type) {
				'c' -> if (displayBg == null) ColSpan(s.v) else colourSpan(s.v, displayBg)
				'b' -> BoldSpan(s.v == 1); 'i' -> ItalSpan(s.v == 1); else -> PtSpan(s.v, k)
			}
			sp.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
		}
		return sp
	}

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

		/** Reads the styled parts back from an edited text (Indexium's own spans). */
		fun fromSpanned(s: Spanned, base: TextStyle): TextStyle {
			val st = base.base()
			for (x in s.getSpans(0, s.length, Any::class.java)) {
				val a = s.getSpanStart(x); val b = s.getSpanEnd(x)
				if (a < 0 || b <= a) continue
				when (x) {
					is DisplayColSpan -> st.spans.add(TSpan(a, b, 'c', x.saved))
					is ColSpan -> st.spans.add(TSpan(a, b, 'c', x.c))
					is BoldSpan -> st.spans.add(TSpan(a, b, 'b', if (x.on) 1 else 0))
					is ItalSpan -> st.spans.add(TSpan(a, b, 'i', if (x.on) 1 else 0))
					is PtSpan -> st.spans.add(TSpan(a, b, 'p', x.pt))
				}
			}
			return st
		}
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
		label.isNotEmpty() -> Files.prettyName(name).take(24) + " · " + label
		key == currentKey -> "p." + (page + 1)
		else -> Files.prettyName(name).take(24) + " · p." + (page + 1)
	}

	fun json(): String = Art.ascii(JSONObject().put("k", kind.toString()).put("u", url).put("key", key).put("n", name)
		.put("p", page).put("y", y.toDouble()).put("l", label).put("uri", uri).toString())

	/** As clipboard text. */
	fun clip(): String = if (isWeb) url else "margin://link?d=" + Uri.encode(json())

	companion object {
		const val KEY = "MgnLink"

		/** Only these schemes may be opened from a PDF or a note link; anything else (intent:, javascript:, app deep links) is refused. */
		fun isSafeWeb(u: String?): Boolean {
			val s = u?.trim() ?: return false
			if (s.isEmpty() || s.length > 2000 || s.any { it.isWhitespace() || it.code < 32 }) return false
			return when (Uri.parse(s).scheme?.lowercase()) { "http", "https", "mailto" -> true; else -> false }
		}

		/** A link stored in a PDF comes from whoever made the PDF: web links must be safe, PDF addresses content:// or file://. */
		fun parse(js: String?): NoteLink? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				val k = o.optString("k", "p").firstOrNull() ?: 'p'
				val u = o.optString("u")
				var uri = o.optString("uri")
				if (uri.isNotEmpty() && Uri.parse(uri).scheme?.lowercase() !in setOf("content", "file")) uri = ""
				if (k == 'u' && !isSafeWeb(u)) null
				else NoteLink(k, u, o.optString("key"), o.optString("n"),
					o.optInt("p"), o.optDouble("y", 0.0).toFloat(), o.optString("l"), uri)
			}
		} catch (_: Throwable) { null }

		/** A link from clipboard text: a Indexium place link or a web address. */
		fun fromClip(t: String?): NoteLink? {
			val s = t?.trim() ?: return null
			if (s.startsWith("margin://link?d=")) return parse(Uri.decode(s.removePrefix("margin://link?d=")))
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
	var color: Int = Color.BLACK,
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
		.toString().let { Art.ascii(it) }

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
					o.optInt("c", Color.BLACK), TextStyle.parse(o.optString("st")) ?: TextStyle(), o.optInt("so") == 1,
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

/** Drawing Indexium's objects (used for the saved look and for the live preview while editing or dragging). */
object Art {
	const val INK = 0xFF1C1B19.toInt()
	const val PAD = 4f

	/** JSON with every non-ASCII character escaped (PDF strings stay plain ASCII). */
	fun ascii(s: String): String {
		val sb = StringBuilder(s.length + 16)
		for (ch in s) if (ch.code < 128) sb.append(ch) else sb.append(String.format("\\u%04x", ch.code))
		return sb.toString()
	}

	/** Sets bold and/or italic on a paint, keeping what is not given. */
	fun face(tp: TextPaint, bold: Boolean?, italic: Boolean?) {
		val cur = tp.typeface?.style ?: 0
		val b = bold ?: (cur == Typeface.BOLD || cur == Typeface.BOLD_ITALIC)
		val i = italic ?: (cur == Typeface.ITALIC || cur == Typeface.BOLD_ITALIC)
		val s = when { b && i -> Typeface.BOLD_ITALIC; b -> Typeface.BOLD; i -> Typeface.ITALIC; else -> Typeface.NORMAL }
		if (s != cur) tp.typeface = Typeface.create(tp.typeface ?: Typeface.SANS_SERIF, s)
	}

	/** The font family: 0 sans, 1 comic ("casual", hand-written look), 2 serif. */
	fun family(font: Int): Typeface = when (font) {
		1 -> Typeface.create("casual", Typeface.NORMAL) ?: Typeface.SANS_SERIF
		2 -> Typeface.SERIF
		else -> Typeface.SANS_SERIF
	}

	fun paint(st: TextStyle): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
		textSize = st.pt.toFloat()
		color = st.color
		val f = when { st.bold && st.italic -> Typeface.BOLD_ITALIC; st.bold -> Typeface.BOLD; st.italic -> Typeface.ITALIC; else -> Typeface.NORMAL }
		typeface = Typeface.create(family(st.font), f)
	}

	@Suppress("DEPRECATION")
	fun layout(text: String, st: TextStyle, width: Float): StaticLayout =
		StaticLayout(if (text.isEmpty()) SpannableString(" ") else st.spanned(text), paint(st), Math.ceil(maxOf(10f, width).toDouble()).toInt(),
			Layout.Alignment.ALIGN_NORMAL, 1.15f, 0f, false)

	private fun pad(o: Obj) = when {
		o.kind == Obj.TYPEWRITER -> 1f
		o.kind == Obj.TEXTBOX && o.design == COMIC -> PAD + 3f
		o.kind == Obj.TEXTBOX && o.design == EXCERPT -> PAD + 3.5f
		else -> PAD
	}

	/** The width the text wants on one line per paragraph (plus padding). */
	fun naturalWidth(o: Obj): Float {
		val p = paint(o.style)
		val sp = o.style.spanned(o.text.ifEmpty { "  " })
		var w = 0f
		var a = 0
		val s = sp.toString()
		while (a <= s.length) {
			var b = s.indexOf('\n', a)
			if (b < 0) b = s.length
			w = maxOf(w, Layout.getDesiredWidth(sp, a, b, p))
			a = b + 1
		}
		return w + 2 * pad(o) + 2f
	}

	/** Width from the text (between [minW] and [maxW]), then the height. */
	fun autoSize(o: Obj, minW: Float, maxW: Float) {
		val w = naturalWidth(o).coerceIn(minW, maxOf(minW, maxW))
		o.box.right = o.box.left + w
		fit(o)
	}

	/** Sets the box height to fit the text (text objects), or the stamp's size to its label. */
	fun fit(o: Obj) {
		when (o.kind) {
			Obj.TEXTBOX, Obj.TYPEWRITER -> {
				val pad = pad(o)
				val l = layout(o.text, o.style, o.box.width() - 2 * pad)
				o.box.bottom = o.box.top + l.height + 2 * pad + (if (o.label.isNotEmpty()) CHIP_H + 2f else 0f)
			}
			Obj.STAMP -> {
				val h = if (o.box.height() >= 8f) o.box.height() else 24f
				val p = paint(TextStyle(o.color, true, false, 14)).apply { textSize = h * 0.58f }
				var w = p.measureText(o.label) + h * (if (o.design == 2) 0.9f else 0.67f)
				if (o.design == 2) w = maxOf(w, h)
				o.box.right = o.box.left + w
				o.box.bottom = o.box.top + h
			}
		}
	}

	/** Nearest point on [box]'s perimeter toward (x, y); a point inside the box maps to its nearest edge, never inside. */
	fun edgePoint(box: RectF, x: Float, y: Float): FloatArray {
		if (box.contains(x, y)) {
			val dl = x - box.left; val dr = box.right - x; val dt = y - box.top; val db = box.bottom - y
			val m = minOf(dl, dr, dt, db)
			return when (m) {
				dl -> floatArrayOf(box.left, y)
				dr -> floatArrayOf(box.right, y)
				dt -> floatArrayOf(x, box.top)
				else -> floatArrayOf(x, box.bottom)
			}
		}
		return floatArrayOf(x.coerceIn(box.left, box.right), y.coerceIn(box.top, box.bottom))
	}

	/** (x, y) pushed out of [box] (grown by [pad]) to the nearest side: an arrow point must never rest under its host. */
	fun pushOutside(box: RectF, x: Float, y: Float, pad: Float): FloatArray {
		val x0 = box.left - pad; val x1 = box.right + pad; val y0 = box.top - pad; val y1 = box.bottom + pad
		if (x > x0 && x < x1 && y > y0 && y < y1) {
			val dl = x - x0; val dr = x1 - x; val dt = y - y0; val db = y1 - y
			val m = minOf(dl, dr, dt, db)
			return when (m) {
				dl -> floatArrayOf(x0, y.coerceIn(y0, y1))
				dr -> floatArrayOf(x1, y.coerceIn(y0, y1))
				dt -> floatArrayOf(x.coerceIn(x0, x1), y0)
				else -> floatArrayOf(x.coerceIn(x0, x1), y1)
			}
		}
		return floatArrayOf(x, y)
	}

	/** The elbow for [o] pointing at (tx, ty): the midpoint in straight mode, else the stored point kept outside the box. */
	fun elbowPoint(o: Obj, tx: Float, ty: Float): FloatArray {
		if (o.arrowMode == 0 || o.elbowX.isNaN()) {
			val s = edgePoint(o.box, tx, ty)
			return floatArrayOf((s[0] + tx) / 2f, (s[1] + ty) / 2f)
		}
		return pushOutside(o.box, o.elbowX, o.elbowY, 22f)
	}

	/** Draws [o]'s arrow on a page-points canvas: perimeter start, elbow bend, arrowhead at the target. */
	fun drawArrow(c: Canvas, o: Obj) {
		if (!o.hasArrow) return
		val tp = pushOutside(o.box, o.tipX, o.tipY, 10f)
		val e = elbowPoint(o, tp[0], tp[1])
		val s = edgePoint(o.box, if (o.arrowMode == 0) tp[0] else e[0], if (o.arrowMode == 0) tp[1] else e[1])
		val p = Path()
		p.moveTo(s[0], s[1])
		when (o.arrowMode) {
			0 -> p.lineTo(tp[0], tp[1])
			2 -> p.quadTo(e[0], e[1], tp[0], tp[1])
			else -> { p.lineTo(e[0], e[1]); p.lineTo(tp[0], tp[1]) }
		}
		val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
			style = Paint.Style.STROKE; strokeWidth = 1.3f; color = o.color
			strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
		}
		c.drawPath(p, paint)
		// Filled arrowhead at the target, along the last stretch of line.
		val fx = if (o.arrowMode == 0) s[0] else e[0]
		val fy = if (o.arrowMode == 0) s[1] else e[1]
		val ang = Math.atan2((tp[1] - fy).toDouble(), (tp[0] - fx).toDouble())
		val len = 7f; val half = 0.46
		val head = Path()
		head.moveTo(tp[0], tp[1])
		head.lineTo((tp[0] - len * Math.cos(ang + half)).toFloat(), (tp[1] - len * Math.sin(ang + half)).toFloat())
		head.lineTo((tp[0] - len * Math.cos(ang - half)).toFloat(), (tp[1] - len * Math.sin(ang - half)).toFloat())
		head.close()
		c.drawPath(head, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = o.color })
	}

	/** The object's box with a small margin, used when rendering it; an arrow's points are included so nothing is clipped. */
	fun bounds(o: Obj): RectF {
		val r = RectF(o.box)
		r.inset(-6f, -6f)
		if (o.hasArrow) {
			val tp = pushOutside(o.box, o.tipX, o.tipY, 10f)
			val e = elbowPoint(o, tp[0], tp[1])
			val s = edgePoint(o.box, if (o.arrowMode == 0) tp[0] else e[0], if (o.arrowMode == 0) tp[1] else e[1])
			r.union(s[0], s[1]); r.union(e[0], e[1]); r.union(tp[0], tp[1])
			r.inset(-8f, -8f)
		}
		return r
	}

	/** Draws [o] on a canvas whose units are page points. [picture] is used for PICTURE objects. */
	fun draw(c: Canvas, o: Obj, picture: Bitmap? = null, withText: Boolean = true) {
		val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f; color = o.color; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
		val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
		val b = o.box
		when (o.kind) {
			Obj.TEXTBOX -> {
				drawArrow(c, o)
				if (o.design == EXCERPT) {
					// A piece taken from a PDF: a soft tint and a bar down its left side, no frame.
					fill.color = (o.color and 0x00FFFFFF) or 0x12000000
					c.drawRoundRect(b, 4f, 4f, fill)
					fill.color = o.color or 0xFF000000.toInt()
					c.drawRoundRect(RectF(b.left + 1f, b.top + 3f, b.left + 3f, b.bottom - 3f), 1f, 1f, fill)
				} else if (o.design == COMIC) {
					// Speech bubble: rounded body with a small tail at the bottom left.
					val body = RectF(b.left, b.top, b.right, b.bottom - 5f)
					val r = minOf(9f, body.height() / 2f)
					val shape = Path(); shape.addRoundRect(body, r, r, Path.Direction.CW)
					val t = Path(); t.moveTo(b.left + 9f, body.bottom - 1f); t.lineTo(b.left + 6f, b.bottom); t.lineTo(b.left + 18f, body.bottom - 1f); t.close()
					shape.op(t, Path.Op.UNION)
					fill.color = Color.WHITE; c.drawPath(shape, fill)
					stroke.strokeWidth = 1.2f; c.drawPath(shape, stroke)
				} else if (o.design == PLAIN_SRC) {
					// A piece sent to a notebook as plain lines: no fill, bar or frame —
					// the text sits on the paper like a typed note (source line below).
				} else {
					if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
					c.drawRect(b, stroke)
				}
				if (withText) drawText(c, o.text, o.style, b, pad(o))
				drawBackChip(c, o)
				if (o.pics > 0) picBadge(c, b.right, b.top, o.color)
			}
			Obj.TYPEWRITER -> {
				if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
				if (withText) drawText(c, o.text, o.style, b, 1f)
			}
			Obj.STAMP -> {
				// Design: 0 box, 1 text only, 2 round. Everything scales with the box height.
				val h = b.height()
				stroke.strokeWidth = maxOf(1.1f, h * 0.067f)
				val inner = RectF(b.left + stroke.strokeWidth / 2f, b.top + stroke.strokeWidth / 2f, b.right - stroke.strokeWidth / 2f, b.bottom - stroke.strokeWidth / 2f)
				if (o.solid) { fill.color = Color.WHITE; if (o.design == 2) c.drawOval(inner, fill) else c.drawRoundRect(inner, h * 0.17f, h * 0.17f, fill) }
				when (o.design) {
					1 -> { }
					2 -> c.drawOval(inner, stroke)
					else -> c.drawRoundRect(inner, h * 0.17f, h * 0.17f, stroke)
				}
				val p = paint(TextStyle(o.color, true, false, 14)).apply { textSize = h * 0.58f; textAlign = Paint.Align.CENTER }
				c.drawText(o.label, b.centerX(), b.centerY() + h * 0.2f, p)
			}
			Obj.PICTURE -> {
				// Plain-source pictures carry the source line in a strip under the image
				// (the box is extended by CHIP_H + 2 when placed); other pictures fill the box.
				val img = if (isPlainSource(o)) RectF(b.left, b.top, b.right, b.bottom - CHIP_H - 2f) else b
				if (picture != null) c.drawBitmap(picture, null, img, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
				stroke.color = 0x55000000; stroke.strokeWidth = 0.6f
				c.drawRect(img, stroke)
				drawBackChip(c, o)
			}
		}
	}

	/** Text box design for a piece taken from a PDF into a notebook. */
	const val EXCERPT = 1
	/** A text box drawn as a comic speech bubble. */
	const val COMIC = 2
	/** A piece sent to a notebook as plain lines: no tint/bar/frame (text box), and its
	 *  [Obj.label] is a tiny source line, not a pill (also for pictures: line under the image). */
	const val PLAIN_SRC = 3
	const val CHIP_H = 9f

	/** Whether [o]'s label is a plain source line (its [PLAIN_SRC] design) rather than the pill. */
	fun isPlainSource(o: Obj): Boolean =
		o.label.isNotEmpty() && o.design == PLAIN_SRC && (o.kind == Obj.TEXTBOX || o.kind == Obj.PICTURE)

	/** The small "↩ Book · p.42" label of a piece in a notebook (its [Obj.label]): where it is drawn and tapped. */
	fun chipRect(o: Obj): RectF? {
		if (o.label.isEmpty() || !(o.kind == Obj.TEXTBOX || o.kind == Obj.PICTURE)) return null
		val p = chipPaint(o)
		val w = p.measureText(o.label) + 6f
		// Plain text lines right-align their source under the text; pills sit at the left.
		val x = if (isPlainSource(o) && o.kind == Obj.TEXTBOX)
			(o.box.right - pad(o) - w).coerceAtLeast(o.box.left + pad(o))
			else o.box.left + (if (o.kind == Obj.PICTURE) 3f else pad(o))
		val y = o.box.bottom - CHIP_H - (if (o.kind == Obj.PICTURE && !isPlainSource(o)) 3f else 2f)
		return RectF(x, y, minOf(o.box.right - 2f, x + w), y + CHIP_H)
	}

	private fun chipPaint(o: Obj) = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 6.2f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); color = o.color or 0xFF000000.toInt() }

	private fun drawBackChip(c: Canvas, o: Obj) {
		val r = chipRect(o) ?: return
		if (isPlainSource(o)) {
			// Plain lines: just the tiny muted source text in the same rect (same tap target), no pill.
			val p = chipPaint(o).apply { color = 0xFF6B6862.toInt() }
			c.save()
			c.clipRect(r)
			c.drawText(android.text.TextUtils.ellipsize(o.label, android.text.TextPaint(p), maxOf(0f, r.width() - 6f), android.text.TextUtils.TruncateAt.END).toString(), r.left + 3f, r.centerY() + 2.2f, p)
			c.restore()
			return
		}
		val p = chipPaint(o)
		val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
		val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.5f; color = (o.color and 0x00FFFFFF) or 0x99000000.toInt() }
		c.drawRoundRect(r, CHIP_H / 2f, CHIP_H / 2f, bg)
		c.drawRoundRect(r, CHIP_H / 2f, CHIP_H / 2f, line)
		c.save()
		c.clipRect(r)
		c.drawText(android.text.TextUtils.ellipsize(o.label, android.text.TextPaint(p), maxOf(0f, r.width() - 6f), android.text.TextUtils.TruncateAt.END).toString(), r.left + 3f, r.centerY() + 2.2f, p)
		c.restore()
	}

	/** Where the text starts inside the box (page points from the box's top-left corner). */
	fun textInset(o: Obj): Float = pad(o)

	private fun drawText(c: Canvas, text: String, st: TextStyle, b: RectF, pad: Float) {
		val l = layout(text, st, b.width() - 2 * pad)
		c.save()
		c.translate(b.left + pad, b.top + pad)
		l.draw(c)
		c.restore()
	}

	/** A small picture symbol in a corner: this object holds pictures. */
	private fun picBadge(c: Canvas, x: Float, y: Float, col: Int) {
		val r = RectF(x - 9f, y - 5f, x + 3f, y + 4f)
		val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
		val s = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f; color = col }
		c.drawRoundRect(r, 1.5f, 1.5f, bg)
		c.drawRoundRect(r, 1.5f, 1.5f, s)
		val m = Path()
		m.moveTo(r.left + 1.5f, r.bottom - 1.5f); m.lineTo(r.left + 4.5f, r.top + 4f); m.lineTo(r.left + 7f, r.bottom - 3f)
		m.lineTo(r.left + 8.5f, r.bottom - 4.5f); m.lineTo(r.right - 1.5f, r.bottom - 1.5f)
		c.drawPath(m, s)
		c.drawCircle(r.right - 3f, r.top + 2.6f, 0.9f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col })
	}

	/** Renders [o] to a transparent picture; returns it with the page area it covers. */
	fun render(o: Obj, picture: Bitmap? = null, maxPx: Float = 1600f): Pair<Bitmap, RectF> {
		val r = bounds(o)
		val k = minOf(4f, maxPx / maxOf(r.width(), r.height()))
		val bm = Bitmap.createBitmap(maxOf(1, Math.ceil((r.width() * k).toDouble()).toInt()), maxOf(1, Math.ceil((r.height() * k).toDouble()).toInt()), Bitmap.Config.ARGB_8888)
		val c = Canvas(bm)
		c.scale(k, k)
		c.translate(-r.left, -r.top)
		draw(c, o, picture)
		return Pair(bm, r)
	}

	fun png(bm: Bitmap): ByteArray = ByteArrayOutputStream().also { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

	/* ---------- pictures ---------- */

	/** A picture prepared for saving in the PDF: at most [max] pixels on its long side, JPEG. */
	fun jpeg(bm: Bitmap, max: Int = 1600): ByteArray {
		val s = minOf(1f, max.toFloat() / maxOf(bm.width, bm.height))
		val b = if (s < 1f) Bitmap.createScaledBitmap(bm, maxOf(1, (bm.width * s).toInt()), maxOf(1, (bm.height * s).toInt()), true) else bm
		// JPEG has no transparency: put the picture on white.
		val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
		Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
		val out = ByteArrayOutputStream()
		flat.compress(Bitmap.CompressFormat.JPEG, 86, out)
		if (b !== bm) b.recycle()
		flat.recycle()
		return out.toByteArray()
	}

	/** Reads a picture from any content address (gallery, clipboard, camera), turned upright and not too large. */
	fun load(ctx: Context, uri: Uri, max: Int = 2400): Bitmap? = try {
		val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
		var sample = 1
		while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
		val bm = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
		if (bm == null) null else {
			var deg = 0
			if (android.os.Build.VERSION.SDK_INT >= 24) try {
				ctx.contentResolver.openInputStream(uri)?.use {
					val ex = android.media.ExifInterface(it)
					deg = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
				}
			} catch (_: Throwable) { }
			if (deg == 0) bm else Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
		}
	} catch (_: Throwable) { null }

	fun decode(bytes: ByteArray, max: Int = 0): Bitmap? = try {
		if (max <= 0) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else {
			val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
			var sample = 1
			while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
		}
	} catch (_: Throwable) { null }
}

/** The last 20 captures, kept in the app's own storage, to put into any note in any PDF. */
object Clips {
	private const val MAX = 20

	private fun dir(ctx: Context) = java.io.File(ctx.filesDir, "clips").apply { mkdirs() }

	fun list(ctx: Context): List<java.io.File> =
		(dir(ctx).listFiles() ?: emptyArray()).filter { it.name.endsWith(".jpg") }.sortedByDescending { it.lastModified() }

	fun add(ctx: Context, bm: Bitmap) {
		try {
			val f = java.io.File(dir(ctx), "clip-" + System.currentTimeMillis() + ".jpg")
			java.io.FileOutputStream(f).use { it.write(Art.jpeg(bm, 1800)) }
			for (old in list(ctx).drop(MAX)) old.delete()
		} catch (_: Throwable) { }
	}

	fun load(f: java.io.File, max: Int = 2400): Bitmap? = try { Art.decode(f.readBytes(), max) } catch (_: Throwable) { null }
}
