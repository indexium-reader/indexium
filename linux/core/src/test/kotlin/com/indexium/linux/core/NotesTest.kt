package com.indexium.linux.core

import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotesTest : EngineTest() {
	private val red = 0xFFFF0000.toInt()

	private fun words(): List<FloatArray> {
		val t = assertNotNull(wait<TextPage?> { engine.textPage(0, it) })
		return t.lineQuads(0, 10)
	}

	private fun image(w: Int, h: Int, c: Color = Color.BLUE) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
		createGraphics().apply { color = c; fillRect(0, 0, w, h); dispose() }
	}

	@Test fun readsTextLinksAndSearches() {
		opened(canary, engine)
		val t = assertNotNull(wait<TextPage?> { engine.textPage(0, it) })
		assertTrue(t.text(0, t.size - 1).startsWith("Margin link canary"))
		// Only web and mail links count; the file has intent:, javascript:, file: and market: ones too.
		val links = wait<List<PdfEngine.PLink>> { engine.links(0, it) }
		assertTrue(links.isNotEmpty() && links.all { NoteLink.isSafeWeb(it.uri) }, links.map { it.uri }.toString())
		val hits = ArrayList<PdfEngine.Hit>()
		assertEquals(4, wait { done -> engine.search("nothing", 0, { hits.add(it) }, { _, _ -> }, done) })
		assertEquals("intent: -> must do nothing", hits[0].snippet)
	}

	@Test fun everyKindOfNoteSurvivesSavingAndOpening() {
		val f = copy()
		val original = f.readBytes()
		opened(f, engine)
		val style = TextStyle(pt = 14, bold = true, spans = mutableListOf(TSpan(0, 2, 'c', red)))
		edit { engine.addMarkup(0, PDFAnnotation.TYPE_HIGHLIGHT, words(), 0x80FFD60A.toInt(), "héllo", style, emptyList(), onDone = it) }
		edit { engine.addMarkup(0, PDFAnnotation.TYPE_UNDERLINE, words(), red, null, null, emptyList(), onDone = it) }
		val (_, note) = edit { done ->
			engine.addNote(0, 300f, 300f, red, "sticky", style, "Key", listOf(Pictures.jpeg(image(20, 10))),
				Extras(link = NoteLink('u', "https://example.com"), setLink = true, cat = "Exam", files = listOf(canary), size = 40,
					arrow = ArrowVal(2, 400f, 400f, 350f, 420f), setArrow = true), done)
		}
		edit { engine.addReply(0, note, "answer", it) }
		edit { engine.addInk(0, floatArrayOf(10f, 10f, 50f, 60f, 90f, 10f), red, 3f, 0.5f, it) }
		for (k in 0..3) edit { engine.addShape(0, k, 100f, 500f + k * 40, 180f, 530f + k * 40, red, 2f, it) }
		val box = Obj(Obj.TEXTBOX, RectF(300f, 100f, 420f, 110f), 200f, 200f, color = red, style = style, solid = true, text = "Box ünï\nline", arrowOn = true)
		edit { engine.addObj(0, box, emptyList(), onDone = it) }
		edit { engine.addObj(0, Obj(Obj.STAMP, RectF(300f, 600f, 300f, 630f), color = red, label = "DONE"), emptyList(), onDone = it) }
		edit { engine.addPicture(0, 450f, 600f, Pictures.jpeg(image(200, 100)), 200, 100, onDone = it) }
		val (before, _) = edit { engine.addAttachment(0, 500f, 50f, canary, red, it) }
		assertEquals(13, before.size)
		assertTrue(engine.dirty)
		assertNull(engine.saved(), engine.logText())
		assertFalse(engine.dirty)
		assertContentEquals(original, f.readBytes().copyOf(original.size), "the quick save only adds to the end")

		val e = opened(f)
		val after = e.notes()
		fun show(a: Annot) = listOf(a.type, a.contents, a.color, a.obj?.json(), a.style?.json(), a.pics, a.files, a.link?.json(), a.cat, a.arrow?.json(), a.replyTo != 0, a.icon, a.fileName, a.ink.map { it.toList() }, a.line?.toList(), a.quads.size)
		assertEquals(before.map(::show), after.map(::show))
		val sticky = after.first { it.isNote && it.text == "sticky" }
		assertEquals(40f, sticky.rect.width(), 1f)
		assertEquals("Exam", sticky.cat)
		assertEquals(0x80, Rgb.alpha(after[0].color))
		assertEquals("Box ünï\nline", after.first { it.obj?.kind == Obj.TEXTBOX }.text)
		// The files and pictures inside come back byte for byte.
		assertContentEquals(original, wait<ByteArray?> { done -> e.openAttachment(0, after.first { it.isAttachment }.id) { _, b -> done(b) } })
		assertContentEquals(original, wait<ByteArray?> { done -> e.openNoteFile(0, sticky.id, 0) { _, b -> done(b) } })
		assertEquals(20, Pictures.decode(wait<List<ByteArray>> { e.loadPictures(0, sticky.id, it) }.single())?.width)
		// The picture and the box are really drawn: 612 points wide, so 1 pixel is 1 point.
		val p = e.picture(width = 612)
		assertTrue(p.at(500, 625).let { it[0] > 200 && it[2] < 60 }, "blue picture: ${p.at(500, 625)}")
		assertTrue(p.at(300, 105).let { it[2] > 240 && it[0] < 200 }, "red frame: ${p.at(300, 105)}")
	}

	/** What the Android app writes, put in by hand: unknown details must come through an edit unharmed. */
	@Test fun marksFromAndroidAreReadAndKept() {
		val f = copy()
		val d = Document.openDocument(f.path) as PDFDocument
		val a = (d.loadPage(0) as PDFPage).createAnnotation(PDFAnnotation.TYPE_FREE_TEXT)
		a.contents = "caf\u00e9 \u09ac\u09be\u0982\u09b2\u09be"
		val o = a.getObject()
		o.put("MgnObj", """{"v":5,"k":1,"bx":100,"by":200,"bw":120,"bh":40,"t":1,"tx":300,"ty":300,"c":-65536,"st":"{\"c\":-16777216,\"b\":1,\"i\":0,\"pt\":12,\"sp\":[[0,2,\"i\",1]]}","so":1,"d":2,"g":0,"tg":"Tip","l":"\\u21a9 Book","locked":false,"ar":1,"am":2,"aa":1,"ex":250.5,"ey":210.25}""")
		o.put("MgnCat", "Exam")
		o.put("MgnLink", """{"k":"p","key":"abc","n":"Book.pdf","p":4,"y":12.5,"l":"Fig","uri":"content://x/1"}""")
		a.update()
		d.save(f.path + "2", "")
		d.destroy()

		opened(File(f.path + "2"), engine)
		val n = engine.notes().single()
		val obj = assertNotNull(n.obj)
		assertEquals(listOf(100f, 200f, 220f, 240f), obj.box.run { listOf(left, top, right, bottom) })
		assertEquals("\u21a9 Book", obj.label)
		assertEquals(listOf(true, 2, 250.5f, true), listOf(obj.hasArrow, obj.arrowMode, obj.elbowX, obj.arrowAnchored))
		assertEquals(TextStyle.parse("""{"c":-16777216,"b":1,"i":0,"pt":12,"sp":[[0,2,"i",1]]}""")!!.json(), obj.style.json())
		assertEquals("café বাংলা", n.text)
		val (moved, _) = edit { engine.moveAnnot(0, n.id, 10f, 5f, it) }
		val m = moved.single()
		val mo = assertNotNull(m.obj)
		assertEquals(110f, mo.box.left)
		assertEquals(300f, mo.tipX, "a pinned arrow target stays")
		assertEquals("Exam", m.cat)
		assertEquals(n.link!!.json(), m.link!!.json())
		assertEquals("Tip", mo.tag)
	}

	@Test fun changesUndoAndRedo() {
		opened(copy(), engine)
		val (_, id) = edit { engine.addNote(0, 50f, 50f, red, "one", TextStyle(), "Note", emptyList(), onDone = it) }
		edit { engine.setText(0, id, "two", TextStyle(), it) }
		edit { engine.moveAnnot(0, id, 100f, 0f, it) }
		assertEquals(150f, engine.notes().single().rect.left, 1f)
		assertTrue(wait { engine.undo(false, it) })
		assertTrue(wait { engine.undo(false, it) })
		assertEquals("one", engine.notes().single().text)
		assertTrue(wait { engine.undo(false, it) })
		assertEquals(0, engine.notes().size)
		assertFalse(wait { engine.undo(false, it) })
		repeat(3) { assertTrue(wait { done -> engine.undo(true, done) }) }
		assertEquals("two", engine.notes().single().text)
		edit { engine.deleteAnnots(0, listOf(engine.notesId()), it) }
		assertEquals(0, engine.notes().size)
	}

	private fun PdfEngine.notesId() = notes().single().id

	@Test fun erasesPartOfAStroke() {
		opened(copy(), engine)
		edit { engine.addInk(0, FloatArray(42) { if (it % 2 == 0) 10f + it * 5 else 100f }, red, 2f, 1f, it) }
		val (left, _) = edit { engine.eraseInk(0, floatArrayOf(110f, 100f), 12f, it) }
		assertEquals(2, left.single().ink.size)
		val (none, _) = edit { engine.eraseInk(0, FloatArray(60) { if (it % 2 == 0) it * 5f else 100f }, 12f, it) }
		assertEquals(0, none.size)
	}

	@Test fun movesANoteToAnotherPage() {
		opened(pdf(300f to 300f, 300f to 300f), engine)
		val o = Obj(Obj.TEXTBOX, RectF(10f, 10f, 100f, 30f), text = "hi")
		val (_, id) = edit { engine.addObj(0, o, emptyList(), onDone = it) }
		edit { engine.moveAnnotAcross(0, id, 1, 50f, 60f, it) }
		assertEquals(0, engine.notes(0).size)
		assertEquals(50f, engine.notes(1).single().obj!!.box.left)
	}

	@Test fun listsNotesWithTheirWords() {
		opened(copy(), engine)
		edit { engine.addMarkup(0, PDFAnnotation.TYPE_HIGHLIGHT, words(), red, null, null, emptyList(), onDone = it) }
		val all = ArrayList<PdfEngine.NoteItem>()
		wait<Unit> { done -> engine.allNotes({ _, l -> all.addAll(l) }, { done(Unit) }) }
		assertEquals("Margin link", all.single().quote)
	}

	/* ---------- saving ---------- */

	private fun note(e: PdfEngine, text: String) = edit { e.addNote(0, 50f, 50f, red, text, TextStyle(), "Note", emptyList(), onDone = it) }

	@Test fun savesAgainAndAgain() {
		val f = copy()
		opened(f, engine)
		for (k in 1..5) {
			note(engine, "n$k")
			assertNull(engine.saved())
			val e = newEngine()
			assertFalse((open(f, e) as PdfEngine.OpenResult.Opened).repaired)
			assertEquals((1..k).map { "n$it" }, e.notes().map { it.text })
		}
	}

	@Test fun undoReachesBackPastASave() {
		val f = copy()
		opened(f, engine)
		note(engine, "a")
		note(engine, "b")
		assertNull(engine.saved())
		assertTrue(wait { engine.undo(false, it) })
		assertNull(engine.saved())
		assertEquals(listOf("a"), opened(f).notes().map { it.text })
		assertTrue(wait { engine.undo(true, it) })
		assertEquals(listOf("a", "b"), engine.notes().map { it.text })
		note(engine, "c")
		assertEquals(listOf("a", "b", "c"), engine.notes().map { it.text })
		assertNull(engine.saved())
		assertEquals(listOf("a", "b", "c"), opened(f).notes().map { it.text })
		// All the way back and forward again.
		for (left in listOf(listOf("a", "b"), listOf("a"), emptyList())) {
			assertTrue(wait { engine.undo(false, it) })
			assertEquals(left, engine.notes().map { it.text })
		}
		assertNull(engine.saved())
		assertEquals(emptyList(), opened(f).notes())
		repeat(3) { assertTrue(wait { engine.undo(true, it) }) }
		assertNull(engine.saved())
		assertEquals(listOf("a", "b", "c"), opened(f).notes().map { it.text })
	}

	@Test fun everyKindOfChangeCanBeUndone() {
		opened(Notebooks.create(folder, "nb", 1), engine)
		fun undone(what: String, start: ((List<Annot>?, Int) -> Unit) -> Unit) {
			fun show() = engine.notes().map { listOf(it.id, it.type, it.rect, it.contents, it.ink.map { s -> s.toList() }, it.obj?.json().toString(), it.arrow?.json().toString()) }
			val before = show()
			edit(start)
			val after = show()
			assertTrue(before != after, what)
			assertTrue(wait { engine.undo(false, it) }, "$what: " + engine.logText())
			assertEquals(before, show(), what)
			assertTrue(wait { engine.undo(true, it) }, "$what: " + engine.logText())
			assertEquals(after, show(), what)
			assertNull(engine.saved())
		}
		val jpeg = Pictures.jpeg(image(60, 40))
		undone("picture") { engine.addPicture(0, 100f, 100f, jpeg, 60, 40, onDone = it) }
		val picture = engine.notes().single().id
		undone("move") { engine.moveAnnot(0, picture, 50f, 60f, it) }
		undone("text") { engine.addObj(0, Obj(Obj.TEXTBOX, RectF(100f, 300f, 200f, 320f), text = "words"), emptyList(), onDone = it) }
		val text = engine.notes().single { it.id != picture }.id
		undone("arrow") { engine.setArrow(0, text, ArrowVal(0, 50f, 50f), it) }
		undone("ink") { engine.addInk(0, floatArrayOf(10f, 10f, 90f, 90f), red, 2f, 1f, it) }
		undone("erase") { engine.eraseInk(0, floatArrayOf(50f, 50f), 5f, it) }
		undone("note") { engine.addNote(0, 300f, 300f, red, "n", TextStyle(), "Note", emptyList(), onDone = it) }
		undone("delete") { engine.deleteAnnots(0, listOf(picture), it) }
	}

	@Test fun aCopyDoesNotReplaceSaving() {
		val f = copy()
		opened(f, engine)
		note(engine, "a")
		val out = File(folder, "copy of it.pdf")
		assertNull(wait<String?> { engine.saveCopy(out, it) })
		assertNull(engine.saved())
		note(engine, "b")
		assertNull(engine.saved())
		assertEquals(listOf("a"), opened(out).notes().map { it.text })
		assertEquals(listOf("a", "b"), opened(f).notes().map { it.text })
	}

	@Test fun neverSavesOverAnotherProgramsChanges() {
		val f = copy()
		opened(f, engine)
		note(engine, "mine")
		val other = canary.readBytes() + "% changed elsewhere\n".toByteArray()
		f.writeBytes(other)
		assertTrue(assertNotNull(engine.saved()).contains("another program"))
		assertTrue(engine.dirty)
		assertContentEquals(other, f.readBytes())
		// The way out still works.
		val out = File(folder, "mine.pdf")
		assertNull(wait<String?> { engine.saveCopy(out, it) })
		assertEquals("mine", opened(out).notes().single().text)
	}

	@Test fun repairsADamagedFileWhenSaving() {
		val f = copy()
		// Without its cross-reference table the file can't be added to, only written whole.
		RandomAccessFile(f, "rw").use { it.setLength(it.length() - 40) }
		assertTrue((open(f) as PdfEngine.OpenResult.Opened).repaired)
		note(engine, "a")
		assertNull(engine.saved(), engine.logText())
		note(engine, "b")
		assertNull(engine.saved(), engine.logText())
		val e = newEngine()
		assertFalse((open(f, e) as PdfEngine.OpenResult.Opened).repaired)
		assertEquals(listOf("a", "b"), e.notes().map { it.text })
		assertEquals(listOf(f.name), folder.list()!!.toList(), "no files left behind")
	}

	@Test fun savesALockedPdfAndKeepsItLocked() {
		val f = pdf(100f to 100f, options = "encrypt=aes-256,user-password=right,owner-password=owner")
		open(f)
		wait<PdfEngine.OpenResult> { engine.authenticate("right", it) }
		note(engine, "secret")
		assertNull(engine.saved(), engine.logText())
		val e = newEngine()
		assertEquals(PdfEngine.OpenResult.NeedsPassword(false), open(f, e))
		wait<PdfEngine.OpenResult> { e.authenticate("right", it) }
		assertEquals("secret", e.notes().single().text)
	}

	@Test fun copiesPagesWithTheirNotes() {
		opened(pdf(100f to 100f, 200f to 200f, 300f to 300f), engine)
		edit { engine.addNote(2, 50f, 50f, red, "kept", TextStyle(), "Note", emptyList(), onDone = it) }
		val out = File(folder, "out.pdf")
		assertNull(wait<String?> { engine.exportPages(listOf(2, 0), out, it) })
		assertEquals(2, PageOps.pageCount(out))
		assertEquals("kept", opened(out).notes().single().text)
		assertEquals(3, PageOps.append(out, canary, listOf(0)))
		assertEquals("kept", opened(out).notes().single().text)
		assertEquals(2, PageOps.rebuild(out, listOf(out to listOf(2, 0))))
		assertEquals("kept", opened(out).notes(1).single().text)
	}

	@Test fun aCopiedTextBoxStaysWithItsPicture() {
		opened(pdf(300f to 300f, 300f to 300f), engine)
		val (_, picture) = edit { engine.addPicture(0, 10f, 10f, Pictures.jpeg(image(60, 40)), 60, 40, onDone = it) }
		edit { engine.addObj(0, Obj(Obj.TEXTBOX, RectF(10f, 100f, 90f, 120f), text = "say \"g\":5", group = picture), emptyList(), onDone = it) }
		val out = File(folder, "out.pdf")
		assertNull(wait<String?> { engine.exportPages(listOf(1, 0), out, it) })
		val notes = opened(out).notes(1)
		assertTrue(notes.all { it.id != 0 })
		assertEquals(notes.single { it.isPicture }.id, notes.single { !it.isPicture }.obj!!.group)
		assertEquals("say \"g\":5", notes.single { !it.isPicture }.obj!!.text)
		// The copies can be changed like any other note.
		opened(out, engine)
		edit { engine.deleteAnnots(1, listOf(notes.single { !it.isPicture }.id), it) }
		assertTrue(engine.notes(1).single().isPicture)
	}
}
