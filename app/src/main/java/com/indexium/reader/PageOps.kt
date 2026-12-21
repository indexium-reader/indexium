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
 * file (a notebook or a collection), or into a brand-new file. Sources are
 * only ever opened for reading — a book on the tablet is never written by
 * these operations, and there is deliberately no code path here that deletes
 * or moves pages in a source document.
 *
 * All functions do MuPDF work on the caller's thread (background threads in
 * the reader, or a PdfEngine worker for an extract): documents opened here
 * are owned by the call and destroyed before returning.
 */
object PageOps {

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
					Document.openDocument("/proc/self/fd/" + pfd.fd)
				} catch (t: Throwable) {
					try { pfd?.close() } catch (_: Throwable) { }
					pfd = null
					val f = File.createTempFile("pages-", ".pdf", ctx.cacheDir)
					copy = f
					ctx.contentResolver.openInputStream(uri)?.use { inp ->
						FileOutputStream(f).use { os -> inp.copyTo(os, 256 * 1024) }
					} ?: throw IOException("Android could not open that PDF")
					Document.openDocument(f.absolutePath)
				}
			} else Document.openDocument(uri.path ?: throw IOException("That PDF could not be opened"))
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
	 * Appends copies of [pages] of [src] to the end of [target] (a notebook or
	 * collection file). [target] must be closed — no live engine may hold it.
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
}

/**
 * Collections: Indexium-owned PDFs made of pages copied out of books, kept the
 * way notebooks are (filesDir/collections, recorded relative paths, numbered
 * file names). A collection's own page count is cached on its Store record.
 */
object Collections {

	fun dir(ctx: Context) = File(ctx.filesDir, "collections").apply { mkdirs() }

	private fun safe(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_").trim().trim('.').take(100).ifBlank { "My collection" }

	private fun numberedName(folder: File, title: String, exclude: File? = null): String {
		val clean = safe(title.removeSuffix(".pdf"))
		val used = folder.listFiles().orEmpty().filter { it.isFile && it != exclude }.map { it.name }.toSet()
		var n = 1
		while ("collection$n ($clean).pdf" in used) n++
		return "collection$n ($clean).pdf"
	}

	/** The collection's working file, allocating its numbered name on first use (Notebooks.file pattern). */
	@Synchronized fun file(ctx: Context, id: String): File {
		val col = Store.collections(ctx).firstOrNull { it.id == id } ?: return File(dir(ctx), "$id.pdf")
		val base = dir(ctx)
		val recorded = col.path.takeIf { it.isNotBlank() }?.let { File(base, it) }
		if (recorded != null && recorded.isFile && recorded.length() > 0L) return recorded
		if (recorded != null && col.path.isNotBlank() && recorded.parentFile == base) return recorded
		val dest = File(base, numberedName(base, col.name, recorded))
		col.path = dest.relativeTo(base).path
		Store.putCollection(ctx, col)
		return dest
	}

	/** First use creates the file from [pages] of [src]; later uses append. Returns the total page count. */
	fun addPages(ctx: Context, id: String, src: Uri, pages: List<Int>): Int {
		val out = file(ctx, id)
		return if (out.isFile && out.length() > 0L && PageOps.pageCountOf(out) > 0) PageOps.appendPages(ctx, out, src, pages)
		else PageOps.extractToFile(ctx, src, pages, out)
	}

	/** Renames the collection's file (and record) without changing its stable id (Notebooks.rename pattern). */
	@Synchronized fun rename(ctx: Context, id: String, newName: String) {
		val col = Store.collections(ctx).firstOrNull { it.id == id } ?: throw IOException("Collection record missing")
		val src = file(ctx, id)
		if (!src.isFile || src.length() <= 0L) throw IOException("Collection file is missing or empty")
		val clean = safe(newName)
		val dest = File(src.parentFile, numberedName(src.parentFile, clean, src))
		if (dest.exists()) throw IOException("A collection with that name already exists")
		val tmp = File(src.parentFile, ".$id.rename")
		src.copyTo(tmp, true)
		if (tmp.length() != src.length() || !tmp.renameTo(dest)) { tmp.delete(); throw IOException("Could not safely rename the collection") }
		if (!src.delete()) { dest.delete(); throw IOException("Could not replace the old collection filename") }
		col.name = clean
		col.path = dest.relativeTo(dir(ctx)).path
		Store.putCollection(ctx, col)
	}

	/** "My collection", "My collection 2", … — the first unused name. */
	fun uniqueName(ctx: Context): String {
		val taken = Store.collections(ctx).map { it.name }.toSet()
		if ("My collection" !in taken) return "My collection"
		var n = 2
		while ("My collection $n" in taken) n++
		return "My collection $n"
	}

	/** A short, unused id. */
	fun newId(): String = "col" + System.currentTimeMillis().toString(36)
}
