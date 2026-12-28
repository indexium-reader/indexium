package com.indexium.linux.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.indexium.linux.core.Library
import com.indexium.linux.core.PagePicture
import com.indexium.linux.core.PdfEngine
import java.awt.Cursor
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.system.exitProcess

fun main(args: Array<String>) {
	if (args.firstOrNull() == "--check") exitProcess(check(args.getOrNull(1)))
	val settings = Settings(File(Places.config, "settings.json"))
	val app = AppState(settings, Library(File(Places.data, "library.json"), File(Places.cache, "covers")))
	app.restore()
	args.filter { !it.startsWith("-") }.forEach { app.open(File(it)) }
	application {
		var penTest by remember { mutableStateOf(false) }
		val state = rememberWindowState(size = DpSize(settings.windowWidth.dp, settings.windowHeight.dp))
		Window(
			onCloseRequest = {
				settings.windowWidth = state.size.width.value
				settings.windowHeight = state.size.height.value
				app.quit(::exitApplication)
			},
			state = state,
			title = app.book?.let { "${it.title} - Indexium" } ?: "Indexium",
			icon = remember { ImageIO.read(AppState::class.java.getResource("/indexium.png")).toPainter() },
			onPreviewKeyEvent = { e -> app.quiet && shortcut(e, app) },
			onKeyEvent = { e -> app.quiet && escape(e, app) }
		) {
			DisposableEffect(window) {
				Pen.sideErases = { app.tools.sideErases }
				Pen.used = { if (!settings.penSeen) settings.penSeen = true }
				Pen.attach(window)
				onDispose { Pen.detach(window) }
			}
			val dark = when (settings.theme) { Theme.SYSTEM -> isSystemInDarkTheme(); Theme.LIGHT -> false; Theme.DARK -> true }
			LaunchedEffect(dark) { app.usualLook { settings.dark = dark }; Files.dark = dark }
			LaunchedEffect(app.fullScreen) { state.placement = if (app.fullScreen) WindowPlacement.Fullscreen else WindowPlacement.Floating }
			Look(dark, settings.textSize) {
				Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
					Screen(app)
					Dialogs(app) { penTest = true }
					PreviewWindow(app)
				}
			}
		}
		if (penTest) PenTestWindow { penTest = false }
	}
}

/** `--check file.pdf`: opens the file and draws its first page without a window. The build uses it to test the package. */
private fun check(path: String?): Int {
	if (path == null) { System.err.println("usage: --check file.pdf"); return 2 }
	val engine = PdfEngine(Runnable::run)
	val opened = CompletableFuture<PdfEngine.OpenResult>()
	engine.open(File(path)) { opened.complete(it) }
	val r = opened.get(30, TimeUnit.SECONDS)
	if (r !is PdfEngine.OpenResult.Opened) { System.err.println("could not open: $r"); return 1 }
	val drawn = CompletableFuture<PagePicture?>()
	engine.render(0, 800) { drawn.complete(it) }
	val p = drawn.get(30, TimeUnit.SECONDS)
	if (p == null) { System.err.println("could not draw:\n${engine.logText()}"); return 1 }
	println("ok: ${r.pages} pages, first page drawn at ${p.width}x${p.height}")
	return 0
}

/** Keys that work everywhere in the window, also while typing in a field. */
private fun shortcut(e: KeyEvent, app: AppState): Boolean {
	if (e.key == Key.Spacebar) app.spaceHeld = e.type == KeyEventType.KeyDown
	if (e.type != KeyEventType.KeyDown) return false
	if (e.key == Key.Escape) OpenMenu.close?.let { it(); return true }
	val doc = app.active
	if (e.isCtrlPressed) when (e.key) {
		Key.O -> Files.choosePdfs().forEach { app.open(it) }
		Key.W -> app.book?.let(app::closeTab)
		Key.Tab -> {
			val all = listOf<DocState?>(null) + app.tabs
			app.show(all[(all.indexOf(app.book) + if (e.isShiftPressed) -1 else 1).mod(all.size)])
		}
		else -> return doc != null && forDoc(e, app, doc)
	} else if (e.isAltPressed && doc != null) when (e.key) {
		Key.DirectionLeft -> doc.goBack()
		Key.DirectionRight -> doc.goBack(forward = true)
		else -> return false
	} else when (e.key) {
		Key.F8 -> if (app.book != null) app.toggleNotebook()
		Key.F11 -> if (app.book != null) app.fullScreen = !app.fullScreen
		Key.F9 -> app.panel = if (app.panel == null) Panel.CONTENTS else null
		Key.F3 -> { app.panel = Panel.SEARCH; app.search.step(if (e.isShiftPressed) -1 else 1) }
		else -> return false
	}
	return true
}

/** Esc lets go of one thing at a time. Open menus are closed in [shortcut]. */
private fun escape(e: KeyEvent, app: AppState): Boolean {
	if (e.type != KeyEventType.KeyDown || e.key != Key.Escape) return false
	val doc = app.active
	if (doc?.typing != null) app.finishTyping()
	else if (app.tools.tool != Tool.SELECT) app.tools.tool = Tool.SELECT
	else if (doc?.textSel != null || doc?.selected != null || doc?.area != null) doc.clearSelection()
	else if (app.panel != null) app.panel = null
	else app.fullScreen = false
	return true
}

private fun forDoc(e: KeyEvent, app: AppState, doc: DocState): Boolean {
	when (e.key) {
		Key.S -> if (e.isShiftPressed) app.saveAs(doc) else { app.finishTyping(); doc.save { if (it == null) app.say("Saved") } }
		Key.F -> app.panel = Panel.SEARCH
		Key.Equals, Key.Plus, Key.NumPadAdd -> doc.zoomBy(1.2f)
		Key.Minus, Key.NumPadSubtract -> doc.zoomBy(1 / 1.2f)
		Key.One -> doc.zoomTo(doc.actualSize)
		Key.Zero -> doc.fitTo(DocState.Fit.WIDTH)
		else -> return false
	}
	return true
}

/** Keys for the page. Not window-wide, so they still work as usual while typing in a field. */
private fun pageKey(e: KeyEvent, app: AppState): Boolean {
	val doc = app.active ?: return false
	if (e.type != KeyEventType.KeyDown || e.isAltPressed || doc.typing != null) return false
	if (e.isCtrlPressed) {
		when (e.key) {
			Key.Z -> doc.undo(redo = e.isShiftPressed)
			Key.Y -> doc.undo(redo = true)
			Key.C -> if (doc.textSel != null) { Files.copy(doc.selectedText); app.say("Copied") }
				else doc.selectedNote?.let { Files.copy(doc.wordsOf(doc.selected!!.first, it)); app.say("Copied") }
			Key.V -> app.paste(doc)
			Key.D -> doc.selectedNote?.let { app.duplicate(doc, doc.selected!!.first, it) }
			Key.MoveHome -> doc.jump(0)
			Key.MoveEnd -> doc.jump(Int.MAX_VALUE)
			else -> return false
		}
		return true
	}
	when (e.key) {
		Key.DirectionDown -> doc.scrollBy(0f, 60f)
		Key.DirectionUp -> doc.scrollBy(0f, -60f)
		Key.DirectionLeft -> if (doc.mode == Layout.SINGLE) doc.goToPage(doc.currentPage - 1) else doc.scrollBy(-60f, 0f)
		Key.DirectionRight -> if (doc.mode == Layout.SINGLE) doc.goToPage(doc.currentPage + 1) else doc.scrollBy(60f, 0f)
		Key.PageDown -> doc.pageDown()
		Key.PageUp -> doc.pageDown(up = true)
		Key.Spacebar -> doc.pageDown(up = e.isShiftPressed)
		Key.MoveHome -> doc.jump(0)
		Key.MoveEnd -> doc.jump(Int.MAX_VALUE)
		Key.Delete, Key.Backspace -> app.delete(doc)
		Key.Enter -> doc.selectedNote?.let { app.editNote(doc, doc.selected!!.first, it) }
		Key.H -> app.tools.tool = Tool.MARK
		Key.P -> app.tools.tool = Tool.PEN
		Key.M -> app.tools.tool = Tool.MARKER
		Key.E -> app.tools.tool = Tool.ERASER
		Key.N -> app.tools.tool = Tool.NOTE
		Key.T -> app.tools.tool = Tool.TYPE
		Key.B -> app.tools.tool = Tool.TEXT
		Key.A -> app.tools.tool = Tool.AREA
		else -> return false
	}
	return true
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Screen(app: AppState) {
	val drop = remember(app) {
		object : DragAndDropTarget {
			override fun onDrop(event: DragAndDropEvent): Boolean {
				val t = event.awtTransferable
				if (!t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return false
				val files = (t.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>().filter { it.name.endsWith(".pdf", true) }
				if (app.book == null && files.size > 1) app.addBooks(files) else files.forEach { app.open(it) }
				return files.isNotEmpty()
			}
		}
	}
	Box(Modifier.fillMaxSize().dragAndDropTarget({ true }, drop)) {
		Column {
			val doc = app.book
			if (!app.fullScreen || doc == null) TabBar(app)
			if (doc == null) LibraryView(app) else {
				val active = app.active ?: doc
				Desk(app, doc, active, Modifier.weight(1f))
				if (!app.fullScreen) PageBar(app, active.takeIf { it !== app.notebook } ?: doc)
			}
		}
		app.message?.let {
			Surface(Modifier.align(Alignment.BottomCenter).padding(24.dp), RoundedCornerShape(10.dp), MaterialTheme.colorScheme.inverseSurface, MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 6.dp) {
				Text(it, Modifier.padding(16.dp, 10.dp))
			}
		}
		app.dragging?.let {
			Surface(Modifier.offset { IntOffset(it.x.roundToInt() + 12, it.y.roundToInt() + 12) }, RoundedCornerShape(8.dp), MaterialTheme.colorScheme.primary) {
				Text(if (app.notebook == null || app.notebookHidden) "Open the notebook first (F8)" else "Let go over the notebook", Modifier.padding(10.dp, 6.dp))
			}
		}
	}
}

/** The book, with the side panel, and the notebook where the user wants it. */
@Composable
private fun Desk(app: AppState, book: DocState, active: DocState, modifier: Modifier) {
	val focus = remember { FocusRequester() }
	var size by remember { mutableStateOf(IntSize(1, 1)) }
	val s = app.settings
	val nb = app.notebook
	val shown = nb?.takeIf { !app.notebookHidden }
	val place = if (shown == null) null else s.notebookPlace
	@Composable fun pane() = NotebookPane(app, shown!!, onMove = {
		s.floatX = (s.floatX + it.x / size.width).coerceIn(0f, maxOf(0f, 1f - s.floatWidth))
		s.floatY = (s.floatY + it.y / size.height).coerceIn(0f, maxOf(0f, 1f - s.floatHeight))
	}, onResize = {
		s.floatWidth = (s.floatWidth + it.x / size.width).coerceIn(0.25f, 1f - s.floatX)
		s.floatHeight = (s.floatHeight + it.y / size.height).coerceIn(0.3f, 1f - s.floatY)
	})
	Row(modifier.fillMaxWidth().padding(horizontal = if (app.fullScreen) 0.dp else 8.dp), Arrangement.spacedBy(8.dp)) {
		if (!app.fullScreen) ToolRail(app)
		SidePanel(app, active)
		Box(Modifier.weight(1f).fillMaxHeight().onSizeChanged { size = it }.focusRequester(focus).onKeyEvent { pageKey(it, app) }.focusable()) {
			val beside = if (place == Place.RIGHT) s.notebookShare.coerceIn(0.2f, 0.75f) else 0f
			val below = if (place == Place.BELOW) s.notebookShareBelow.coerceIn(0.2f, 0.75f) else 0f
			Box(Modifier.fillMaxWidth(1f - beside).fillMaxHeight(1f - below)) {
				Framed(!app.fullScreen) { Document(app, book) }
			}
			when (place) {
				Place.RIGHT -> Row(Modifier.align(Alignment.CenterEnd).fillMaxWidth(beside).fillMaxHeight()) {
					Grip(Modifier.width(8.dp).fillMaxHeight(), Cursor.E_RESIZE_CURSOR) { s.notebookShare = (s.notebookShare - it.x / size.width).coerceIn(0.2f, 0.75f) }
					Box(Modifier.weight(1f)) { Framed(true) { pane() } }
				}
				Place.BELOW -> Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(below)) {
					Grip(Modifier.height(8.dp).fillMaxWidth(), Cursor.N_RESIZE_CURSOR) { s.notebookShareBelow = (s.notebookShareBelow - it.y / size.height).coerceIn(0.2f, 0.75f) }
					Box(Modifier.weight(1f)) { Framed(true) { pane() } }
				}
				Place.FLOAT -> Surface(
					Modifier.offset { IntOffset((s.floatX * size.width).roundToInt(), (s.floatY * size.height).roundToInt()) }.fillMaxWidth(s.floatWidth.coerceIn(0.25f, 1f)).fillMaxHeight(s.floatHeight.coerceIn(0.3f, 1f)),
					RoundedCornerShape(16.dp), MaterialTheme.colorScheme.surface, shadowElevation = 18.dp, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
				) { pane() }
				null -> if (nb != null) NotebookBubble(app, nb, Modifier.align(Alignment.BottomEnd).padding(24.dp, 18.dp))
			}
			ToolOptions(app, Modifier.align(Alignment.TopCenter).padding(12.dp, 10.dp))
		}
	}
	// Keys go to the page again after a dialog, a tool or a field had them.
	LaunchedEffect(book, app.active, app.quiet, app.tools.tool, app.active?.selected, app.active?.textSel?.page, app.panel, active.typing == null) {
		if (app.quiet && app.panel != Panel.SEARCH && book.typing == null && nb?.typing == null) focus.requestFocus()
	}
}

/** Pages with soft corners and a fine edge, like the panels around them. */
@Composable
private fun Framed(on: Boolean, content: @Composable () -> Unit) = Box(
	Modifier.fillMaxSize().then(if (on) RoundedCornerShape(14.dp).let { Modifier.clip(it).border(1.dp, MaterialTheme.colorScheme.outlineVariant, it) } else Modifier)
) { content() }

/** The edge between the book and the notebook. */
@Composable
private fun Grip(modifier: Modifier, cursor: Int, onDrag: (Offset) -> Unit) = Box(
	modifier.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursor))).pointerInput(Unit) { detectDragGestures { c, by -> c.consume(); onDrag(by) } },
	Alignment.Center
) { Box(Modifier.size(if (cursor == Cursor.E_RESIZE_CURSOR) 3.dp else 40.dp, if (cursor == Cursor.E_RESIZE_CURSOR) 40.dp else 3.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), RoundedCornerShape(2.dp))) }

@Composable
fun Document(app: AppState, doc: DocState) {
	val ground = doc.colour.ground.let { if (it == Color.Unspecified) MaterialTheme.colorScheme.background else it }
	Box(Modifier.fillMaxSize().background(ground), Alignment.Center) {
		when (val s = doc.status) {
			DocState.Status.Ready -> PageView(doc, app, Modifier.fillMaxSize()) { SelectionBar(app, doc) }
			DocState.Status.Opening -> Text("Opening…")
			is DocState.Status.Password -> PasswordDialog(doc.title, s.wrong, onOk = doc::authenticate, onCancel = { if (doc === app.notebook) app.closeNotebook() else app.closeTab(doc) })
			is DocState.Status.Failed -> Nothing("This file could not be opened", s.error)
		}
	}
}
