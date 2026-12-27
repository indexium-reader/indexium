package com.indexium.linux.core

/** Every character on a page with its box (8 numbers per character, in page points). */
class TextPage(val page: Int, val cps: IntArray, val quads: FloatArray, val line: IntArray, val block: IntArray) {
	val size: Int get() = cps.size

	fun cx(i: Int) = (quads[i * 8] + quads[i * 8 + 2] + quads[i * 8 + 4] + quads[i * 8 + 6]) / 4f
	fun cy(i: Int) = (quads[i * 8 + 1] + quads[i * 8 + 3] + quads[i * 8 + 5] + quads[i * 8 + 7]) / 4f

	/** Text from character a to b (inclusive). Lines of one paragraph are joined with a space. */
	fun text(a: Int, b: Int): String {
		val sb = StringBuilder()
		for (i in maxOf(0, a)..minOf(size - 1, b)) {
			if (i > a && line[i] != line[i - 1]) {
				val last = if (sb.isEmpty()) ' ' else sb[sb.length - 1]
				if (block[i] != block[i - 1]) sb.append('\n')
				else if (last == '-' ) sb.setLength(sb.length - 1)
				else if (last != ' ') sb.append(' ')
			}
			sb.appendCodePoint(cps[i])
		}
		return sb.toString()
	}

	/** One quad per line piece for characters a..b, for a highlight. */
	fun lineQuads(a: Int, b: Int): List<FloatArray> {
		val out = ArrayList<FloatArray>()
		var i = maxOf(0, a)
		val end = minOf(size - 1, b)
		while (i <= end) {
			var j = i
			while (j + 1 <= end && line[j + 1] == line[i]) j++
			// Leave out spaces at the ends of the piece.
			var s = i
			var e = j
			while (s < e && Character.isWhitespace(cps[s])) s++
			while (e > s && Character.isWhitespace(cps[e])) e--
			val q = FloatArray(8)
			q[0] = quads[s * 8]; q[1] = quads[s * 8 + 1]
			q[2] = quads[e * 8 + 2]; q[3] = quads[e * 8 + 3]
			q[4] = quads[s * 8 + 4]; q[5] = quads[s * 8 + 5]
			q[6] = quads[e * 8 + 6]; q[7] = quads[e * 8 + 7]
			if (!(s == e && Character.isWhitespace(cps[s]))) out.add(q)
			i = j + 1
		}
		return out
	}
}

