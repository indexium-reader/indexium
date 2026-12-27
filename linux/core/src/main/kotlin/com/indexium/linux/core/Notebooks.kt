package com.indexium.linux.core

import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.Rect
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Notebooks are ordinary PDFs in one folder, so every tool works in them and they open in any PDF
 * app. The paper is drawn into each page, the same way as in the Android app.
 */
object Notebooks {
	const val W = 595f
	const val H = 842f
	val PAPERS = listOf("Plain", "Lined", "Dotted", "Squared")

	fun safe(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_").trim().trim('.').take(100).ifBlank { "Notebook" }

	/** All notebooks in [folder] and the folders inside it, by name. */
	fun list(folder: File): List<File> = folder.walkTopDown().maxDepth(3)
		.onEnter { it == folder || !it.name.startsWith(".") }
		.filter { it.isFile && !it.name.startsWith(".") && it.name.endsWith(".pdf", true) && it.length() > 0 }
		.sortedBy { it.name.lowercase() }.toList()

	/** A name in [folder] that is not taken yet. */
	fun freeName(folder: File, title: String): File {
		val name = safe(prettyName(title))
		return generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) "$name.pdf" else "$name $it.pdf") }.first { !it.exists() }
	}

	/** Makes a new notebook with one page. */
	fun create(folder: File, title: String, paper: Int): File {
		val out = freeName(folder, title)
		val doc = PDFDocument()
		try {
			doc.insertPage(-1, newPage(doc, paper, W, H))
			PageOps.writeSafely(out) { doc.save(it.path, "compress") }
		} finally { doc.destroy() }
		return out
	}

	fun rename(f: File, title: String): File {
		val name = safe(prettyName(title)) + ".pdf"
		if (name == f.name) return f
		val to = File(f.parentFile, name)
		if (to.exists() || !f.renameTo(to)) throw IOException(if (to.exists()) "There is already a notebook with that name" else "The notebook could not be renamed")
		return to
	}

	internal fun newPage(doc: PDFDocument, paper: Int, w: Float, h: Float): PDFObject =
		doc.addPage(Rect(0f, 0f, w, h), 0, doc.newDictionary(), paper(paper, w, h))

	private fun f(x: Float) = String.format(Locale.US, "%.2f", x)

	/** Soft paper lines, in PDF points from the bottom left. */
	private fun paper(kind: Int, w: Float, h: Float): String {
		fun down(from: Float, to: Float, step: Float) = generateSequence(from) { it - step }.takeWhile { it > to }
		fun right(from: Float, to: Float, step: Float) = generateSequence(from) { it + step }.takeWhile { it <= to }
		return when (kind) {
			// A wider band at the top leaves room for a title.
			1 -> down(h - 84f, 40f, 24f).joinToString("", "q 0.80 0.85 0.89 RG 0.45 w\n", "Q\n") { y -> "36 ${f(y)} m ${f(w - 36f)} ${f(y)} l S\n" }
			2 -> down(h - 36f, 30f, 18f).joinToString("", "q 0.70 0.74 0.78 rg\n", "f Q\n") { y ->
				right(36f, w - 30f, 18f).joinToString("") { x -> "${f(x - 0.55f)} ${f(y - 0.55f)} 1.1 1.1 re\n" }
			}
			3 -> "q 0.86 0.89 0.92 RG 0.35 w\n" +
				right(36f, w - 35.9f, 18f).joinToString("") { x -> "${f(x)} 36 m ${f(x)} ${f(h - 36f)} l\n" } +
				right(36f, h - 35.9f, 18f).joinToString("") { y -> "36 ${f(y)} m ${f(w - 36f)} ${f(y)} l\n" } + "S Q\n"
			else -> ""
		}
	}
}
