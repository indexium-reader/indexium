package com.indexium.linux.core

import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.Rect
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An engine with its own "UI" thread, and small PDFs to try it on. */
abstract class EngineTest {
	private val ui = Executors.newSingleThreadExecutor()
	private val engines = ArrayList<PdfEngine>()
	protected val folder: File = Files.createTempDirectory("indexium-test").toFile()
	protected val canary = File(System.getProperty("testdata"), "canary-links.pdf")
	protected val engine = newEngine()

	protected fun newEngine() = PdfEngine(ui).also { engines.add(it) }

	@AfterTest fun tearDown() {
		for (e in engines) {
			e.close()
			assertTrue(e.awaitClosed(10_000), "the worker stops")
		}
		ui.shutdown()
		folder.deleteRecursively()
	}

	protected fun <T> wait(start: ((T) -> Unit) -> Unit): T {
		val f = CompletableFuture<T>()
		start { f.complete(it) }
		return f.get(20, TimeUnit.SECONDS)
	}

	protected fun open(f: File, e: PdfEngine = engine) = wait<PdfEngine.OpenResult> { e.open(f, it) }

	/** Opens a file that must open. */
	protected fun opened(f: File, e: PdfEngine = newEngine()): PdfEngine {
		assertIs<PdfEngine.OpenResult.Opened>(open(f, e))
		return e
	}

	/** Runs an edit and returns the page's notes and the new note's id. */
	protected fun edit(start: ((List<Annot>?, Int) -> Unit) -> Unit): Pair<List<Annot>, Int> {
		val (list, id) = wait<Pair<List<Annot>?, Int>> { done -> start { l, i -> done(l to i) } }
		return assertNotNull(list, engine.logText()) to id
	}

	protected fun PdfEngine.notes(page: Int = 0) = wait<List<Annot>> { annots(page, it) }
	protected fun PdfEngine.saved(): String? = wait { save(it) }
	protected fun PdfEngine.picture(page: Int = 0, width: Int = 600) = assertNotNull(wait<PagePicture?> { render(page, width, done = it) }, logText())

	private var made = 0

	/** A PDF with one page per size; each page is black in its lower half. */
	protected fun pdf(vararg sizes: Pair<Float, Float>, options: String = ""): File {
		val f = File(folder, "test-${made++}.pdf")
		val d = PDFDocument()
		for ((w, h) in sizes) d.insertPage(-1, d.addPage(Rect(0f, 0f, w, h), 0, d.newDictionary(), "0 g 0 0 $w ${h / 2} re f"))
		d.save(f.path, options)
		d.destroy()
		return f
	}

	/** The canary PDF, to write to. */
	protected fun copy(): File = canary.copyTo(File(folder, "copy-${made++}.pdf"))

	/** Blue, green, red, alpha. */
	protected fun PagePicture.at(x: Int, y: Int) = bgra.copyOfRange((y * width + x) * 4, (y * width + x) * 4 + 4).map { it.toInt() and 255 }
}
