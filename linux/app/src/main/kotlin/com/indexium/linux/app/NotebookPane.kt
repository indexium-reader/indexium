package com.indexium.linux.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.indexium.linux.core.Notebooks
import com.indexium.linux.core.Subjects
import com.indexium.linux.core.prettyName
import java.awt.Cursor
import java.io.File
import java.io.IOException

private val Place.icon get() = when (this) { Place.RIGHT -> Icons.BESIDE; Place.BELOW -> Icons.BELOW; Place.FLOAT -> Icons.FLOAT }

/** The notebook with its own bar above and pager below. [onMove] and [onResize] drag the floating window. */
@Composable
fun NotebookPane(app: AppState, nb: DocState, onMove: (Offset) -> Unit, onResize: (Offset) -> Unit) = Column(Modifier.fillMaxSize()) {
	val floating = app.settings.notebookPlace == Place.FLOAT
	val active = app.active === nb
	Surface(color = MaterialTheme.colorScheme.surface) {
		Row(
			Modifier.fillMaxWidth().then(
				if (floating) Modifier.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR))).pointerInput(Unit) { detectDragGestures { c, by -> c.consume(); onMove(by) } } else Modifier
			).padding(6.dp, 3.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			Box(Modifier.weight(1f)) { Hint("Choose another notebook") {
				Row(
					Modifier.pointerHoverIcon(PointerIcon.Default).clip(RoundedCornerShape(16.dp)).background(if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant)
						.clickable { app.dialog = Dialog.PickNotebook { app.openNotebook(it) } }.padding(10.dp, 6.dp),
					Arrangement.spacedBy(6.dp), Alignment.CenterVertically
				) {
					Glyph(Icons.NOTEBOOK, size = 18.dp, tint = MaterialTheme.colorScheme.primary)
					Text(nb.title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
					Glyph(Icons.DOWN, size = 14.dp)
				}
			} }
			Row(Modifier.pointerHoverIcon(PointerIcon.Default)) {
				MenuBtn(app.settings.notebookPlace.icon, "Where the notebook is") { close ->
					for (p in Place.entries) MenuItem(p.label, p.icon, checked = p == app.settings.notebookPlace) { app.settings.notebookPlace = p; close() }
				}
				IconBtn(Icons.MINUS, "Put away (F8)") { app.hideNotebook() }
				IconBtn(Icons.CLOSE, "Close the notebook") { app.closeNotebook() }
				MenuBtn(Icons.MORE, "Notebook menu") { close -> NotebookMenu(app, nb, close) }
			}
		}
	}
	HorizontalDivider()
	Box(Modifier.weight(1f).then(if (app.dragging?.let(nb.inWindow::contains) == true) Modifier.border(3.dp, MaterialTheme.colorScheme.primary) else Modifier)) { Document(app, nb) }
	HorizontalDivider()
	Surface(color = MaterialTheme.colorScheme.surface) {
		Row(Modifier.fillMaxWidth().padding(4.dp, 1.dp), verticalAlignment = Alignment.CenterVertically) {
			val n = nb.layout?.count ?: 0
			val at = nb.currentPage
			IconBtn(Icons.LEFT, "Page before", enabled = at > 0, size = 28.dp) { nb.goToPage(at - 1) }
			Text(if (n > 0) "Page ${at + 1} of $n" else "", style = MaterialTheme.typography.bodySmall)
			IconBtn(Icons.RIGHT, "Next page", enabled = at < n - 1, size = 28.dp) { nb.goToPage(at + 1) }
			IconBtn(Icons.PLUS, "Add a page after this one", enabled = n > 0, size = 28.dp) { app.addPage(nb) }
			Spacer(Modifier.weight(1f))
			IconBtn(Icons.MINUS, "Smaller", size = 28.dp) { nb.zoomBy(1 / 1.2f) }
			IconBtn(Icons.PLUS, "Larger", size = 28.dp) { nb.zoomBy(1.2f) }
			TextButton({ nb.fitTo(DocState.Fit.WIDTH) }, Modifier.height(28.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp, 0.dp)) { Text("Fit", style = MaterialTheme.typography.bodySmall) }
			if (floating) Box(
				Modifier.size(26.dp).pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR))).pointerInput(Unit) { detectDragGestures { c, by -> c.consume(); onResize(by) } },
				Alignment.Center
			) { Text("◢", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) }
		}
	}
}

/** What can be done with an open notebook, beside a book or in a tab. */
@Composable
fun NotebookMenu(app: AppState, nb: DocState, close: () -> Unit) {
	val beside = nb === app.notebook
	MenuItem("Rename…", Icons.EDIT) { close(); app.renameNotebook(nb.file) }
	MenuItem("Pages: move, copy, delete…", Icons.PAGES) { close(); app.focus(nb); app.panel = Panel.PAGES }
	MenuItem("Paste pages at the end", Icons.PASTE, enabled = app.copiedPages != null) { close(); app.pastePages(nb) }
	MenuItem("Delete this page", Icons.TRASH) { close(); app.deletePages(nb, listOf(nb.currentPage)) }
	HorizontalDivider()
	if (beside) MenuItem("Open as a tab", Icons.OPEN) { close(); app.notebookToTab() } else MenuItem("Back to its book", Icons.BOOK) { close(); app.backToBook(nb) }
	MenuItem("Save a copy…") { close(); app.saveAs(nb) }
	MenuItem("Show in folder", Icons.FOLDER) { close(); app.showInFolder(nb.file) }
	MenuItem("Notebook settings…", Icons.SETTINGS) { close(); app.dialog = Dialog.Settings(SettingsPage.NOTEBOOKS) }
	HorizontalDivider()
	MenuItem("Delete the notebook…", Icons.TRASH) { close(); app.deleteNotebook(nb.file) }
}

/** The notebooks to choose from: those for this book, shared ones, those of other books, and new ones. */
@Composable
fun PickNotebookDialog(app: AppState, d: Dialog.PickNotebook, shut: () -> Unit) {
	val here = app.book?.takeIf { !it.isNotebook }?.file?.path
	val own = app.ownNotebook()
	val now = app.notebook?.file ?: own
	val all = remember(app.libraryChanges) { app.notebooks() }
	fun info(f: File) = app.library.notebook(f)
	val mine = all.filter { !info(it).shared && (it == own || (here != null && info(it).book == here)) }
	val shared = all.filter { info(it).shared }
	val rest = all - mine.toSet() - shared.toSet()
	@Composable fun row(f: File) {
		val on = f == now
		Row(
			Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
				.border(1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
				.clickable { shut(); d.then(f) }.padding(12.dp, 6.dp),
			Arrangement.spacedBy(12.dp), Alignment.CenterVertically
		) {
			Glyph(if (info(f).shared) Icons.FOLDER else Icons.NOTEBOOK, tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
			Column(Modifier.weight(1f)) {
				Text(prettyName(f.name), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
				Text((if (on) "In use now · " else "") + aboutNotebook(app, f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
			}
			if (on) Glyph(Icons.CHECK, "in use", 18.dp, MaterialTheme.colorScheme.primary)
			MenuBtn(Icons.MORE, "Rename or delete") { close ->
				MenuItem("Rename…", Icons.EDIT) { close(); app.renameNotebook(f) }
				MenuItem("Delete…", Icons.TRASH) { close(); app.deleteNotebook(f) }
			}
		}
	}
	AlertDialog(
		shut, modifier = Modifier.width(520.dp), title = { Text(if (here != null) "Choose a notebook for this book" else "Choose a notebook", style = MaterialTheme.typography.titleLarge) },
		text = {
			Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
				Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
					@Composable fun make(label: String, icon: String, shared: Boolean) = Row(
						Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
							.clickable { app.dialog = Dialog.NewNotebook(shared, d.then) }.padding(12.dp, 12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically
					) { Glyph(icon, tint = MaterialTheme.colorScheme.primary); Text(label, fontWeight = FontWeight.Medium) }
					val order = listOf(false, true).let { if (app.settings.subjectNotebooks) it.reversed() else it }
					for (s in order) make(if (s) "New for a whole subject" else "New for this book".takeIf { here != null } ?: "New notebook", if (s) Icons.FOLDER else Icons.PLUS, s)
				}
				for (f in mine) row(f)
				if (shared.isNotEmpty()) Heading("Shared by a subject")
				for (f in shared) row(f)
				if (rest.isNotEmpty()) Heading(if (here != null) "Other notebooks" else "Notebooks")
				for (f in rest) row(f)
			}
		},
		confirmButton = { TextButton(shut) { Text("Cancel") } }
	)
}

/** What a notebook is for, in a few words. */
fun aboutNotebook(app: AppState, f: File): String {
	val folder = app.folderOf(f)
	val book = app.library.notebook(f).book.takeIf { it.isNotEmpty() }?.let { app.library.find(File(it))?.name ?: prettyName(File(it).name) }
	return when {
		app.library.notebook(f).shared -> "For all books of a subject" + if (folder.isEmpty()) "" else " · $folder"
		book != null -> "For $book" + if (folder.isEmpty()) "" else " · $folder"
		else -> folder.ifEmpty { "Not tied to a book" }
	}
}

@Composable
fun Heading(t: String) = Text(t, Modifier.padding(2.dp, 10.dp, 2.dp, 2.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)

@Composable
fun NewNotebookDialog(app: AppState, d: Dialog.NewNotebook, shut: () -> Unit) {
	val book = app.book?.takeIf { !it.isNotebook }
	val subject = remember(d) { book?.let { app.library.find(it.file) }?.let(app.library::subjectOf)?.takeIf { it != Subjects.OTHER && app.settings.subjects }.orEmpty() }
	var shared by remember(d) { mutableStateOf(d.shared) }
	fun suggested(s: Boolean) = if (s) subject.ifEmpty { "Subject notes" } else book?.title?.let { "$it notes" } ?: "Notebook"
	var name by remember(d) { mutableStateOf(suggested(d.shared).let { TextFieldValue(it, TextRange(0, it.length)) }) }
	var folder by remember(d) { mutableStateOf(if (d.shared) subject else "") }
	val focus = remember { FocusRequester() }
	LaunchedEffect(d) { focus.requestFocus() }
	fun make() {
		shut()
		val into = if (folder.isBlank()) app.notebookFolder() else File(app.notebookFolder(), Notebooks.safe(folder))
		val f = try { Notebooks.create(into.apply { mkdirs() }, name.text, app.settings.paper) } catch (e: IOException) { app.say("The notebook could not be made: ${e.message}"); return }
		app.library.notebook(f).let { it.shared = shared; if (!shared) it.book = book?.file?.path.orEmpty() }
		app.libraryChanged()
		d.then(f)
	}
	AlertDialog(
		shut, title = { Text("New notebook") },
		text = {
			Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
				Row {
					Choice(if (book != null) "For this book" else "Notebook", !shared) { if (shared) { shared = false; name = TextFieldValue(suggested(false)) } }
					Choice("For a whole subject", shared) { if (!shared) { shared = true; name = TextFieldValue(suggested(true)); if (folder.isBlank()) folder = subject } }
				}
				OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus).onEnter(::make), singleLine = true, label = { Text("Name") })
				OutlinedTextField(folder, { folder = it }, Modifier.fillMaxWidth().onEnter(::make), singleLine = true, label = { Text("Folder (optional)") }, placeholder = { Text("For example a subject") })
				Row(verticalAlignment = Alignment.CenterVertically) {
					Text("Paper", Modifier.padding(end = 8.dp))
					Notebooks.PAPERS.forEachIndexed { i, p -> Choice(p, app.settings.paper == i) { app.settings.paper = i } }
				}
			}
		},
		confirmButton = { TextButton(::make) { Text("Make it") } }, dismissButton = { TextButton(shut) { Text("Cancel") } }
	)
}

/** All notebooks, those in a folder under its name. */
@Composable
fun NotebookShelf(app: AppState, list: List<File>) {
	if (list.isEmpty()) return Nothing("No notebooks yet", "Open a book and choose Notebook, or make one here. They are ordinary PDFs in ${app.settings.notebooksFolder}.")
	val by = list.groupBy(app::folderOf).toSortedMap(compareBy({ it.isEmpty() }, { it.lowercase() }))
	Scrolling {
		for ((folder, files) in by) {
			item(folder) { Heading(folder.ifEmpty { "Book notebooks" }) }
			items(files.size, { files[it].path }) { NotebookRow(app, files[it]) }
		}
	}
}

@Composable
private fun NotebookRow(app: AppState, f: File) = Row(
	Modifier.fillMaxWidth().padding(0.dp, 3.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surface).clickable { app.open(f) }.padding(12.dp, 8.dp),
	Arrangement.spacedBy(12.dp), Alignment.CenterVertically
) {
	Glyph(if (app.library.notebook(f).shared) Icons.FOLDER else Icons.NOTEBOOK, tint = MaterialTheme.colorScheme.primary)
	Column(Modifier.weight(1f)) {
		Text(prettyName(f.name), fontWeight = FontWeight.Medium)
		Text(aboutNotebook(app, f), style = MaterialTheme.typography.bodySmall)
	}
	val book = app.bookOf(f)?.takeIf { it.file.isFile }
	if (book != null) TextButton({ app.open(book.file); app.openNotebook(f) }) { Text("Open beside its book") }
	MenuBtn(Icons.MORE, "More about this notebook") { close ->
		MenuItem("Open") { close(); app.open(f) }
		MenuItem("Rename…", Icons.EDIT) { close(); app.renameNotebook(f) }
		MenuItem("Move to a folder…", Icons.FOLDER) { close(); app.moveNotebook(f) }
		MenuItem("Show in folder") { close(); app.showInFolder(f) }
		MenuItem("Delete…", Icons.TRASH) { close(); app.deleteNotebook(f) }
	}
}

/** Shown while the notebook is put away. */
@Composable
fun NotebookBubble(app: AppState, nb: DocState, modifier: Modifier) = Surface(
	modifier.clip(RoundedCornerShape(20.dp)).clickable { app.toggleNotebook() }, RoundedCornerShape(20.dp), MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary, shadowElevation = 6.dp
) {
	Row(Modifier.padding(14.dp, 9.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
		Glyph(Icons.NOTEBOOK, size = 18.dp, tint = MaterialTheme.colorScheme.onPrimary)
		Text(nb.title.take(28), maxLines = 1)
	}
}
