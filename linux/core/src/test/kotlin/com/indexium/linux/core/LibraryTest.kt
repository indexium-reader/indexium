package com.indexium.linux.core

import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryTest : EngineTest() {
	private val store by lazy { File(folder, "data/library.json") }
	private fun library() = Library(store, File(folder, "covers"))

	@Test fun remembersBooks() {
		val l = library()
		val b = l.add(canary)
		b.page = 3; b.pages = 9; b.opened = 5; b.favourite = true; b.subject = "Anatomy"; b.words = "x"; b.notebook = "/n.pdf"
		l.folders.add("/books")
		l.subjects.add(Subject("Law", listOf("tort", "contract")))
		l.save()
		val again = library()
		assertNull(again.problem)
		assertEquals(b.json().toString(), assertNotNull(again.find(canary)).json().toString())
		assertEquals(listOf("/books"), again.folders)
		assertEquals("Anatomy", again.subjectOf(again.all.single()))
		assertEquals("Law", again.subjectOf(Book("/x/Contracts and torts.pdf")))
	}

	@Test fun remembersTheCopyOfABook() {
		val l = library()
		val book = l.add(canary)
		val copy = File(folder, "copies/book (with my blank pages).pdf").apply { parentFile.mkdirs(); writeBytes(canary.readBytes()) }
		l.marks.add(Mark(book.path, 0, RectF(1f, 2f, 3f, 4f), "/nb.pdf", 5, 6f))
		l.marks.add(Mark(book.path, 2, RectF(1f, 2f, 3f, 4f), "/nb.pdf", 7, 8f))
		l.setCopyOf(canary, copy)
		l.copyMarks(canary, copy, 0)
		l.save()
		val again = library()
		assertEquals(copy.canonicalPath, again.find(canary)?.copy)
		assertEquals(copy.canonicalPath, again.copyOf(canary)?.canonicalPath)
		assertEquals(listOf(0, 3), again.marks.map { it.page })
		assertTrue(again.marks.all { it.book == copy.canonicalPath })
	}

	@Test fun keepsAnUnreadableList() {
		store.parentFile.mkdirs()
		store.writeText("{ not json")
		val l = library()
		assertNotNull(l.problem)
		l.save()
		assertEquals("{ not json", File(store.path + ".unreadable").readText())
		assertNull(library().problem)
	}

	@Test fun findsPdfsAndDrawsCovers() {
		val sub = File(folder, "books/deep/er").apply { mkdirs() }
		File(folder, "books/.hidden").mkdirs()
		val pdf = canary.copyTo(File(sub, "Guyton Physiology.PDF"))
		canary.copyTo(File(folder, "books/.hidden/a.pdf"))
		File(folder, "books/empty.pdf").createNewFile()
		File(folder, "books/notes.txt").writeText("x")
		val l = library()
		assertEquals(listOf(pdf), l.scan(listOf(File(folder, "books").path)))
		val b = l.add(pdf)
		b.words = l.prepare(b)
		assertEquals("Physiology", l.subjectOf(b))
		assertEquals(300, ImageIO.read(l.cover(b)).width)
	}

	@Test fun notebookPagesComeAndGo() {
		val f = Notebooks.create(File(folder, "nb"), "My notes: one", 1)
		assertEquals("My notes_ one.pdf", f.name)
		assertEquals("My notes_ one 2.pdf", Notebooks.create(f.parentFile, "My notes: one", 0).name)
		opened(f, engine)
		edit { engine.addNote(0, 50f, 50f, -1, "first", TextStyle(), "Note", emptyList(), onDone = it) }
		assertNull(wait<String?> { engine.addPage(0, 3, it) })
		assertEquals(2, engine.pageCount)
		assertEquals(Notebooks.W, engine.widths[1])
		assertNull(wait<String?> { engine.insertPages(Int.MAX_VALUE, canary, listOf(0), it) })
		assertEquals(3, engine.pageCount)
		assertNull(engine.saved(), engine.logText())
		assertNull(wait<String?> { engine.arrangePages((0 until engine.pageCount).filter { p -> p != 1 }, it) })
		assertEquals(2, engine.pageCount)
		assertTrue(wait { engine.undo(false, it) })
		assertEquals(3, engine.pageCount)
		assertTrue(wait { engine.undo(true, it) })
		assertEquals(2, engine.pageCount)
		assertNull(engine.saved(), engine.logText())
		val e = opened(f)
		assertEquals(2, e.pageCount)
		assertEquals("first", e.notes().single().text)
		assertEquals(612f, e.widths[1].coerceAtLeast(612f))
		assertNull(wait<String?> { e.arrangePages((1 until e.pageCount).toList(), it) })
		assertNotNull(wait<String?> { e.arrangePages(emptyList(), it) })
	}

	@Test fun findsWordsAndNotesUnderThePointer() {
		opened(copy(), engine)
		val t = assertNotNull(wait<TextPage?> { engine.textPage(0, it) })
		val i = Hits.charAt(t, t.cx(8), t.cy(8))
		assertEquals(8, i)
		val w = Hits.wordAt(t, i)
		assertEquals("link", t.text(w.first, w.last))
		val (list, id) = edit { engine.addMarkup(0, com.artifex.mupdf.fitz.PDFAnnotation.TYPE_HIGHLIGHT, t.lineQuads(w.first, w.last), Rgb.YELLOW, null, null, emptyList(), onDone = it) }
		assertEquals(id, Hits.annotAt(list, t.cx(8), t.cy(8), 2f)?.id)
		assertEquals("link", Hits.textUnder(t, list.single { it.id == id }.quads))
		assertNull(Hits.annotAt(list, 500f, 700f, 2f))
		assertFalse(list.isEmpty())
	}

	@Test fun styledPartsFollowTheirWords() {
		val st = TextStyle()
		st.set(4, 9, 'b', 1)
		st.follow("one three", "one two three")
		assertEquals(listOf(8 to 13), st.spans.map { it.start to it.end })
		st.set(10, 11, 'b', 0)
		assertEquals(listOf(8 to 10, 11 to 13, 10 to 11), st.spans.map { it.start to it.end })
		st.follow("one two three", "one two tthree", 9)
		assertEquals(listOf(9 to 11, 12 to 14, 11 to 12), st.spans.map { it.start to it.end })
		st.follow("one two tthree", "one", 3)
		assertTrue(st.spans.isEmpty())
	}

	@Test fun pagesCanBeMovedAndPastedAnywhereAndUndone() {
		val nb = Notebooks.create(folder, "Order", 0)
		val e = opened(nb)
		assertNull(wait<String?> { e.addPage(0, 0, it) })
		assertNull(wait<String?> { e.addPage(1, 0, it) })
		for (i in 0..2) assertNotNull(wait<List<Annot>?> { d -> e.addNote(i, 50f, 50f, 0xFFFF0000.toInt(), "note $i", TextStyle(), "Note", emptyList()) { l, _ -> d(l) } })
		fun texts() = (0 until e.pageCount).map { p -> e.notes(p).joinToString { it.text } }
		assertNull(wait<String?> { e.arrangePages(listOf(2, 0, 1), it) })
		assertEquals(listOf("note 2", "note 0", "note 1"), texts())
		assertNull(wait<String?> { e.insertPages(1, canary, listOf(0), it) })
		assertEquals(4, e.pageCount)
		assertEquals("note 2", texts()[0])
		assertEquals("note 0", texts()[2])
		assertTrue(wait<Boolean> { e.undo(false, it) })
		assertTrue(wait<Boolean> { e.undo(false, it) })
		assertEquals(listOf("note 0", "note 1", "note 2"), texts())
		assertNull(wait<String?> { e.arrangePages(listOf(1, 0), it) })
		assertNull(e.saved())
		val again = opened(nb)
		assertEquals(listOf("note 1", "note 0"), (0 until again.pageCount).map { again.notes(it).single().text })
	}

	@Test fun notebooksAndMarksFollowTheirFiles() {
		val f = File(folder, "library.json")
		val lib = Library(f, folder)
		val book = lib.add(canary)
		val a = File(folder, "a.pdf")
		val b = File(folder, "b.pdf")
		lib.notebook(a).apply { page = 3; this.book = book.path }
		book.notebook = a.path
		book.title = "My book"
		lib.marks.add(Mark(book.path, 2, RectF(1f, 2f, 3f, 4f), a.path, 1, 60f))
		lib.notebookMoved(a, b)
		lib.notebookArranged(b, listOf(1, 0))
		lib.save()
		val again = Library(f, folder)
		assertNull(again.problem)
		assertEquals(3, again.notebook(b).page)
		assertEquals(b.path, again.find(canary)!!.notebook)
		assertEquals("My book", again.find(canary)!!.name)
		assertEquals(0, again.marks.single().notebookPage)
		again.notebookMoved(b, null)
		assertTrue(again.marks.isEmpty())
		assertEquals("", again.find(canary)!!.notebook)
	}

	@Test fun subjectsLearnFromBooksPutThereByHand() {
		val lib = Library(File(folder, "library.json"), folder)
		fun book(name: String) = lib.add(File(folder, name)).apply { words = "" }
		val one = book("Zorblatt volume one.pdf")
		val two = book("Zorblatt volume two.pdf")
		val three = book("Zorblatt volume three.pdf")
		assertEquals(Subjects.OTHER, lib.subjectOf(three))
		lib.moveTo(one, "Surgery")
		assertEquals(Subjects.OTHER, lib.subjectOf(three))
		lib.moveTo(two, "Surgery")
		assertEquals("Surgery", lib.subjectOf(three))
		assertNull(lib.renameSubject("Surgery", "Operations"))
		assertEquals("Operations", lib.subjectOf(one))
		assertEquals("Operations", lib.subjectOf(three))
		assertNotNull(lib.renameSubject("Operations", "Anatomy"))
		lib.moveTo(three, "Operations")
		assertEquals("Surgery", three.subject)
	}

	@Test fun theEraserFindsWholeStrokes() {
		val e = opened(Notebooks.create(folder, "Rub", 0))
		assertNotNull(wait<List<Annot>?> { d -> e.addInk(0, floatArrayOf(50f, 50f, 150f, 50f), 0xFF000000.toInt(), 2f, 1f) { l, _ -> d(l) } })
		assertNotNull(wait<List<Annot>?> { d -> e.addInk(0, floatArrayOf(50f, 200f, 150f, 200f), 0xFF000000.toInt(), 2f, 1f) { l, _ -> d(l) } })
		val list = e.notes()
		assertEquals(1, Hits.rubbed(list, floatArrayOf(100f, 30f, 100f, 51f), 4f).size)
		assertEquals(0, Hits.rubbed(list, floatArrayOf(100f, 100f), 4f).size)
	}

	@Test fun pagesDraggedTogetherLandWhereTheyWereDropped() {
		assertEquals(listOf(1, 2, 0, 3), PageOps.moved(4, listOf(0), 2))
		assertEquals(listOf(3, 0, 1, 2), PageOps.moved(4, listOf(3), 0))
		assertEquals(listOf(1, 3, 0, 2, 4), PageOps.moved(5, listOf(2, 0), 3))
		assertEquals(listOf(0, 1, 2), PageOps.moved(3, listOf(0, 1), 1))
	}

	@Test fun anOriginalStaysAsItIsWhenItsPagesAreMovedInACopy() {
		val f = pdf(100f to 100f, 200f to 100f, 300f to 100f)
		val before = f.readBytes()
		val e = opened(f, engine)
		edit { e.addNote(2, 10f, 10f, -1, "third", TextStyle(), "Note", emptyList(), onDone = it) }
		val out = File(folder, "mine.pdf")
		assertEquals(null, wait<String?> { e.saveArranged(listOf(2, 0, 1), out, it) }, e.logText())
		assertTrue(before.contentEquals(f.readBytes()))
		assertEquals(3, e.pageCount)
		val copy = opened(out)
		wait<Unit> { done -> copy.measurePages { if (copy.widths.toList() == listOf(300f, 100f, 200f)) done(Unit) } }
		assertEquals("third", copy.notes(0).single().text)
		assertTrue(wait<String?> { e.saveArranged(listOf(0), f, it) } != null)
		assertTrue(folder.list()!!.none { it.startsWith(".") })
		copy.close()
	}

	@Test fun aBookKnowsWhichNotebooksSuitIt() {
		val lib = library()
		fun book(name: String, s: String) = lib.add(File(folder, name)).apply { words = ""; subject = s }
		val heart = book("Heart.pdf", "Physiology")
		val lung = book("Lung.pdf", "Physiology")
		val bones = book("Bones.pdf", "Anatomy")
		val nbs = listOf("a", "b", "c", "Physiology").map { File(folder, "nb/$it.pdf") }
		lib.notebook(nbs[0]).book = heart.path
		lib.notebook(nbs[1]).book = heart.path
		lib.notebook(nbs[2]).book = bones.path
		lib.notebook(nbs[3]).shared = true
		heart.notebook = nbs[1].canonicalPath
		fun of(b: Book) = lib.notebooksFor(b, nbs) { "" }.map { it.nameWithoutExtension }
		assertEquals(listOf("b", "a", "Physiology"), of(heart))
		assertEquals(listOf("Physiology"), of(lung))
		assertEquals(listOf("c"), of(bones))
		lib.setMade(heart.file)
		lib.save()
		assertTrue(library().isMade(heart.file) && !library().isMade(lung.file))
	}
}
