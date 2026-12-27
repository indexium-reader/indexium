package com.indexium.linux.core

/** A changeable rectangle, with the calls the Android code uses. */
class RectF(@JvmField var left: Float = 0f, @JvmField var top: Float = 0f, @JvmField var right: Float = 0f, @JvmField var bottom: Float = 0f) {
	constructor(r: RectF) : this(r.left, r.top, r.right, r.bottom)

	fun width() = right - left
	fun height() = bottom - top
	fun centerX() = (left + right) / 2f
	fun centerY() = (top + bottom) / 2f
	fun offset(dx: Float, dy: Float) { left += dx; right += dx; top += dy; bottom += dy }
	fun inset(dx: Float, dy: Float) { left += dx; right -= dx; top += dy; bottom -= dy }
	fun contains(x: Float, y: Float) = left < right && top < bottom && x >= left && x < right && y >= top && y < bottom
	fun union(x: Float, y: Float) = union(x, y, x, y)
	fun union(l: Float, t: Float, r: Float, b: Float) {
		left = minOf(left, l); top = minOf(top, t); right = maxOf(right, r); bottom = maxOf(bottom, b)
	}
	fun union(r: RectF) = union(r.left, r.top, r.right, r.bottom)
	override fun equals(other: Any?) = other is RectF && left == other.left && top == other.top && right == other.right && bottom == other.bottom
	override fun hashCode() = arrayOf(left, top, right, bottom).contentHashCode()
	override fun toString() = "RectF($left, $top, $right, $bottom)"

	companion object {
		/** Holds nothing; grows with [union]. */
		fun empty() = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
	}
}

/** ARGB colours as ints. */
object Rgb {
	const val BLACK = 0xFF000000.toInt()
	const val WHITE = 0xFFFFFFFF.toInt()
	const val YELLOW = 0xFFFFFF00.toInt()

	fun alpha(c: Int) = c ushr 24
	fun red(c: Int) = c shr 16 and 255
	fun green(c: Int) = c shr 8 and 255
	fun blue(c: Int) = c and 255
	fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
	fun rgb(r: Int, g: Int, b: Int) = argb(255, r, g, b)
	fun floats(c: Int) = floatArrayOf(red(c) / 255f, green(c) / 255f, blue(c) / 255f)
	/** Text on this colour should be white. */
	fun isDark(c: Int) = (red(c) * 299 + green(c) * 587 + blue(c) * 114) / 1000 < 140
}
