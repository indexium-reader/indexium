package com.indexium.linux.core

/**
 * Where each page sits. Pages run down in rows of one or two. Positions are in screen pixels at
 * [zoom] (pixels per point); [gap] is the space around pages and does not grow with the zoom.
 */
class PageLayout(
	private val widths: FloatArray, private val heights: FloatArray, val zoom: Float, private val gap: Float,
	val twoPages: Boolean = false,
) {
	val count = widths.size
	/** In rows of two the first page is alone, like the cover of a book, so facing pages match the printed ones. */
	val rows = if (!twoPages) count else if (count == 0) 0 else 1 + count / 2
	private val tops = FloatArray(rows)
	val contentWidth: Float
	val contentHeight: Float

	init {
		var y = gap
		var w = 0f
		for (r in 0 until rows) {
			tops[r] = y
			y += pagesIn(r).maxOf { heights[it] } * zoom + gap
			w = maxOf(w, rowWidth(r))
		}
		contentWidth = w + 2 * gap
		contentHeight = y
	}

	fun rowOf(i: Int) = if (twoPages) (i + 1) / 2 else i

	fun pagesIn(row: Int): IntRange = when {
		!twoPages -> row..row
		row == 0 -> 0..0
		else -> 2 * row - 1..minOf(2 * row, count - 1)
	}

	/** Facing pages meet in the middle of the row, also when one of them is missing. */
	private fun rowWidth(r: Int): Float {
		if (!twoPages) return width(r)
		val left = if (r == 0) 0f else width(2 * r - 1)
		val right = if (r == 0) width(0) else if (2 * r < count) width(2 * r) else 0f
		return 2 * maxOf(left, right) + SPINE
	}

	fun top(i: Int) = tops[rowOf(i)]
	fun width(i: Int) = widths[i] * zoom
	fun height(i: Int) = heights[i] * zoom

	/** Left edge of page [i] when the rows are centred in [columnWidth]. */
	fun left(i: Int, columnWidth: Float) = when {
		!twoPages -> (columnWidth - width(i)) / 2
		i % 2 == 1 -> columnWidth / 2 - SPINE / 2 - width(i)
		else -> columnWidth / 2 + SPINE / 2
	}

	private fun rowAt(y: Float): Int {
		var lo = 0
		var hi = rows - 1
		while (lo < hi) {
			val mid = (lo + hi + 1) / 2
			if (tops[mid] <= y) lo = mid else hi = mid - 1
		}
		return lo
	}

	/** The (left) page at height [y]; the gap under a row belongs to it. */
	fun pageAt(y: Float): Int = pagesIn(rowAt(y)).first

	/** The page under a point, or null between pages. */
	fun pageUnder(x: Float, y: Float, columnWidth: Float): Int? =
		if (count == 0) null else pagesIn(rowAt(y)).firstOrNull { i ->
			val l = left(i, columnWidth)
			x >= l && x < l + width(i) && y >= top(i) && y < top(i) + height(i)
		}

	fun visible(scrollY: Float, viewHeight: Float): IntRange =
		if (count == 0) IntRange.EMPTY else pagesIn(rowAt(scrollY)).first..pagesIn(rowAt(scrollY + viewHeight)).last

	/** A spot in the document that keeps its meaning when the zoom, layout or page sizes change. */
	data class Anchor(val page: Int, val fraction: Float)

	fun anchorAt(y: Float): Anchor = pageAt(y).let { Anchor(it, (y - top(it)) / height(it)) }
	fun yOf(a: Anchor): Float = a.page.coerceIn(0, count - 1).let { top(it) + a.fraction * height(it) }

	private companion object { const val SPINE = 4f }
}
