package com.indexium.linux.core

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Arc2D
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.text.AttributedString
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Draws Indexium's objects, in page points: text boxes, typewriter text, stamps, pictures and note icons. */
object Art {
	const val INK = 0xFF1C1B19.toInt()
	const val PAD = 4f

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

	private val FRC = FontRenderContext(null, true, true)

	/** The hand-written look: the first of these the system has. */
	private val casual: String by lazy {
		val have = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
		listOf("Comic Neue", "Comic Sans MS", "Comic Relief", "Patrick Hand").firstOrNull { it in have } ?: Font.SANS_SERIF
	}

	private fun font(family: Int, bold: Boolean, italic: Boolean, size: Float): Font {
		val name = when (family) { 1 -> casual; 2 -> Font.SERIF; else -> Font.SANS_SERIF }
		return Font(name, (if (bold) Font.BOLD else 0) or (if (italic) Font.ITALIC else 0), 1).deriveFont(size)
	}

	/** Text broken into lines. */
	private class Lines(val rows: List<Pair<TextLayout, Float>>, val height: Float, val widest: Float)

	private fun layout(text: String, st: TextStyle, width: Float): Lines {
		val rows = ArrayList<Pair<TextLayout, Float>>()
		var y = 0f
		var widest = 0f
		var start = 0
		fun row(l: TextLayout) {
			rows.add(l to y + l.ascent)
			y += (l.ascent + l.descent + l.leading) * 1.15f
			widest = maxOf(widest, l.advance)
		}
		for (par in text.split('\n')) {
			if (par.isEmpty()) {
				val v = st.at(start)
				row(TextLayout(" ", font(st.font, v[1] == 1, v[2] == 1, v[3].toFloat()), FRC))
			} else {
				val s = AttributedString(par)
				var a = 0
				while (a < par.length) {
					val v = st.at(start + a)
					var b = a + 1
					while (b < par.length && st.at(start + b).contentEquals(v)) b++
					s.addAttribute(TextAttribute.FONT, font(st.font, v[1] == 1, v[2] == 1, v[3].toFloat()), a, b)
					s.addAttribute(TextAttribute.FOREGROUND, Color(v[0], true), a, b)
					a = b
				}
				val m = LineBreakMeasurer(s.iterator, FRC)
				while (m.position < par.length) row(m.nextLayout(maxOf(10f, width)))
			}
			start += par.length + 1
		}
		return Lines(rows, y, widest)
	}

	/** The space between the edge of a box and its text. */
	fun pad(o: Obj) = when {
		o.kind == Obj.TYPEWRITER -> 1f
		o.kind == Obj.TEXTBOX && o.design == COMIC -> PAD + 3f
		o.kind == Obj.TEXTBOX && o.design == EXCERPT -> PAD + 3.5f
		else -> PAD
	}

	/** Width from the text (between [minW] and [maxW]), then the height. */
	fun autoSize(o: Obj, minW: Float, maxW: Float) {
		val natural = layout(o.text.ifEmpty { "  " }, o.style, 1e6f).widest + 2 * pad(o) + 2f
		o.box.right = o.box.left + natural.coerceIn(minW, maxOf(minW, maxW))
		fit(o)
	}

	private fun stampFont(h: Float) = font(0, bold = true, italic = false, size = h * 0.58f)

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
				var w = width(o.label, stampFont(h)) + h * (if (o.design == 2) 0.9f else 0.67f)
				if (o.design == 2) w = maxOf(w, h)
				o.box.right = o.box.left + w
				o.box.bottom = o.box.top + h
			}
		}
	}

	private fun width(s: String, f: Font) = f.getStringBounds(s, FRC).width.toFloat()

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

	/** The arrow from [host] to its target, as points: start, bend(s), target. Curves are cut into short lines. */
	fun arrowPoints(host: RectF, a: ArrowVal): List<FloatArray> {
		val t = pushOutside(host, a.tx, a.ty, 10f)
		val e = if (a.mode == 0 || a.ex.isNaN()) {
			val s = edgePoint(host, t[0], t[1])
			floatArrayOf((s[0] + t[0]) / 2f, (s[1] + t[1]) / 2f)
		} else pushOutside(host, a.ex, a.ey, 22f)
		val s = if (a.mode == 0) edgePoint(host, t[0], t[1]) else edgePoint(host, e[0], e[1])
		return when (a.mode) {
			0 -> listOf(s, t)
			1 -> listOf(s, e, t)
			else -> (0..12).map { i ->
				val u = i / 12f
				val v = 1f - u
				floatArrayOf(v * v * s[0] + 2 * v * u * e[0] + u * u * t[0], v * v * s[1] + 2 * v * u * e[1] + u * u * t[1])
			}
		}
	}

	private fun drawArrow(g: Graphics2D, o: Obj) {
		if (!o.hasArrow) return
		val pts = arrowPoints(o.box, ArrowVal(o.arrowMode, o.tipX, o.tipY, o.elbowX, o.elbowY))
		val p = Path2D.Float()
		p.moveTo(pts[0][0], pts[0][1])
		for (q in pts.drop(1)) p.lineTo(q[0], q[1])
		g.color = Color(o.color, true)
		g.stroke = BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
		g.draw(p)
		g.fill(arrowHead(pts))
	}

	/** The filled head at the end of an arrow's [pts]. */
	private fun arrowHead(pts: List<FloatArray>): Path2D {
		val t = pts.last()
		val f = pts[pts.size - 2]
		val ang = atan2((t[1] - f[1]).toDouble(), (t[0] - f[0]).toDouble())
		return Path2D.Double().apply {
			moveTo(t[0].toDouble(), t[1].toDouble())
			lineTo(t[0] - 7 * cos(ang + 0.46), t[1] - 7 * sin(ang + 0.46))
			lineTo(t[0] - 7 * cos(ang - 0.46), t[1] - 7 * sin(ang - 0.46))
			closePath()
		}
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

	private fun round(r: RectF, arc: Float) = RoundRectangle2D.Float(r.left, r.top, r.width(), r.height(), arc * 2, arc * 2)
	private fun rect(r: RectF) = Rectangle2D.Float(r.left, r.top, r.width(), r.height())
	private fun line(w: Float) = BasicStroke(w, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

	/** Draws [o] on a canvas whose units are page points. [picture] is used for PICTURE objects. */
	private fun draw(g: Graphics2D, o: Obj, picture: BufferedImage?) {
		val b = o.box
		val colour = Color(o.color, true)
		when (o.kind) {
			Obj.TEXTBOX -> {
				drawArrow(g, o)
				when (o.design) {
					EXCERPT -> {
						// A piece taken from a PDF: a soft tint and a bar down its left side, no frame.
						g.color = Color(o.color and 0x00FFFFFF or 0x12000000, true)
						g.fill(round(b, 4f))
						g.color = Color(o.color or 0xFF000000.toInt(), true)
						g.fill(round(RectF(b.left + 1f, b.top + 3f, b.left + 3f, b.bottom - 3f), 1f))
					}
					COMIC -> {
						// Speech bubble: rounded body with a small tail at the bottom left.
						val body = RectF(b.left, b.top, b.right, b.bottom - 5f)
						val shape = Area(round(body, minOf(9f, body.height() / 2f)))
						shape.add(Area(Path2D.Float().apply {
							moveTo(b.left + 9f, body.bottom - 1f); lineTo(b.left + 6f, b.bottom); lineTo(b.left + 18f, body.bottom - 1f); closePath()
						}))
						g.color = Color.WHITE; g.fill(shape)
						g.color = colour; g.stroke = line(1.2f); g.draw(shape)
					}
					PLAIN_SRC -> { }
					else -> {
						if (o.solid) { g.color = Color.WHITE; g.fill(rect(b)) }
						g.color = colour; g.stroke = line(0.9f); g.draw(rect(b))
					}
				}
				drawText(g, o.text, o.style, b, pad(o))
				drawBackChip(g, o)
				if (o.pics > 0) picBadge(g, b.right, b.top, colour)
			}
			Obj.TYPEWRITER -> {
				if (o.solid) { g.color = Color.WHITE; g.fill(rect(b)) }
				drawText(g, o.text, o.style, b, 1f)
			}
			Obj.STAMP -> {
				// Design: 0 box, 1 text only, 2 round. Everything scales with the box height.
				val h = b.height()
				val w = maxOf(1.1f, h * 0.067f)
				val inner = RectF(b).apply { inset(w / 2f, w / 2f) }
				val shape = if (o.design == 2) Ellipse2D.Float(inner.left, inner.top, inner.width(), inner.height()) else round(inner, h * 0.17f)
				if (o.solid) { g.color = Color.WHITE; g.fill(shape) }
				g.color = colour
				g.stroke = line(w)
				if (o.design != 1) g.draw(shape)
				g.font = stampFont(h)
				g.drawString(o.label, b.centerX() - width(o.label, g.font) / 2f, b.centerY() + h * 0.2f)
			}
			Obj.PICTURE -> {
				// Pictures with a plain source line keep it in a strip under the image.
				val img = if (isPlainSource(o)) RectF(b.left, b.top, b.right, b.bottom - CHIP_H - 2f) else b
				if (picture != null) {
					val at = AffineTransform.getTranslateInstance(img.left.toDouble(), img.top.toDouble())
					at.scale(img.width().toDouble() / picture.width, img.height().toDouble() / picture.height)
					g.drawImage(picture, at, null)
				}
				g.color = Color(0x55000000, true); g.stroke = line(0.6f)
				g.draw(rect(img))
				drawBackChip(g, o)
			}
		}
	}

	private fun chipFont() = font(0, bold = true, italic = false, size = 6.2f)

	/** The small "Book, p.42" label of a piece in a notebook (its [Obj.label]): where it is drawn and clicked. */
	fun chipRect(o: Obj): RectF? {
		if (o.label.isEmpty() || !(o.kind == Obj.TEXTBOX || o.kind == Obj.PICTURE)) return null
		val w = width(o.label, chipFont()) + 6f
		// Plain text lines right-align their source under the text; pills sit at the left.
		val x = if (isPlainSource(o) && o.kind == Obj.TEXTBOX) (o.box.right - pad(o) - w).coerceAtLeast(o.box.left + pad(o))
			else o.box.left + (if (o.kind == Obj.PICTURE) 3f else pad(o))
		val y = o.box.bottom - CHIP_H - (if (o.kind == Obj.PICTURE && !isPlainSource(o)) 3f else 2f)
		return RectF(x, y, minOf(o.box.right - 2f, x + w), y + CHIP_H)
	}

	private fun drawBackChip(g: Graphics2D, o: Obj) {
		val r = chipRect(o) ?: return
		g.font = chipFont()
		var label = o.label
		if (width(label, g.font) > r.width() - 6f) {
			while (label.isNotEmpty() && width("$label…", g.font) > r.width() - 6f) label = label.dropLast(1)
			label += "…"
		}
		if (isPlainSource(o)) g.color = Color(0x6B6862)
		else {
			g.color = Color.WHITE; g.fill(round(r, CHIP_H / 2f))
			g.color = Color(o.color and 0x00FFFFFF or 0x99000000.toInt(), true); g.stroke = line(0.5f); g.draw(round(r, CHIP_H / 2f))
			g.color = Color(o.color or 0xFF000000.toInt(), true)
		}
		g.drawString(label, r.left + 3f, r.centerY() + 2.2f)
	}

	private fun drawText(g: Graphics2D, text: String, st: TextStyle, b: RectF, pad: Float) {
		g.color = Color(st.color, true)
		for ((l, y) in layout(text, st, b.width() - 2 * pad).rows) l.draw(g, b.left + pad, b.top + pad + y)
	}

	/** A small picture symbol in a corner: this object holds pictures. */
	private fun picBadge(g: Graphics2D, x: Float, y: Float, c: Color) {
		val r = RectF(x - 9f, y - 5f, x + 3f, y + 4f)
		g.color = Color.WHITE; g.fill(round(r, 1.5f))
		g.color = c; g.stroke = line(0.8f); g.draw(round(r, 1.5f))
		g.draw(Path2D.Float().apply {
			moveTo(r.left + 1.5f, r.bottom - 1.5f); lineTo(r.left + 4.5f, r.top + 4f); lineTo(r.left + 7f, r.bottom - 3f)
			lineTo(r.left + 8.5f, r.bottom - 4.5f); lineTo(r.right - 1.5f, r.bottom - 1.5f)
		})
		g.fill(Ellipse2D.Float(r.right - 3.9f, r.top + 1.7f, 1.8f, 1.8f))
	}

	private fun canvas(w: Int, h: Int, body: (Graphics2D) -> Unit): BufferedImage {
		val bm = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val g = bm.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
		g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
		g.composite = AlphaComposite.SrcOver
		try { body(g) } finally { g.dispose() }
		return bm
	}

	/** Draws [o] as a transparent picture; returns it with the page area it covers. */
	fun render(o: Obj, picture: BufferedImage? = null, maxPx: Float = 1600f): Pair<BufferedImage, RectF> {
		val r = bounds(o)
		val k = minOf(4f, maxPx / maxOf(r.width(), r.height()))
		val bm = canvas(maxOf(1, ceil(r.width() * k).toInt()), maxOf(1, ceil(r.height() * k).toInt())) { g ->
			g.scale(k.toDouble(), k.toDouble())
			g.translate(-r.left.toDouble(), -r.top.toDouble())
			draw(g, o, picture)
		}
		return bm to r
	}

	/* ---------- note icons ---------- */

	private val ICONS = mapOf(
		"Comment" to "M4,5 h16 v10 h-9 l-4,4 v-4 h-3 z",
		"Key" to "M8,15 m-4,0 a4,4 0 1,0 8,0 a4,4 0 1,0 -8,0 M11,12 l8,-8 M16,7 l2,2 M14,9 l2,2",
		"Help" to "M12,12 m-9,0 a9,9 0 1,0 18,0 a9,9 0 1,0 -18,0 M9.5,9.5 a2.5,2.5 0 1,1 3.5,2.3 c-0.7,0.4 -1,0.9 -1,1.7 M12,17 v0.01",
		"Paragraph" to "M10,4 v16 M15,4 v16 M17,4 h-7.5 a4,4 0 0,0 0,8 h0.5",
		"Insert" to "M5,18 l7,-12 l7,12 M12,6 v0",
		"Note" to "M5,4 h14 v11 l-5,5 h-9 z M14,20 v-5 h5 M8.5,9 h7 M8.5,12.5 h4",
	)

	/** A sticky note's icon, [size] points wide. */
	fun noteIcon(icon: String, rgb: Int, size: Float): BufferedImage {
		val px = minOf(192, (size * 4).toInt())
		val k = px / size
		return canvas(px, px) { g ->
			val box = RectF(0.5f * k, 0.5f * k, px - 0.5f * k, px - 0.5f * k)
			g.color = Color(rgb); g.fill(round(box, size * 0.15f * k))
			g.color = Color(0x66000000, true); g.stroke = line(0.8f * k); g.draw(round(box, size * 0.15f * k))
			val m = px * 0.14
			g.translate(m, m)
			g.scale((px - 2 * m) / 24, (px - 2 * m) / 24)
			g.color = if (Rgb.isDark(rgb)) Color.WHITE else Color(INK)
			g.stroke = line(1.75f)
			g.draw(path(ICONS[icon] ?: ICONS[if (icon == "NewParagraph") "Paragraph" else "Note"]!!))
		}
	}

	/** The parts of SVG path syntax the icons use: M, m, l, h, v, c, a and z. */
	private fun path(d: String): Path2D {
		val p = Path2D.Double()
		var x = 0.0
		var y = 0.0
		for (part in Regex("([A-Za-z])([^A-Za-z]*)").findAll(d)) {
			val n = Regex("-?[0-9]*\\.?[0-9]+").findAll(part.groupValues[2]).map { it.value.toDouble() }.toList()
			when (part.groupValues[1]) {
				"M" -> { x = n[0]; y = n[1]; p.moveTo(x, y) }
				"m" -> { x += n[0]; y += n[1]; p.moveTo(x, y) }
				"l" -> { x += n[0]; y += n[1]; p.lineTo(x, y) }
				"h" -> { x += n[0]; p.lineTo(x, y) }
				"v" -> { y += n[0]; p.lineTo(x, y) }
				"c" -> { p.curveTo(x + n[0], y + n[1], x + n[2], y + n[3], x + n[4], y + n[5]); x += n[4]; y += n[5] }
				"a" -> {
					// A circle of radius r through both ends; the two flags choose which of the four arcs.
					val r = n[0]
					val ex = x + n[5]
					val ey = y + n[6]
					val half = Math.hypot(n[5], n[6]) / 2
					val off = Math.sqrt(maxOf(0.0, r * r - half * half)) * if (n[3] == n[4]) -1 else 1
					val cx = (x + ex) / 2 - off * (ey - y) / (2 * half)
					val cy = (y + ey) / 2 + off * (ex - x) / (2 * half)
					val from = Math.toDegrees(atan2(cy - y, x - cx))
					var sweep = Math.toDegrees(atan2(cy - ey, ex - cx)) - from
					if (n[4] == 1.0) { while (sweep >= 0) sweep -= 360 } else { while (sweep <= 0) sweep += 360 }
					p.append(Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, from, sweep, Arc2D.OPEN), true)
					x = ex; y = ey
				}
				"z" -> p.closePath()
			}
		}
		return p
	}
}
