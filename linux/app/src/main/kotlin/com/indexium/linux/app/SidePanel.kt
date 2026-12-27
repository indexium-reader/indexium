package com.indexium.linux.app

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.artifex.mupdf.fitz.PDFAnnotation
import com.indexium.linux.core.Annot
import com.indexium.linux.core.Obj
import com.indexium.linux.core.PdfEngine

/** Beside the pages: the contents, small pages, all notes, and search. */
@Composable
fun SidePanel(app: AppState, doc: DocState) {
	val panel = app.panel ?: return
	Card(Modifier.width(330.dp).fillMaxHeight()) {
		Column {
			Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
				for (p in Panel.entries) Choice(p.label, p == panel) { app.panel = p }
				Spacer(Modifier.weight(1f))
				IconBtn(Icons.CLOSE, "Close (Esc)", size = 26.dp) { app.panel = null }
			}
			if (doc === app.notebook && panel != Panel.CONTENTS) Text("In the notebook “${doc.title}”", Modifier.padding(12.dp, 0.dp, 12.dp, 4.dp), color = MaterialTheme.colorScheme.primary, maxLines = 1, style = MaterialTheme.typography.bodySmall)
			when (panel) {
				// Always of the book: a notebook has no contents.
				Panel.CONTENTS -> Contents(app, app.book ?: doc)
				Panel.PAGES -> Pages(app, doc)
				Panel.NOTES -> Notes(app, doc)
				Panel.SEARCH -> SearchPanel(app, doc)
			}
		}
	}
}

@Composable
private fun Empty(text: String) = Text(text, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), style = MaterialTheme.typography.bodyMedium)

@Composable
fun Scrolling(state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) = Box(Modifier.fillMaxSize()) {
	LazyColumn(Modifier.fillMaxSize().padding(end = 8.dp), state, content = content)
	VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Contents(app: AppState, doc: DocState) {
	var items by remember(doc) { mutableStateOf<List<PdfEngine.OItem>?>(null) }
	LaunchedEffect(doc, doc.status) { doc.engine?.outline { items = it } }
	val list = items ?: return
	if (list.isEmpty()) { Empty("This PDF has no contents list."); return }
	val here = list.indexOfLast { it.page in 0..doc.currentPage }
	Scrolling(rememberLazyListState(maxOf(0, here - 3))) {
		itemsIndexed(list) { i, o ->
			var menu by remember { mutableStateOf(false) }
			Row(
				Modifier.fillMaxWidth().padding(6.dp, 1.dp).clip(RoundedCornerShape(9.dp)).background(if (i == here) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
					.onPointerEvent(PointerEventType.Press) { if (it.button == PointerButton.Secondary) menu = true }
					.clickable(o.page >= 0) { doc.jump(o.page) }.padding(10.dp + 14.dp * minOf(o.depth, 6), 7.dp, 8.dp, 7.dp)
			) {
				Text(o.title, Modifier.weight(1f), fontWeight = if (i == here) FontWeight.SemiBold else null, style = MaterialTheme.typography.bodyMedium)
				if (o.page >= 0) Text("${o.page + 1}", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodySmall)
				if (menu) chapterAt(list, i, doc.layout?.count ?: 1).let { c ->
					Menu(true, { menu = false }) {
						if (c == null) { MenuItem("This entry has no pages", enabled = false) { }; return@Menu }
						val pages = (c.first..c.last).toList()
						MenuItem("Pages ${c.first + 1} to ${c.last + 1}", enabled = false) { }
						MenuItem("Save the chapter as a PDF…") { menu = false; app.export(doc, pages) }
						MenuItem("Copy its pages", Icons.COPY) { menu = false; app.copyPages(doc, pages) }
						MenuItem("To the notebook", Icons.NOTEBOOK) { menu = false; app.pagesToNotebook(doc, pages) }
					}
				}
			}
		}
	}
}

private fun kindOf(a: Annot) = when {
	a.cat.isNotEmpty() -> a.cat
	a.type == PDFAnnotation.TYPE_HIGHLIGHT -> "Highlight"
	a.type == PDFAnnotation.TYPE_STRIKE_OUT -> "Strike through"
	a.isMarkup -> "Underline"
	a.isReply -> "Reply"
	a.isNote -> "Note"
	a.isInk -> "Drawing"
	a.isPicture -> "Picture"
	a.obj?.kind == Obj.STAMP -> "Stamp"
	a.isObj || a.type == PDFAnnotation.TYPE_FREE_TEXT -> "Text"
	a.isAttachment -> "File"
	a.isShape -> "Shape"
	else -> "Mark"
}

@Composable
private fun Notes(app: AppState, doc: DocState) {
	var list by remember(doc) { mutableStateOf<List<PdfEngine.NoteItem>?>(null) }
	var find by remember { mutableStateOf("") }
	var kind by remember { mutableStateOf<String?>(null) }
	var outline by remember(doc) { mutableStateOf<List<PdfEngine.OItem>>(emptyList()) }
	LaunchedEffect(doc, doc.status) { doc.engine?.outline { outline = it } }
	DisposableEffect(doc, doc.changes, doc.status) {
		val found = ArrayList<PdfEngine.NoteItem>()
		val token = doc.engine?.allNotes({ _, l -> found.addAll(l) }) { list = found }
		onDispose { token?.stopped = true }
	}
	val all = list ?: return Empty("Looking for notes…")
	if (all.isEmpty()) return Empty("Nothing is marked in this PDF yet.")
	OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth().padding(8.dp, 0.dp), singleLine = true, placeholder = { Text("Find in notes") })
	Row(Modifier.padding(4.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
		MenuBtn(Icons.LIST, "Show only one kind") { close ->
			MenuItem("Everything", checked = kind == null) { kind = null; close() }
			for (k in all.map { kindOf(it.annot) }.distinct().sorted()) MenuItem(k, checked = kind == k) { kind = k; close() }
		}
		Text(kind ?: "Everything", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
		IconBtn(Icons.COPY, "Copy all notes as text") { Files.copy(notesText(doc.title, all, outline)); app.say("${all.size} notes copied") }
		IconBtn(Icons.OPEN, "Save all notes as a text file") { app.saveText(doc.title + " notes.md", notesText(doc.title, all, outline)) }
	}
	val shown = all.filter { n -> (kind == null || kindOf(n.annot) == kind) && (find.isBlank() || find.lowercase() in (n.quote + " " + n.annot.text).lowercase()) }
	if (shown.isEmpty()) return Empty("Nothing like that here.")
	Scrolling {
		for ((page, notes) in shown.groupBy { it.page }) {
			item("page $page") { Text(placeName(outline, page), Modifier.padding(12.dp, 10.dp, 8.dp, 2.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, maxLines = 2) }
			items(notes) { n ->
				val a = n.annot
				val on = doc.selected?.let { it.first == n.page && it.second == a.id } == true
				Row(
					Modifier.fillMaxWidth().background(if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
						.clickable { doc.jump(n.page, a.rect.top); doc.clearSelection(); doc.selected = n.page to a.id }.padding(12.dp, 5.dp), Arrangement.spacedBy(8.dp)
				) {
					Box(Modifier.padding(top = 4.dp).size(10.dp).background(Color(a.color or 0xFF000000.toInt()), CircleShape))
					Column(Modifier.weight(1f)) {
						if (n.quote.isNotBlank()) Text(n.quote, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
						if (a.text.isNotBlank()) Text(a.text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
						Text(kindOf(a), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
					}
				}
			}
		}
	}
}

/** "Chapter · page 12", or only the page. */
private fun placeName(outline: List<PdfEngine.OItem>, page: Int) = (outline.lastOrNull { it.page in 0..page }?.title?.let { "$it · " } ?: "") + "page ${page + 1}"

private fun notesText(title: String, all: List<PdfEngine.NoteItem>, outline: List<PdfEngine.OItem>) = buildString {
	append("# ").append(title).append('\n')
	for ((page, notes) in all.groupBy { it.page }) {
		append("\n## ").append(placeName(outline, page)).append('\n')
		for (n in notes) {
			val words = listOf(n.quote.replace('\n', ' '), n.annot.text).filter { it.isNotBlank() }
			append("- ").append(if (words.isEmpty()) "(${kindOf(n.annot).lowercase()})" else words.joinToString("\n  ")).append('\n')
		}
	}
}

@Composable
private fun SearchPanel(app: AppState, doc: DocState) {
	val s = app.search
	var text by remember(doc, s.query) { mutableStateOf(s.query) }
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { focus.requestFocus() }
	OutlinedTextField(
		text, { text = it },
		Modifier.fillMaxWidth().padding(8.dp, 0.dp).focusRequester(focus).onPreviewKeyEvent {
			if (it.type != KeyEventType.KeyDown || (it.key != Key.Enter && it.key != Key.NumPadEnter)) return@onPreviewKeyEvent false
			if (s.doc === doc && s.query == text) s.step(if (it.isShiftPressed) -1 else 1) else s.start(doc, text)
			true
		},
		singleLine = true, placeholder = { Text("Search, then Enter") }
	)
	val mine = s.doc === doc
	Row(Modifier.padding(10.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
		if (mine) Text((if (s.hits.isEmpty()) (if (s.running) "" else "Nothing") else "${s.hits.size}") + " found" + if (s.running) "…" else "", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
		else Spacer(Modifier.weight(1f))
		IconBtn(Icons.UP, "The one before (Shift+Enter)", enabled = mine && s.hits.isNotEmpty()) { s.step(-1) }
		IconBtn(Icons.DOWN, "The next one (Enter)", enabled = mine && s.hits.isNotEmpty()) { s.step(1) }
	}
	if (mine) Scrolling {
		items(s.hits) { h ->
			Column(Modifier.fillMaxWidth().background(if (h === s.current) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else Color.Transparent).clickable { s.show(h) }.padding(12.dp, 5.dp)) {
				Text(h.snippet, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
				Text("page ${h.page + 1}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
			}
		}
	}
}
