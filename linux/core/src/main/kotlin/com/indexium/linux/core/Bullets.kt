package com.indexium.linux.core

/** Bullet points in plain text: a line that begins with "• ", with two spaces before it for each step inwards, as in Indexium for Android. */
object Bullets {
	private val MARK = Regex("^ *• ")
	private val TYPED = Regex("^ *[-*] $")

	/** At [at], [remove] letters go and [add] comes in their place. */
	class Change(val at: Int, val remove: Int, val add: String)

	private fun lineStart(text: String, at: Int) = if (at <= 0) 0 else text.lastIndexOf('\n', at - 1) + 1
	private fun line(text: String, start: Int) = text.substring(start, text.indexOf('\n', start).let { if (it < 0) text.length else it })

	/** Where the lines between [from] and [to] begin, the last one first, so that changing one does not move those still to come. */
	private fun lines(text: String, from: Int, to: Int): List<Int> {
		val all = ArrayList<Int>()
		var at = lineStart(text, to)
		val first = lineStart(text, from)
		while (true) { all.add(at); if (at <= first) return all; at = lineStart(text, at - 1) }
	}

	fun on(text: String, at: Int) = MARK.containsMatchIn(line(text, lineStart(text, at)))

	/** Makes the lines bullets, or plain again when they all are. */
	fun toggle(text: String, from: Int, to: Int): List<Change> {
		val lines = lines(text, from, to).let { l -> if (l.size > 1) l.filter { line(text, it).isNotBlank() } else l }
		val plain = lines.filter { MARK.find(line(text, it)) == null }
		return if (plain.isNotEmpty()) plain.map { Change(it, 0, "• ") } else lines.map { Change(it, MARK.find(line(text, it))!!.value.length, "") }
	}

	/** Moves the bullets one step in, or out. */
	fun indent(text: String, from: Int, to: Int, inward: Boolean): List<Change> = lines(text, from, to).filter { MARK.containsMatchIn(line(text, it)) }.mapNotNull { at ->
		if (inward) Change(at, 0, "  ") else line(text, at).takeWhile { it == ' ' }.length.coerceAtMost(2).takeIf { it > 0 }?.let { Change(at, it, "") }
	}

	/**
	 * What follows after one letter was typed into [old], with the caret now at [caret] of [new]: Enter begins the next bullet,
	 * or ends the list on an empty one; "- " at the start of a line becomes a bullet.
	 */
	fun typed(old: String, new: String, caret: Int): Change? {
		val i = caret - 1
		if (new.length != old.length + 1 || i !in new.indices || (new[i] != '\n' && new[i] != ' ') || new.removeRange(i, caret) != old) return null
		val start = lineStart(new, i)
		val before = new.substring(start, i)
		if (new[i] == ' ') return if (TYPED.matches("$before ")) Change(i - 1, 1, "•") else null
		val mark = MARK.find(before)?.value ?: return null
		return if (before.length == mark.length) Change(start, i + 1 - start, "") else Change(caret, 0, mark)
	}
}
