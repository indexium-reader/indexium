package com.indexium.linux.core

import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFGraftMap
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.SeekableInputOutputStream
import com.artifex.mupdf.fitz.SeekableStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * An open file for MuPDF's incremental save, which only ever grows.
 *
 * MuPDF cuts the file back to the length it had when it was opened and then writes the newest
 * changes there. From the second save on, that would delete what the earlier ones added. So "cut
 * here" means "go to the end": each save lands after the last one, and MuPDF, which asks for its
 * position, writes the right addresses.
 */
internal class GrowingFile(private val f: RandomAccessFile) : SeekableInputOutputStream {
	override fun read(b: ByteArray) = f.read(b)
	override fun write(b: ByteArray, off: Int, len: Int) = f.write(b, off, len)
	override fun truncate() = f.seek(f.length())
	override fun position() = f.filePointer
	override fun seek(offset: Long, whence: Int): Long {
		f.seek(when (whence) {
			SeekableStream.SEEK_CUR -> f.filePointer + offset
			SeekableStream.SEEK_END -> f.length() + offset
			else -> offset
		})
		return f.filePointer
	}
}

/** Puts [tmp] in the place of [out] in one step, keeping [out]'s permissions. */
internal fun replace(tmp: File, out: File) {
	val perms = try {
		if (out.exists()) Files.getPosixFilePermissions(out.toPath()) else PosixFilePermissions.fromString("rw-r--r--")
	} catch (_: UnsupportedOperationException) { null }
	try { if (perms != null) Files.setPosixFilePermissions(tmp.toPath(), perms) } catch (_: IOException) { }
	try {
		Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
	} catch (_: AtomicMoveNotSupportedException) {
		Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
	}
}

/**
 * Copies pages between PDFs. Sources are only ever read. Every function works on the caller's
 * thread with documents it opens and closes itself, and leaves the target untouched on failure.
 */
object PageOps {
	private val lock = Any()

	private fun <T> read(f: File, body: (PDFDocument) -> T): T {
		val d = Document.openDocument(f.path)
		try {
			val p = d as? PDFDocument ?: throw IOException("${f.name} is not a PDF")
			if (p.needsPassword()) throw IOException("${f.name} needs a password")
			return body(p)
		} finally { d.destroy() }
	}

	fun pageCount(f: File): Int = read(f) { it.countPages() }

	/** Lets [write] fill a file beside [out], checks that it is a PDF, then puts it in place. */
	internal fun writeSafely(out: File, write: (File) -> Unit) {
		val folder = out.absoluteFile.parentFile
		folder.mkdirs()
		val tmp = File.createTempFile("." + out.name.take(32) + "-", ".pdf", folder)
		try {
			write(tmp)
			val d = Document.openDocument(tmp.path)
			try { if (!d.needsPassword() && d.countPages() <= 0) throw IOException("The new PDF has no pages") } finally { d.destroy() }
			RandomAccessFile(tmp, "rw").use { it.fd.sync() }
			replace(tmp, out)
		} finally { tmp.delete() }
	}

	/** Copies [pages] into [to], the first one becoming page [at]. */
	private fun graft(from: PDFDocument, pages: List<Int>, to: PDFDocument, at: Int = to.countPages()) {
		val n = from.countPages()
		if (pages.any { it !in 0 until n }) throw IOException("Those pages are no longer in that PDF (it has $n pages)")
		// One map for all pages, so fonts and pictures they share are copied once.
		val map = to.newPDFGraftMap()
		try {
			for ((k, i) in pages.withIndex()) {
				map.graftPage(at + k, from, i)
				copyNotes(from.findPage(i), to, to.findPage(at + k), map)
			}
		} finally { map.destroy() }
	}

	/** MuPDF copies a page without its notes and links, because those can point at other pages. */
	private fun copyNotes(page: PDFObject, to: PDFDocument, copy: PDFObject, map: PDFGraftMap) {
		val annots = page.get("Annots")
		if (annots == null || !annots.isArray) return
		val made = ArrayList<Triple<Int, PDFObject, PDFObject>>()
		for (k in 0 until annots.size()) {
			val a = annots.get(k)
			// Form fields belong to the whole document, and links inside it would lead nowhere.
			val type = a.get("Subtype")?.takeIf { it.isName }?.asName()
			if (!a.isDictionary || type == null || type == "Widget" || type == "Popup") continue
			if (type == "Link" && a.get("A")?.get("URI")?.isString != true) continue
			val d = to.newDictionary()
			// Going through a dictionary gives its keys.
			for (key in a) {
				val v = a.get(key)
				if (v != null && !v.isNull && key.asName() !in LEAVE) d.put(key, map.graftObject(v))
			}
			d.put("P", copy)
			// Not addObject: it hands back the dictionary without its number, and frees it twice.
			val new = to.createObject()
			new.writeObject(d)
			made.add(Triple(if (a.isIndirect) a.asIndirect() else 0, a, new))
		}
		if (made.isEmpty()) return
		val list = to.newArray()
		for ((_, old, new) in made) {
			val parent = old.get("IRT")
			if (parent != null && parent.isIndirect) made.firstOrNull { it.first == parent.asIndirect() }?.let { new.put("IRT", it.third) }
			// A text box that belongs to a picture knows it by number, and the copy has another one.
			new.get("MgnObj")?.takeIf { it.isString }?.asString()?.let { o ->
				val moved = GROUP.replace(o) { m -> "\"g\":" + (made.firstOrNull { it.first != 0 && it.first.toString() == m.groupValues[1] }?.third?.asIndirect() ?: 0) }
				if (moved != o) new.put("MgnObj", to.newString(moved))
			}
			list.push(new)
		}
		copy.put("Annots", list)
	}

	/** The group in a note's own details. Quotes inside its text are escaped, so this can't match there. */
	private val GROUP = Regex("\"g\":(\\d+)")

	/** What ties a note to the rest of its document. */
	private val LEAVE = setOf("P", "Parent", "Popup", "IRT", "StructParent", "Dest", "AA")

	/** Puts the pages of the closed file [f] in [order]. False when it needs a password. */
	internal fun arrange(f: File, order: List<Int>): Boolean {
		val next = File.createTempFile(".arranged-", ".pdf", f.absoluteFile.parentFile)
		try {
			val d = Document.openDocument(f.path) as? PDFDocument ?: throw IOException("${f.name} is not a PDF")
			try {
				if (d.needsPassword()) return false
				d.rearrangePages(order.toIntArray())
				d.save(next.path, "garbage=1,compress=yes")
			} finally { d.destroy() }
			replace(next, f)
			return true
		} finally { next.delete() }
	}

	/** The order of [count] pages after [pages] were dragged to the place of page [target]. */
	fun moved(count: Int, pages: List<Int>, target: Int): List<Int> {
		val going = pages.filter { it in 0 until count }.distinct().sorted()
		if (going.isEmpty() || target in going) return (0 until count).toList()
		val rest = (0 until count) - going.toSet()
		// Dragged down they come after the page they are dropped on, dragged up before it.
		val at = rest.indexOf(target) + if (going.first() < target) 1 else 0
		return rest.take(at) + going + rest.drop(at)
	}

	internal fun graftFrom(src: File, pages: List<Int>, to: PDFDocument, at: Int) = read(src) { graft(it, pages, to, at) }

	internal fun copyPages(from: PDFDocument, pages: List<Int>, out: File) {
		if (pages.isEmpty()) throw IOException("No pages were selected")
		val nd = PDFDocument()
		try {
			graft(from, pages, nd)
			writeSafely(out) { nd.save(it.path, "garbage=1,compress=yes") }
		} finally { nd.destroy() }
	}

	/** A new file with exactly [pages] of [src], in order. */
	fun extract(src: File, pages: List<Int>, out: File) = synchronized(lock) { read(src) { copyPages(it, pages, out) } }

	/** Rebuilds [target] from page [segments] in order. [target] may be one of the sources, but must not be open. */
	fun rebuild(target: File, segments: List<Pair<File, List<Int>>>): Int = synchronized(lock) {
		val nd = PDFDocument()
		try {
			for ((f, pages) in segments) if (pages.isNotEmpty()) read(f) { graft(it, pages, nd) }
			if (nd.countPages() == 0) throw IOException("A PDF needs at least one page")
			writeSafely(target) { nd.save(it.path, "garbage=1,compress=yes") }
			nd.countPages()
		} finally { nd.destroy() }
	}

	/** Adds [pages] of [src] to the end of [target]. */
	fun append(target: File, src: File, pages: List<Int>): Int =
		rebuild(target, listOf(target to (0 until pageCount(target)).toList(), src to pages))
}
