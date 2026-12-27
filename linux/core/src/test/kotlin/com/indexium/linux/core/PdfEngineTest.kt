package com.indexium.linux.core

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class PdfEngineTest : EngineTest() {
	@Test fun opensAndDraws() {
		val r = assertIs<PdfEngine.OpenResult.Opened>(open(pdf(200f to 100f)))
		assertEquals(1, r.pages)
		val p = assertNotNull(wait<PagePicture?> { engine.render(0, 400, done = it) })
		assertEquals(400 to 200, p.width to p.height)
		assertEquals(listOf(255, 255, 255, 255), p.at(200, 50))
		assertEquals(listOf(0, 0, 0, 255), p.at(200, 150))
	}

	@Test fun regionMatchesTheSamePartOfTheWholePage() {
		open(canary)
		val whole = assertNotNull(wait<PagePicture?> { engine.render(0, 900, done = it) })
		val part = assertNotNull(wait<PagePicture?> { engine.render(0, 900, PxRect(100, 80, 400, 200), done = it) })
		assertEquals(300 to 120, part.width to part.height)
		for (y in 0 until part.height) {
			val from = ((y + 80) * whole.width + 100) * 4
			assertContentEquals(whole.bgra.copyOfRange(from, from + 1200), part.bgra.copyOfRange(y * 1200, (y + 1) * 1200))
		}
	}

	@Test fun measuresPagesOfDifferentSizes() {
		open(pdf(*Array(20) { 100f + it to 200f }))
		assertEquals(100f, engine.widths[19])
		val done = CompletableFuture<Unit>()
		engine.measurePages { if (engine.widths[19] == 119f) done.complete(Unit) }
		done.get(20, TimeUnit.SECONDS)
		assertEquals(List(20) { 100f + it }, engine.widths.toList())
	}

	@Test fun asksForThePassword() {
		val f = pdf(100f to 100f, options = "encrypt=aes-256,user-password=right,owner-password=owner")
		assertEquals(PdfEngine.OpenResult.NeedsPassword(false), open(f))
		assertEquals(PdfEngine.OpenResult.NeedsPassword(true), wait<PdfEngine.OpenResult> { engine.authenticate("wrong", it) })
		assertIs<PdfEngine.OpenResult.Opened>(wait<PdfEngine.OpenResult> { engine.authenticate("right", it) })
	}

	@Test fun reportsFilesItCannotOpen() {
		assertIs<PdfEngine.OpenResult.Failed>(open(File("/nonexistent/x.pdf")))
	}

	/** The Android security check for this file: a clean error, no crash. */
	@Test fun refusesAnArchiveRenamedToPdf() {
		assertIs<PdfEngine.OpenResult.Failed>(open(File(System.getProperty("testdata"), "canary-cbz-renamed.pdf")))
	}

	@Test fun cancelledDrawingNeverReportsBack() {
		open(canary)
		var called = false
		engine.render(0, 3000) { called = true }.cancel()
		// A later, lower-priority draw finishes after the cancelled one would have.
		assertNotNull(wait<PagePicture?> { engine.render(0, 100, prio = PdfEngine.P_BACKGROUND, done = it) })
		assertEquals(false, called)
	}
}
