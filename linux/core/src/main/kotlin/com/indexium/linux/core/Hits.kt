package com.indexium.linux.core

import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFWidget
import kotlin.math.hypot

/** What is under the pointer. All positions are in page points; [slop] is how far off a click may be. */
object Hits {
	/** The character nearest to a point, or -1 when none is within [maxDist]. Other lines count as further away. */
	fun charAt(t: TextPage, x: Float, y: Float, maxDist: Float = Float.MAX_VALUE): Int {
		var best = -1
		var bestD = Float.MAX_VALUE
		for (i in 0 until t.size) {
			val o = i * 8
			val l = minOf(t.quads[o], t.quads[o + 4]); val r = maxOf(t.quads[o + 2], t.quads[o + 6])
			val top = minOf(t.quads[o + 1], t.quads[o + 3]); val b = maxOf(t.quads[o + 5], t.quads[o + 7])
			val dx = if (x < l) l - x else if (x > r) x - r else 0f
			val dy = if (y < top) top - y else if (y > b) y - b else 0f
			val d = dx + dy * 2.5f
			if (d < bestD) { bestD = d; best = i; if (d == 0f) break }
		}
		return if (bestD <= maxDist) best else -1
	}

	private fun isWordChar(cp: Int): Boolean {
		if (Character.isLetterOrDigit(cp)) return true
		val t = Character.getType(cp)
		return t == Character.NON_SPACING_MARK.toInt() || t == Character.COMBINING_SPACING_MARK.toInt() ||
			t == Character.ENCLOSING_MARK.toInt() || cp == 0x200C || cp == 0x200D || cp == '\''.code || cp == 0x2019
	}

	/** The word around character [i]. */
	fun wordAt(t: TextPage, i: Int): IntRange {
		var a = i
		var b = i
		if (isWordChar(t.cps[i])) {
			while (a > 0 && t.line[a - 1] == t.line[i] && isWordChar(t.cps[a - 1])) a--
			while (b < t.size - 1 && t.line[b + 1] == t.line[i] && isWordChar(t.cps[b + 1])) b++
		}
		return a..b
	}

	/** The line around character [i]. */
	fun lineAt(t: TextPage, i: Int): IntRange {
		var a = i
		var b = i
		while (a > 0 && t.line[a - 1] == t.line[i]) a--
		while (b < t.size - 1 && t.line[b + 1] == t.line[i]) b++
		return a..b
	}

	/** The words under a highlight or underline. */
	fun textUnder(t: TextPage, quads: List<FloatArray>): String {
		val under = (0 until t.size).filter { i -> quads.any { inQuad(it, t.cx(i), t.cy(i), 0f) } }
		return if (under.isEmpty()) "" else t.text(under.first(), under.last()).trim()
	}

	private fun inQuad(q: FloatArray, x: Float, y: Float, slop: Float) =
		x in minOf(q[0], q[4]) - slop..maxOf(q[2], q[6]) + slop && y in minOf(q[1], q[3]) - slop..maxOf(q[5], q[7]) + slop

	fun arrowOf(a: Annot): ArrowVal? {
		val o = a.obj ?: return a.arrow
		return if (o.hasArrow) ArrowVal(o.arrowMode, o.tipX, o.tipY, o.elbowX, o.elbowY, o.arrowAnchored) else null
	}

	/** The box of a note without its arrow. */
	fun box(a: Annot): RectF = a.obj?.box ?: a.rect

	/** The note under a point: objects first, then marked text, arrows, pen strokes and shapes; the newest on top. */
	fun annotAt(list: List<Annot>, x: Float, y: Float, slop: Float): Annot? {
		val shown = list.asReversed().filter { !it.hidden && !it.isReply }
		fun near(r: RectF, by: Float) = x >= r.left - by && x <= r.right + by && y >= r.top - by && y <= r.bottom + by
		return shown.firstOrNull { (it.isObj || it.isNote || it.isAttachment) && near(box(it), slop) }
			?: shown.firstOrNull { a -> a.isMarkup && a.quads.any { inQuad(it, x, y, slop) } }
			?: shown.firstOrNull { a -> arrowOf(a)?.let { ar -> onLine(Art.arrowPoints(box(a), ar), x, y, slop * 1.5f) } == true }
			?: shown.firstOrNull { a ->
				val l = a.line
				when {
					a.isInk -> a.ink.any { onStroke(it, x, y, slop * 1.5f) }
					l != null -> segment(x, y, l[0], l[1], l[2], l[3]) <= slop * 1.5f
					a.type == PDFAnnotation.TYPE_SQUARE || a.type == PDFAnnotation.TYPE_CIRCLE -> near(a.rect, slop) && !near(a.rect, -slop * 2)
					else -> false
				}
			}
	}

	/** The pen strokes and shapes that an eraser of size [radius] touched on its way along [path] (x, y, x, y…). */
	fun rubbed(list: List<Annot>, path: FloatArray, radius: Float): List<Int> = list.filter { a ->
		(a.isInk || a.isShape) && (0 until path.size - 1 step 2).any { annotAt(listOf(a), path[it], path[it + 1], radius) != null }
	}.map { it.id }

	fun widgetAt(list: List<Widget>, x: Float, y: Float): Widget? = list.firstOrNull {
		!it.readOnly && it.rect.contains(x, y) && it.type != PDFWidget.TYPE_SIGNATURE && it.type != PDFWidget.TYPE_BUTTON
	}

	private fun onLine(points: List<FloatArray>, x: Float, y: Float, d: Float) =
		points.zipWithNext().any { (a, b) -> segment(x, y, a[0], a[1], b[0], b[1]) <= d }

	private fun onStroke(s: FloatArray, x: Float, y: Float, d: Float): Boolean {
		if (s.size == 2) return hypot(x - s[0], y - s[1]) <= d
		return (0..s.size - 4 step 2).any { segment(x, y, s[it], s[it + 1], s[it + 2], s[it + 3]) <= d }
	}

	/** Distance from a point to a line segment. */
	private fun segment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
		val dx = bx - ax
		val dy = by - ay
		val l2 = dx * dx + dy * dy
		val t = if (l2 == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0f, 1f)
		return hypot(px - ax - t * dx, py - ay - t * dy)
	}
}
