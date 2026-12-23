package com.indexium.reader

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFDocument
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Copy-out page operations: graft pages from a source PDF into a Indexium-owned
 * notebook file, or into a brand-new file. Sources are
 * only ever opened for reading — a book on the tablet is never written by
 * these operations, and there is deliberately no code path here that deletes
 * or moves pages in a source document.
 *
 * All functions do MuPDF work on the caller's thread (background threads in
 * the reader, or a PdfEngine worker for an extract): documents opened here
 * are owned by the call and destroyed before returning.
 */
object PageOps {

	class NotPdfException : IOException("This file is not a PDF")

	/**
	 * Opens a file that came from outside Indexium. MuPDF picks a parser by looking at the content, so
	 * only files with a PDF header (within the first 1024 bytes, as readers allow) are handed to it.
	 */
	fun openPdf(path: String): Document {
		val head = ByteArray(1024)
		var n = 0
		java.io.FileInputStream(path).use { while (n < head.size) { val r = it.read(head, n, head.size - n); if (r <= 0) break; n += r } }
		if (!String(head, 0, n, Charsets.ISO_8859_1).contains("%PDF-")) throw NotPdfException()
		val d = Document.openDocument(path)
		if (asPdf(d) == null) { d.destroy(); throw NotPdfException() }
		return d
	}

	/** A source document opened for reading, with whatever handles it needed. Close when done. */
	class Opened(val doc: Document, val pfd: ParcelFileDescriptor?, val copy: File?) {
		fun close() {
			try { doc.destroy() } catch (_: Throwable) { }
			try { pfd?.close() } catch (_: Throwable) { }
			try { copy?.delete() } catch (_: Throwable) { }
		}
	}

	/**
	 * Opens [uri] read-only (the Shelf.prepare pattern: in place through
	 * /proc/self/fd when the provider allows it, else a temp copy).
	 * Throws IOException for unreadable or password-protected files.
	 */
	fun open(ctx: Context, uri: Uri): Opened {
		var pfd: ParcelFileDescriptor? = null
		var copy: File? = null
		var doc: Document? = null
		try {
			doc = if (uri.scheme == "content") {
				try {
					pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Android could not open that PDF")
					openPdf("/proc/self/fd/" + pfd.fd)
				} catch (t: Throwable) {
					if (t is NotPdfException) throw t
					try { pfd?.close() } catch (_: Throwable) { }
					pfd = null
					val f = File.createTempFile("pages-", ".pdf", ctx.cacheDir)
					copy = f
					ctx.contentResolver.openInputStream(uri)?.use { inp ->
						FileOutputStream(f).use { os -> inp.copyTo(os, 256 * 1024) }
					} ?: throw IOException("Android could not open that PDF")
					openPdf(f.absolutePath)
				}
			} else openPdf(uri.path ?: throw IOException("That PDF could not be opened"))
			if (doc.needsPassword()) throw IOException("That PDF needs a password — unlock it in Indexium first, then try again")
			return Opened(doc, pfd, copy)
		} catch (t: Throwable) {
			try { doc?.destroy() } catch (_: Throwable) { }
			try { pfd?.close() } catch (_: Throwable) { }
			try { copy?.delete() } catch (_: Throwable) { }
			throw t
		}
	}

	fun asPdf(d: Document): PDFDocument? = (d as? PDFDocument) ?: (Reflect.callOrNull(d, "asPDF") as? PDFDocument)

	fun pageCountOf(f: File): Int = try {
		val d = Document.openDocument(f.absolutePath)
		try { d.countPages() } finally { d.destroy() }
	} catch (_: Throwable) { 0 }

	private val lock = Any()

	private fun checkPages(src: Document, pages: List<Int>) {
		if (pages.isEmpty()) throw IOException("No pages were selected")
		val n = src.countPages()
		if (pages.any { it < 0 || it >= n }) throw IOException("Those pages are no longer in that PDF (it has $n pages)")
	}

	/** Saves [doc] to a temp file beside [out], verifies it, and atomically renames it onto [out]. */
	private fun publish(doc: PDFDocument, out: File) {
		val tmp = File(out.parentFile, "." + out.name + ".tmp")
		try {
			doc.save(tmp.absolutePath, "garbage=1,compress=yes")
			Notebooks.verifyPdf(tmp)
			java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
			android.system.Os.rename(tmp.absolutePath, out.absolutePath)
		} catch (t: Throwable) {
			tmp.delete()
			throw t
		}
	}

	/** A brand-new file containing exactly [pages] of [src], in order. Returns the page count. */
	fun extractToFile(ctx: Context, src: Uri, pages: List<Int>, out: File): Int {
		synchronized(lock) {
			out.parentFile?.mkdirs()
			val opened = open(ctx, src)
			try {
				checkPages(opened.doc, pages)
				val sp = asPdf(opened.doc) ?: throw IOException("Only PDF files can have their pages copied")
				val nd = PDFDocument()
				try {
					for (i in pages) nd.graftPage(nd.countPages(), sp, i)
					publish(nd, out)
				} finally { nd.destroy() }
				val n = pageCountOf(out)
				if (n != pages.size) throw IOException("The new PDF did not come out right — nothing was kept")
				return n
			} finally {
				opened.close()
			}
		}
	}

	/**
	 * Appends copies of [pages] of [src] to the end of [target] (a notebook
	 * file). [target] must be closed — no live engine may hold it.
	 * Returns the new page count; on any failure the target file is untouched.
	 */
	fun appendPages(ctx: Context, target: File, src: Uri, pages: List<Int>): Int {
		synchronized(lock) {
			if (!target.isFile || target.length() <= 0L) throw IOException("That file is missing or empty")
			val before = pageCountOf(target)
			if (before <= 0) throw IOException("That file could not be read as a PDF")
			val opened = open(ctx, src)
			var td: Document? = null
			try {
				checkPages(opened.doc, pages)
				val sp = asPdf(opened.doc) ?: throw IOException("Only PDF files can have their pages copied")
				td = Document.openDocument(target.absolutePath)
				val tp = asPdf(td) ?: throw IOException("That file is not a PDF")
				for (i in pages) tp.graftPage(tp.countPages(), sp, i)
				publish(tp, target)
			} finally {
				try { td?.destroy() } catch (_: Throwable) { }
				opened.close()
			}
			val after = pageCountOf(target)
			if (after != before + pages.size) throw IOException("The pages did not land right — the file was left as it was")
			return after
		}
	}

	/**
	 * Rebuilds [target] from ordered page [segments] (source uri → pages in order),
	 * atomically replacing it on success and leaving it untouched on any failure.
	 * Used to delete, insert into, and reorder a notebook's own pages — [target]
	 * must be closed (no live engine holds it) and may also appear as a segment source.
	 */
	fun rebuild(ctx: Context, target: File, segments: List<Pair<Uri, List<Int>>>): Int {
		synchronized(lock) {
			if (!target.isFile || target.length() <= 0L) throw IOException("That file is missing or empty")
			val nd = PDFDocument()
			var total = 0
			try {
				for ((uri, pages) in segments) {
					if (pages.isEmpty()) continue
					val opened = open(ctx, uri)
					try {
						checkPages(opened.doc, pages)
						val sp = asPdf(opened.doc) ?: throw IOException("Only PDF files can have their pages copied")
						for (i in pages) nd.graftPage(nd.countPages(), sp, i)
						total += pages.size
					} finally { opened.close() }
				}
				if (total <= 0) throw IOException("No pages were selected")
				publish(nd, target)
			} finally { nd.destroy() }
			val n = pageCountOf(target)
			if (n != total) throw IOException("The rebuilt PDF did not come out right — the file was left as it was")
			return n
		}
	}
}
