package com.indexium.linux.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indexium.linux.core.Book
import com.indexium.linux.core.Subjects
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Library is showing. */
private sealed interface Shelf {
	data object Recent : Shelf
	data object All : Shelf
	data object Favourites : Shelf
	data object Finished : Shelf
	data object Notebooks : Shelf
	data class Folder(val path: String) : Shelf
	data class Subject(val name: String) : Shelf
}

@Composable
fun LibraryView(app: AppState) {
	val lib = app.library
	val books = app.libraryChanges.let { lib.all.filter { !app.isNotebook(it.file) } }
	var shelf by remember { mutableStateOf<Shelf>(if (books.any { it.opened > 0 }) Shelf.Recent else Shelf.All) }
	var find by remember { mutableStateOf("") }
	LaunchedEffect(Unit) { app.update() }
	val subjects = remember(app.libraryChanges, app.settings.subjects) {
		if (app.settings.subjects) books.groupingBy(lib::subjectOf).eachCount().toSortedMap(compareBy({ it == Subjects.OTHER }, { it })) else emptyMap()
	}
	Row(Modifier.fillMaxSize().padding(8.dp, 0.dp, 8.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
		Card(Modifier.width(244.dp).fillMaxHeight()) {
			Column(Modifier.verticalScroll(rememberScrollState()).padding(8.dp)) {
				@Composable fun entry(s: Shelf, icon: String?, name: String, count: Int? = null) = Row(
					Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (s == shelf) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
						.clickable { shelf = s }.padding(10.dp, 9.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically
				) {
					if (icon != null) Glyph(icon, size = 18.dp, tint = if (s == shelf) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
					Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
					if (count != null) Text("$count", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
				}
				@Composable fun heading(t: String) = Text(t, Modifier.padding(10.dp, 18.dp, 8.dp, 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
				entry(Shelf.Recent, Icons.CLOCK, "Recent")
				entry(Shelf.All, Icons.LIBRARY, "All books", books.size)
				entry(Shelf.Favourites, Icons.STAR, "Favourites", books.count { it.favourite })
				entry(Shelf.Finished, Icons.CHECK, "Finished", books.count { it.isFinished })
				entry(Shelf.Notebooks, Icons.NOTEBOOK, "Notebooks", remember(app.libraryChanges) { app.notebooks().size })
				heading("Folders")
				for (f in app.libraryChanges.let { lib.folders.toList() }) entry(Shelf.Folder(f), Icons.FOLDER, File(f).name)
				TextButton(app::addFolder) { Text("Add a folder…") }
				if (subjects.isNotEmpty()) heading("Subjects")
				for ((s, n) in subjects) entry(Shelf.Subject(s), null, s, n)
			}
		}
		Column(Modifier.fillMaxSize().padding(16.dp, 4.dp, 4.dp, 0.dp)) {
			Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
				Text(when (val s = shelf) { Shelf.Recent -> "Recent"; Shelf.All -> "All books"; Shelf.Favourites -> "Favourites"; Shelf.Finished -> "Finished"; Shelf.Notebooks -> "Notebooks"; is Shelf.Folder -> File(s.path).name; is Shelf.Subject -> s.name },
					Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.headlineSmall.copy(fontSize = 24.sp))
				Find(find) { find = it }
				if (app.scanning) Text("Looking for books…", style = MaterialTheme.typography.bodySmall)
				(shelf as? Shelf.Folder)?.let { s -> IconBtn(Icons.TRASH, "Take this folder off the list (its files stay)") {
					lib.folders.remove(s.path); shelf = Shelf.All; app.libraryChanged()
				} }
				IconBtn(if (app.settings.libraryList) Icons.GRID else Icons.LIST, if (app.settings.libraryList) "Show covers" else "Show a list") { app.settings.libraryList = !app.settings.libraryList }
				(shelf as? Shelf.Subject)?.let { s -> MenuBtn(Icons.EDIT, "Change this subject") { close ->
					MenuItem("Rename…", Icons.EDIT) { close(); app.renameSubject(s.name) { shelf = Shelf.Subject(it) } }
					lib.subjects.firstOrNull { it.name == s.name }?.let { own ->
						MenuItem("Change its words…") { close(); app.editSubject(own) }
						MenuItem("Delete this subject", Icons.TRASH) { close(); lib.deleteSubject(own); shelf = Shelf.All; app.libraryChanged() }
					}
				} }
				IconBtn(Icons.REDO, "Look for new books in your folders", enabled = !app.scanning) { app.update() }
				Button({ if (shelf == Shelf.Notebooks) app.dialog = Dialog.NewNotebook(app.settings.subjectNotebooks) { app.open(it) } else app.addBooks(Files.choosePdfs()) }) { Text(if (shelf == Shelf.Notebooks) "New notebook" else "Add PDFs") }
			}
			fun fits(name: String) = find.isBlank() || find.trim().lowercase().split(' ').all { it in name.lowercase() }
			if (shelf == Shelf.Notebooks) {
				val list = remember(app.libraryChanges, shelf) { app.notebooks() }.filter { fits(it.path.removePrefix(app.settings.notebooksFolder)) }
				Box(Modifier.padding(top = 8.dp)) { NotebookShelf(app, list) }
				return@Column
			}
			val shown = when (val s = shelf) {
				Shelf.Recent -> books.filter { it.opened > 0 }.sortedByDescending { it.opened }
				Shelf.All, Shelf.Notebooks -> books
				Shelf.Favourites -> books.filter { it.favourite }
				Shelf.Finished -> books.filter { it.isFinished }
				is Shelf.Folder -> books.filter { it.path.startsWith(s.path + "/") }
				is Shelf.Subject -> books.filter { lib.subjectOf(it) == s.name }
			}.filter { fits(it.name) }.let { l -> if (shelf == Shelf.Recent) l else l.sortedBy { it.name.lowercase() } }
			if (shown.isEmpty()) {
				if (books.isEmpty()) Nothing("Your Library is empty", "Add a folder of PDFs, or drop some here.") else Nothing("No books here", "")
				return@Column
			}
			if (shelf == Shelf.Recent && find.isBlank()) shown.firstOrNull { it.file.isFile }?.let { Continue(app, it) }
			if (app.settings.libraryList) Scrolling { items(shown, { it.path }) { BookRow(app, it) } }
			else Box(Modifier.fillMaxSize()) {
				val state = rememberLazyGridState()
				LazyVerticalGrid(GridCells.Adaptive(160.dp), Modifier.fillMaxSize().padding(end = 8.dp), state, horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
					items(shown, { it.path }) { BookCard(app, it) }
				}
				VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
			}
		}
	}
}

/** The search field, as round as the buttons beside it. */
@Composable
private fun Find(text: String, onChange: (String) -> Unit) = BasicTextField(
	text, onChange, Modifier.width(260.dp).height(38.dp).clip(RoundedCornerShape(19.dp)).background(MaterialTheme.colorScheme.surface).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(19.dp)),
	singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)
) { field ->
	Row(Modifier.padding(horizontal = 13.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
		Glyph(Icons.SEARCH, size = 17.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
		Box(Modifier.weight(1f)) { if (text.isEmpty()) Text("Find a book", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium); field() }
	}
}

@Composable
fun Nothing(title: String, detail: String) = Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
	Text(title, style = MaterialTheme.typography.titleLarge)
	Text(detail, Modifier.padding(8.dp))
}

@Composable
private fun Cover(app: AppState, b: Book, modifier: Modifier) {
	var image by remember(b.path) { mutableStateOf<ImageBitmap?>(null) }
	LaunchedEffect(b.path, b.words, app.libraryChanges) {
		if (image == null) image = withContext(Dispatchers.IO) {
			val f = app.library.cover(b)
			try { if (f.exists()) org.jetbrains.skia.Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap() else null } catch (_: Exception) { null }
		}
	}
	Box(modifier.shadow(3.dp, RoundedCornerShape(10.dp)).clip(RoundedCornerShape(10.dp)).background(Color.White), Alignment.Center) {
		image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter) }
			?: Text(b.name.take(40), Modifier.padding(8.dp), color = Color.DarkGray, style = MaterialTheme.typography.bodySmall)
	}
}

/** The book that was read last, large at the top. */
@Composable
private fun Continue(app: AppState, b: Book) = Row(
	Modifier.fillMaxWidth().padding(0.dp, 14.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.secondaryContainer).clickable { app.open(b.file) }.padding(16.dp),
	Arrangement.spacedBy(16.dp), Alignment.CenterVertically
) {
	Cover(app, b, Modifier.size(64.dp, 88.dp))
	Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
		Text("Continue reading", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
		Text(b.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
		if (b.pages > 0) {
			Text("Page ${b.page + 1} of ${b.pages}", style = MaterialTheme.typography.bodySmall)
		}
	}
	Button({ app.open(b.file) }) { Text("Open") }
}

/** What to know about a book at a glance: gone, finished or new. */
@Composable
private fun Badge(b: Book, modifier: Modifier = Modifier) {
	val (text, colour) = when {
		!b.file.isFile -> "File missing" to Color(0xFFB3261E)
		b.isFinished -> "Finished" to Color(0xFF2E9E5B)
		b.isNew -> "New" to Color(0xFF1E5EFF)
		else -> return
	}
	Text(text, modifier.clip(RoundedCornerShape(8.dp)).background(colour).padding(7.dp, 2.dp), color = Color.White, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun BookCard(app: AppState, b: Book) = Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable { app.open(b.file) }.padding(8.dp)) {
	Box { Cover(app, b, Modifier.fillMaxWidth().aspectRatio(0.72f)); Badge(b, Modifier.align(Alignment.TopEnd).padding(5.dp)) }
	Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
		Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
			Text((if (b.favourite) "★ " else "") + b.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
			Text(if (b.pages > 0) app.count(b.pages, "page") else "Not opened yet", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
		}
		BookMenu(app, b)
	}
}

@Composable
private fun BookRow(app: AppState, b: Book) = Row(Modifier.fillMaxWidth().clickable { app.open(b.file) }.padding(4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
	Cover(app, b, Modifier.size(34.dp, 46.dp))
	Column(Modifier.weight(1f)) {
		Text((if (b.favourite) "★ " else "") + b.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
		val at = if (b.pages > 0) "page ${b.page + 1} of ${b.pages} · " else ""
		Text(at + b.file.parent, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
	}
	Badge(b)
	BookMenu(app, b)
}

@Composable
private fun BookMenu(app: AppState, b: Book) = MenuBtn(Icons.MORE, "More about this book") { close ->
	var moving by remember { mutableStateOf(false) }
	if (moving) {
		MenuItem("Let Indexium decide", checked = b.subject.isEmpty()) { app.library.moveTo(b, ""); app.libraryChanged(); close() }
		val now = app.library.subjectOf(b)
		for (s in app.library.allSubjects()) MenuItem(s, checked = b.subject.isNotEmpty() && s == now) { app.library.moveTo(b, s); app.libraryChanged(); close() }
		return@MenuBtn
	}
	MenuItem("Open") { app.open(b.file); close() }
	MenuItem("Rename…", Icons.EDIT) { close(); app.renameBook(b) }
	MenuItem(if (b.favourite) "Not a favourite any more" else "Favourite", Icons.STAR) { b.favourite = !b.favourite; app.libraryChanged(); close() }
	MenuItem(if (b.finished) "Not finished" else "Finished", Icons.CHECK) { b.finished = !b.finished; app.libraryChanged(); close() }
	if (app.settings.subjects) MenuItem("Subject: ${app.library.subjectOf(b)}…") { moving = true }
	HorizontalDivider()
	MenuItem("Show in folder", Icons.FOLDER) { app.showInFolder(b.file); close() }
	MenuItem("Take off the list (the file stays)") { app.library.remove(b); app.libraryChanged(); close() }
}
