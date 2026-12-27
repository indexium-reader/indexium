package com.indexium.linux.app

import java.io.File
import com.indexium.linux.core.prettyName
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indexium.linux.core.Annot
import com.indexium.linux.core.Hits
import com.indexium.linux.core.Obj
import kotlin.math.roundToInt

/** The one bar at the top: the open books, and what belongs to the book in front. */
@Composable
fun TabBar(app: AppState) = Row(Modifier.fillMaxWidth().height(52.dp).padding(8.dp, 0.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
	Tab("Library", app.book == null, Icons.LIBRARY, { app.show(null) })
	Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
		for (d in app.tabs) Tab((if (d.dirty) "• " else "") + d.title, app.book === d, if (d.isNotebook) Icons.NOTEBOOK else null, { app.show(d) }) { app.closeTab(d) }
		IconBtn(Icons.PLUS, "Open a PDF (Ctrl+O)", size = 32.dp) { Files.choosePdfs().forEach { app.open(it) } }
	}
	val book = app.book
	if (book != null) BookButtons(app, book, app.active ?: book)
	IconBtn(Icons.SETTINGS, "Settings") { app.dialog = Dialog.Settings() }
}

@Composable
private fun Tab(title: String, on: Boolean, icon: String?, onClick: () -> Unit, onClose: (() -> Unit)? = null) = Row(
	Modifier.height(36.dp).clip(RoundedCornerShape(10.dp))
		.background(if (on) MaterialTheme.colorScheme.surface else Color.Transparent)
		.border(1.dp, if (on) MaterialTheme.colorScheme.outlineVariant else Color.Transparent, RoundedCornerShape(10.dp))
		.clickable(onClick = onClick).padding(start = 12.dp, end = if (onClose == null) 12.dp else 6.dp),
	verticalAlignment = Alignment.CenterVertically
) {
	val colour = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
	if (icon != null) { Glyph(icon, size = 17.dp, tint = colour); Spacer(Modifier.width(7.dp)) }
	Text(title, Modifier.widthIn(max = 220.dp), colour, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
	if (onClose != null) { Spacer(Modifier.width(4.dp)); IconBtn(Icons.CLOSE, "Close (Ctrl+W)", size = 22.dp, tint = colour, onClick = onClose) }
}

/** Finding the way in a book, undo, its notebook, and the rest. */
@Composable
private fun BookButtons(app: AppState, book: DocState, doc: DocState) {
	IconBtn(Icons.BACK, "Back to where you were (Alt+Left)", enabled = doc.canGoBack) { doc.goBack() }
	IconBtn(Icons.UNDO, "Undo (Ctrl+Z)") { app.finishTyping(); doc.undo() }
	IconBtn(Icons.REDO, "Redo (Ctrl+Shift+Z)") { doc.undo(redo = true) }
	Divider()
	@Composable fun panel(p: Panel, icon: String, hint: String) = IconBtn(icon, hint, app.panel == p) { app.panel = if (app.panel == p) null else p }
	panel(Panel.CONTENTS, Icons.LIST, "Contents (F9)")
	panel(Panel.PAGES, Icons.PAGES, "Pages: go to, select, copy")
	panel(Panel.NOTES, Icons.NOTES, "All notes in this PDF")
	panel(Panel.SEARCH, Icons.SEARCH, "Search (Ctrl+F)")
	Divider()
	if (book.isNotebook) Pill(Icons.BOOK, "Its book", "Open the book this notebook belongs to", false) { app.backToBook(book) }
	else Pill(Icons.NOTEBOOK, "Notebook", "Notebook beside the book (F8)", app.notebook != null && !app.notebookHidden) { app.toggleNotebook() }
	MenuBtn(Icons.MORE, "More") { close ->
		if (book.isNotebook) { NotebookMenu(app, book, close); HorizontalDivider() }
		MenuItem("Save now (Ctrl+S)") { close(); app.finishTyping(); doc.save { if (it == null) app.say("Saved") } }
		MenuItem("Save a copy…") { close(); app.saveAs(doc) }
		MenuItem("Save pages with notes…") { close(); app.exportNoted(doc) }
		MenuItem("Paste on the page", Icons.PASTE) { close(); app.paste(doc) }
		MenuItem("Show in folder", Icons.FOLDER) { close(); app.showInFolder(doc.file) }
		HorizontalDivider()
		MenuItem("Close this PDF (Ctrl+W)") { close(); app.closeTab(book) }
		MenuItem("Close all tabs") { close(); app.closeAll() }
	}
}

@Composable
private fun Pill(icon: String, name: String, hint: String, on: Boolean, onClick: () -> Unit) = Hint(hint) {
	val colour = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
	Row(
		Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer)
			.clickable(onClick = onClick).padding(horizontal = 14.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically
	) { Glyph(icon, size = 18.dp, tint = colour); Text(name, color = colour, style = MaterialTheme.typography.labelLarge) }
}

/** The tools, down the left side. They scroll in a low window. */
@Composable
fun ToolRail(app: AppState) = Card(Modifier.fillMaxHeight()) {
	val names = app.settings.toolNames
	Column(Modifier.verticalScroll(rememberScrollState()).padding(5.dp), Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally) {
		for (t in Tool.entries) {
			// Typing on the page is a click in a notebook, and the right button or T in a book.
			if (t == Tool.TYPE) continue
			if (t == Tool.NOTE || t == Tool.MARK || t == Tool.AREA) HorizontalDivider(Modifier.width(28.dp).padding(vertical = 2.dp))
			ToolBtn(t.icon, t.label, t.hint + (t.key?.let { " ($it)" } ?: ""), app.tools.tool == t, names) { app.finishTyping(); app.tools.tool = t }
		}
	}
}

@Composable
private fun Divider() = VerticalDivider(Modifier.padding(6.dp, 0.dp).height(22.dp))

/** An icon with its name under it. */
@Composable
private fun ToolBtn(icon: String, name: String, hint: String, on: Boolean, named: Boolean, onClick: () -> Unit) {
	if (!named) return IconBtn(icon, if (hint.startsWith(name)) hint else "$name: $hint", on, onClick = onClick)
	val colour = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
	Hint(hint) {
		Column(
			Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
				.clickable(onClick = onClick).width(68.dp).padding(0.dp, 5.dp),
			Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally
		) {
			Glyph(icon, null, tint = colour)
			Text(name, color = colour, maxLines = 1, style = MaterialTheme.typography.labelSmall.copy(lineHeight = 15.sp))
		}
	}
}

@Composable
fun MenuText(text: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.(() -> Unit) -> Unit) {
	var open by remember { mutableStateOf(false) }
	Box {
		TextButton({ open = true }) { Text(text, maxLines = 1) }
		Menu(open, { open = false }) { content { open = false } }
	}
}

/** The page number, which can be typed over. */
@Composable
fun PageField(doc: DocState) = Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
	val count = doc.layout?.count ?: 0
	var typed by remember(doc) { mutableStateOf<String?>(null) }
	val style = MaterialTheme.typography.bodyMedium.copy(color = LocalContentColor.current, textAlign = androidx.compose.ui.text.style.TextAlign.End)
	BasicTextField(
		typed ?: "${doc.currentPage + 1}", { t -> typed = t.filter(Char::isDigit).take(6) },
		Modifier.width(48.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface).padding(6.dp, 5.dp).onPreviewKeyEvent {
			if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) { typed?.toIntOrNull()?.let { n -> doc.jump(n - 1) }; typed = null; true } else false
		},
		textStyle = style, singleLine = true, cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)
	)
	Text(" / $count", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
}

/** How the tool in hand is set: colour, width and kind. It floats over the page, so the page does not jump when a tool is taken. */
@Composable
fun ToolOptions(app: AppState, modifier: Modifier) {
	val tools = app.tools
	val t = tools.tool
	if (t == Tool.SELECT) return
	Card(modifier, lift = 8.dp, corner = 22.dp) {
		Row(Modifier.height(42.dp).horizontalScroll(rememberScrollState()).padding(14.dp, 0.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
			if (!t.coloured && t != Tool.ERASER && t != Tool.STAMP) Text(t.hint, style = MaterialTheme.typography.bodySmall, maxLines = 1)
			if (t == Tool.MARK) for (k in MarkKind.entries) Choice(k.label, tools.mark == k) { tools.mark = k }
			if (t == Tool.SHAPE) for (k in ShapeKind.entries) Choice(k.label, tools.shape == k) { tools.shape = k }
			if (t == Tool.STAMP) {
				app.settings.stamps.forEachIndexed { i, s -> Choice(s.label, tools.stampIndex == i) { tools.stampIndex = i } }
				Choice("New stamp…", false) {
					app.dialog = Dialog.Ask("New stamp", "Words", "", "Add") { w ->
						if (w.isNotBlank()) { app.settings.stamps += Stamp(w.trim().take(40), app.settings.colours[2], 0); tools.stampIndex = app.settings.stamps.size - 1 }
					}
				}
			}
			if (t.coloured) Colours(app.settings, tools.colour()) { tools.colour(t, it) }
			if (t == Tool.PEN || t == Tool.MARKER || t == Tool.SHAPE) {
				Text("Width", style = MaterialTheme.typography.bodySmall)
				Slider(tools.width, { tools.width = it }, Modifier.width(130.dp).height(28.dp), valueRange = tools.widths)
			}
			if (t == Tool.ERASER) { Choice("Whole lines", app.settings.eraseWhole) { app.settings.eraseWhole = true }; Choice("Only what it touches", !app.settings.eraseWhole) { app.settings.eraseWhole = false } }
			if (t in KEPT) {
				for (l in app.settings.looks) LookChip(app, l)
				if (tools.look !in app.settings.looks) Choice("+ Keep this one", false) { app.settings.looks = (app.settings.looks + tools.look).takeLast(12) }
			}
			IconBtn(Icons.CLOSE, "Let go of the tool (Esc)", size = 28.dp) { tools.tool = Tool.SELECT }
		}
	}
}

private val KEPT = setOf(Tool.MARK, Tool.PEN, Tool.MARKER, Tool.SHAPE)

/** A pen, marker or shape kept for one click. The right button takes it off the list. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun LookChip(app: AppState, l: Look) {
	val on = app.tools.look == l
	val kind = when (l.tool) { Tool.MARK -> MarkKind.entries.getOrNull(l.kind)?.label; Tool.SHAPE -> ShapeKind.entries.getOrNull(l.kind)?.label; else -> null }
	Hint((kind ?: l.tool.label) + " (right-click removes it)") {
		Row(
			Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else MaterialTheme.colorScheme.background)
				.onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { if (it.button == androidx.compose.ui.input.pointer.PointerButton.Secondary) app.settings.looks -= l }
				.clickable { app.tools.take(l) }.padding(7.dp, 3.dp),
			Arrangement.spacedBy(4.dp), Alignment.CenterVertically
		) {
			Glyph(l.tool.icon, size = 15.dp)
			val thick = if (l.width == 0f) 9f else (3f + l.width).coerceAtMost(14f)
			Box(Modifier.width(16.dp).height(thick.dp).clip(RoundedCornerShape(7.dp)).background(Color(l.colour)))
		}
	}
}

@Composable
fun Choice(label: String, on: Boolean, onClick: () -> Unit) = Text(
	label, Modifier.clip(RoundedCornerShape(9.dp)).background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
		.clickable(onClick = onClick).padding(10.dp, 6.dp),
	if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge, maxLines = 1
)

/** The buttons beside selected words, a selected note or an area. */
@Composable
fun BoxScope.SelectionBar(app: AppState, doc: DocState) {
	val sel = doc.textSel
	val note = doc.selectedNote
	val area = doc.area
	if (app.tools.tool != Tool.SELECT || doc.layout == null || app.dialog is Dialog.Write) return
	val where: Rect = when {
		sel != null -> {
			if (sel.page !in doc.visible) return
			val r = doc.selectedQuads.map { q -> Rect(doc.toView(sel.page, minOf(q[0], q[4]), minOf(q[1], q[3])), doc.toView(sel.page, maxOf(q[2], q[6]), maxOf(q[5], q[7]))) }
			if (r.isEmpty()) return
			Rect(r.minOf { it.left }, r.minOf { it.top }, r.maxOf { it.right }, r.maxOf { it.bottom })
		}
		note != null -> doc.selected!!.first.let { if (it !in doc.visible) return; doc.toView(it, Hits.box(note)) }
		area != null -> if (area.first !in doc.visible) return else doc.toView(area.first, area.second)
		else -> return
	}
	var size by remember { mutableStateOf(IntSize.Zero) }
	val replies = if (note == null) emptyList() else doc.notes[doc.selected!!.first].orEmpty().filter { it.replyTo == note.id }
	val card = note != null && (note.isNote || (note.isMarkup && (note.contents.isNotBlank() || note.pics > 0 || replies.isNotEmpty())))
	Surface(
		Modifier.align(Alignment.TopStart).offset {
			val gap = 10.dp.roundToPx()
			// A card stands beside its note where there is room, so that the page above stays readable.
			val beside = if (!card) null else listOf(where.right + gap, where.left - gap - size.width).firstOrNull { it >= 4 && it + size.width + 14 <= doc.view.width }
			if (beside != null) return@offset IntOffset(beside.roundToInt(), where.top.roundToInt().coerceIn(4, maxOf(4, doc.view.height.toInt() - size.height - 8)))
			val above = where.top - size.height - gap
			val y = when {
				above >= 0 -> above
				where.bottom + gap + size.height < doc.view.height -> where.bottom + gap
				else -> 4f
			}
			IntOffset((where.center.x - size.width / 2).roundToInt().coerceIn(4, maxOf(4, doc.view.width.toInt() - size.width - 14)), y.roundToInt())
		}.onSizeChanged { size = it },
		shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 10.dp, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
	) {
		if (card) NoteCard(app, doc, doc.selected!!.first, note!!, replies)
		else Column(Modifier.padding(4.dp, 2.dp)) {
		Row(verticalAlignment = Alignment.CenterVertically) {
			when {
				sel != null -> TextButtons(app, doc, sel.page)
				note != null -> NoteButtons(app, doc, doc.selected!!.first, note)
				else -> {
					IconBtn(Icons.COPY, "Copy as a picture") { app.picture(doc, area!!) { Files.copy(it); app.say("Copied") }; doc.clearSelection() }
					ToNotebook(app, doc)
				}
			}
		}
		if (note != null && !note.isPicture && note.pics > 0) NotePictures(app, doc, doc.selected!!.first, note.id, note.pics)
		}
	}
}

@Composable
private fun TextButtons(app: AppState, doc: DocState, page: Int) {
	fun mark(kind: MarkKind, c: Int) { app.mark(doc, page, doc.selectedQuads, kind, c); doc.clearSelection() }
	Colours(app.settings, null, ink = false) { mark(MarkKind.HIGHLIGHT, it) }
	IconBtn(Icons.UNDERLINE, "Underline") { mark(MarkKind.UNDERLINE, app.tools.colour(Tool.MARK)) }
	IconBtn(Icons.STRIKE, "Strike through") { mark(MarkKind.STRIKE, app.tools.colour(Tool.MARK)) }
	IconBtn(Icons.NOTE, "Highlight with a note") { app.markWithNote(doc) }
	IconBtn(Icons.COPY, "Copy (Ctrl+C)") { Files.copy(doc.selectedText); doc.clearSelection() }
	MenuBtn(Icons.MORE, "More") { close ->
		MenuItem("Squiggle under it") { close(); mark(MarkKind.SQUIGGLY, app.tools.colour(Tool.MARK)) }
		MenuItem("Note with an arrow to this", Icons.ARROW) { close(); app.noteWithArrow(doc) }
		MenuItem("Text box with an arrow to this", Icons.TEXTBOX) { close(); app.textWithArrow(doc) }
		MenuItem("Copy a link to this place", Icons.LINK) { close(); app.copyLink(doc, page, doc.selectedQuads.firstOrNull()?.get(1) ?: 0f); doc.clearSelection() }
		MenuItem("Search for this", Icons.SEARCH) { close(); val q = doc.selectedText; app.panel = Panel.SEARCH; app.search.start(doc, q.replace('\n', ' ').take(100)) }
	}
	ToNotebook(app, doc)
}

@Composable
fun NoteButtons(app: AppState, doc: DocState, page: Int, a: Annot, card: Boolean = false) {
	val picture = a.isPicture
	if (picture) IconBtn(Icons.FULL, "See it large (click the picture)") { app.showPicture(doc, page, a) }
	if (!picture && !a.isAttachment && !card) Colours(app.settings, a.color) { app.recolour(doc, page, a, it) }
	if (!picture && !a.isAttachment && !a.isInk && !a.isShape) IconBtn(Icons.EDIT, "Edit (double click)") { app.editNote(doc, page, a) }
	if (a.isMarkup || a.isNote) IconBtn(Icons.REPLY, "Reply") { app.reply(doc, page, a) }
	if (a.isNote || a.obj?.isText == true) IconBtn(Icons.ARROW, "Arrow: straight, bent, curved, none") { app.nextArrow(doc, page, a) }
	a.link?.let { l -> IconBtn(Icons.LINK, if (l.isWeb) l.url.take(80) else "Go to ${l.chip(null)}") { app.follow(l) } }
	if (a.isAttachment) IconBtn(Icons.CLIP, "Save “${a.fileName}”") { doc.engine?.openAttachment(page, a.id, app::saveAttached) }
	a.files.forEachIndexed { i, f -> IconBtn(Icons.CLIP, "Save “$f”") { doc.engine?.openNoteFile(page, a.id, i, app::saveAttached) } }
	if (a.isMarkup || a.text.isNotBlank()) IconBtn(Icons.COPY, "Copy the words") { Files.copy(doc.wordsOf(page, a)); app.say("Copied") }
	if (a.isObj) IconBtn(Icons.PLUS, "Duplicate") { app.duplicate(doc, page, a) }
	if (a.isMarkup || a.isNote || a.obj?.kind == Obj.TEXTBOX) ToNotebook(app, doc)
	if (!card) IconBtn(Icons.TRASH, "Delete (Del)") { app.delete(doc) }
}

/** Click it to add to the notebook, or drag it to the place in the notebook where it should go. */
@Composable
private fun ToNotebook(app: AppState, doc: DocState) {
	if (doc === app.notebook) return
	var list by remember(doc) { mutableStateOf<List<File>?>(null) }
	fun send(f: File) { list = null; app.selectionToNotebook(doc, f) }
	fun click() {
		val fit = app.notebooksFor(doc)
		when (fit.size) { 0 -> app.dialog = Dialog.PickNotebook(::send); 1 -> send(fit[0]); else -> list = fit }
	}
	var at by remember { mutableStateOf(Offset.Zero) }
	Box(
		Modifier.onGloballyPositioned { at = it.positionInWindow() }.pointerInput(doc) {
			detectDragGestures(
				onDragStart = { app.dragging = at + it },
				onDrag = { change, _ -> change.consume(); app.dragging = at + change.position },
				onDragCancel = { app.dragging = null },
				onDragEnd = {
					val end = app.dragging
					app.dragging = null
					val r = app.notebook?.inWindow
					if (end != null && r != null && r.contains(end) && !app.notebookHidden) app.selectionToNotebook(doc, app.notebook!!.file, end - r.topLeft)
				}
			)
		}
	) {
		IconBtn(Icons.NOTEBOOK, "To a notebook (click, or drag it there)", onClick = ::click)
		Menu(list != null, { list = null }) {
			val (shared, own) = list.orEmpty().partition { app.library.notebook(it).shared }
			@Composable fun part(title: String, files: List<File>) {
				if (files.isEmpty()) return
				Text(title, Modifier.padding(14.dp, 8.dp, 14.dp, 2.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
				for (f in files) MenuItem(prettyName(f.name) + if (app.notebook?.file == f && !app.notebookHidden) "  (on screen)" else "", if (app.library.notebook(f).shared) Icons.FOLDER else Icons.NOTEBOOK) { send(f) }
			}
			part("This book", own)
			part("Its subject", shared)
			HorizontalDivider(Modifier.padding(vertical = 4.dp))
			MenuItem("Another notebook…", Icons.LIST) { list = null; app.dialog = Dialog.PickNotebook(::send) }
			MenuItem("New notebook…", Icons.PLUS) { list = null; app.dialog = Dialog.NewNotebook(app.settings.subjectNotebooks, ::send) }
		}
	}
}
