package com.indexium.linux.app

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import com.indexium.linux.core.PdfEngine
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** A chapter with its first and last page. */
class Chapter(val title: String, val first: Int, val last: Int)

/** The pages of the contents entry at [i]: up to the next entry that is not inside it. */
fun chapterAt(items: List<PdfEngine.OItem>, i: Int, pages: Int): Chapter? {
	val entry = items.getOrNull(i) ?: return null
	val first = if (entry.page >= 0) entry.page else items.drop(i + 1).takeWhile { it.depth > entry.depth }.firstOrNull { it.page >= 0 }?.page ?: return null
	val next = items.drop(i + 1).firstOrNull { it.depth <= entry.depth }
	val last = if (next != null && next.page >= 0) next.page - 1 else pages - 1
	return Chapter(entry.title.trim(), first, last.coerceIn(first, pages - 1))
}

/** The chapter that [page] is in: the innermost entry that begins at or before it. */
private fun chapterOf(items: List<PdfEngine.OItem>, page: Int, pages: Int) =
	items.indices.mapNotNull { chapterAt(items, it, pages) }.filter { page in it.first..it.last }.minByOrNull { it.last - it.first }

/** Small pages: to go to one, or to choose some to copy, save or send to a notebook. In a notebook they can also be moved and deleted. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Pages(app: AppState, doc: DocState) {
	val count = doc.layout?.count ?: return
	val chosen = app.chosenPages
	if (app.choosing !== doc) LaunchedEffect(doc) { app.choosing = doc; chosen.clear(); app.selectPages = false }
	val selecting = app.selectPages
	val own = app.mayArrange(doc)
	var outline by remember(doc) { mutableStateOf<List<PdfEngine.OItem>>(emptyList()) }
	LaunchedEffect(doc, doc.status) { if (!doc.isNotebook) doc.engine?.outline { outline = it } }
	var from by remember(doc) { mutableStateOf("") }
	var to by remember(doc) { mutableStateOf("") }
	fun choose(a: Int, b: Int) {
		val r = minOf(a, b).coerceIn(0, count - 1)..maxOf(a, b).coerceIn(0, count - 1)
		app.selectPages = true
		chosen.clear()
		chosen.addAll(r)
	}
	Column(Modifier.padding(8.dp, 0.dp), Arrangement.spacedBy(4.dp)) {
		Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
			Row(Modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
				Choice("Browse", !selecting) { app.selectPages = false; chosen.clear() }
				Choice("Select", selecting) { app.selectPages = true }
			}
			if (chosen.isNotEmpty()) Text("${chosen.size} selected", Modifier.padding(start = 10.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
		}
		if (selecting) {
			Row(verticalAlignment = Alignment.CenterVertically) {
				fun apply() = choose((from.toIntOrNull() ?: (doc.currentPage + 1)) - 1, (to.toIntOrNull() ?: (doc.currentPage + 5)) - 1)
				Text("From ", style = MaterialTheme.typography.bodySmall); NumberField(from, "${doc.currentPage + 1}", ::apply) { from = it }
				Text("  to ", style = MaterialTheme.typography.bodySmall); NumberField(to, "${minOf(count, doc.currentPage + 5)}", ::apply) { to = it }
				IconBtn(Icons.CHECK, "Select these pages", size = 28.dp) { apply() }
				Spacer(Modifier.weight(1f)); Choice("All", false) { choose(0, count - 1) }
				Choice("None", false) { chosen.clear() }
			}
			chapterOf(outline, doc.currentPage, count)?.let { c ->
				Choice("Chapter: ${c.title.take(26)} · ${c.first + 1}–${c.last + 1}", chosen.size == c.last - c.first + 1 && c.first in chosen && c.last in chosen) { choose(c.first, c.last) }
			}
		}
		FlowRow(verticalArrangement = Arrangement.Center) {
			@Composable fun act(label: String, enabled: Boolean = true, run: () -> Unit) =
				TextButton(run, enabled = enabled, contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp, 0.dp)) { Text(label) }
			val pages = chosen.sorted()
			if (pages.isNotEmpty()) {
				act("Save as PDF…") { app.export(doc, pages) }
				act("Copy") { app.copyPages(doc, pages) }
				if (pages.size < count) act("Move…") { askWhere(app, doc, count, pages) }
				if (doc !== app.notebook) act("To notebook") { app.pagesToNotebook(doc, pages); chosen.clear() }
				if (own) act("Delete…") { app.deletePages(doc, pages) { chosen.clear() } }
			}
			if (own && app.copiedPages != null) act("Paste") { app.pastePages(doc, pages.maxOrNull()); chosen.clear() }
			if (own && pages.isEmpty()) act("Add a page") { app.addPage(doc) }
			if (!own && !doc.isNotebook && app.settings.blankPages && pages.isEmpty()) act("Add a blank page") { app.addBlankPage(doc) }
		}
		Text(if (own) "Drag a page to move it." else "Drag a page to move it. The original stays as it is: you save a new PDF first.", style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.6f))
	}
	Grid(app, doc, count)
}

@Composable
private fun NumberField(text: String, usual: String, apply: () -> Unit, change: (String) -> Unit) = BasicTextField(
	text, { change(it.filter(Char::isDigit).take(6)) },
	Modifier.width(46.dp).clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(6.dp, 5.dp).onEnter(apply),
	textStyle = MaterialTheme.typography.bodyMedium.copy(color = LocalContentColor.current), singleLine = true, cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
	decorationBox = { field -> Box { if (text.isEmpty()) Text(usual, style = MaterialTheme.typography.bodyMedium, color = LocalContentColor.current.copy(alpha = 0.45f)); field() } }
)

/** For places too far to drag to. */
private fun askWhere(app: AppState, doc: DocState, count: Int, pages: List<Int>) {
	app.dialog = Dialog.Ask(if (pages.size == 1) "Move page ${pages[0] + 1}" else "Move ${pages.size} pages", "To the place of page (1 to $count)", "", "Move") { t ->
		val to = t.trim().toIntOrNull()
		if (to == null || to !in 1..count) app.say("Type a page number from 1 to $count") else app.movePages(doc, pages, to - 1)
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Grid(app: AppState, doc: DocState, count: Int) = Box(Modifier.fillMaxSize()) {
	val density = LocalDensity.current
	val state = rememberLazyGridState(maxOf(0, doc.currentPage - 2))
	/** The pages being moved, where the pointer is in the grid, and the place they would get. */
	var moving by remember(doc, count) { mutableStateOf<List<Int>>(emptyList()) }
	var at by remember { mutableStateOf(Offset.Zero) }
	var target by remember { mutableStateOf<Int?>(null) }
	fun over(p: Offset): Int? = state.layoutInfo.visibleItemsInfo.firstOrNull { p.x >= it.offset.x && p.x < it.offset.x + it.size.width && p.y >= it.offset.y && p.y < it.offset.y + it.size.height }?.index
	// Near the top or bottom the grid moves along, so a page can go anywhere in a long book.
	LaunchedEffect(moving.isEmpty()) {
		while (moving.isNotEmpty()) {
			val h = state.layoutInfo.viewportSize.height
			val edge = 60.dp.value * density.density
			val by = when { at.y < edge -> at.y - edge; at.y > h - edge -> at.y - (h - edge); else -> 0f }.coerceIn(-edge, edge) * 0.4f
			if (by != 0f && state.scrollBy(by) != 0f) over(at)?.let { target = it }
			delay(16)
		}
	}
	// The grid watches the drag, not the page: a page that scrolls out of sight would forget it.
	val drag = Modifier.pointerInput(doc, count) {
		if (count < 2) return@pointerInput
		detectDragGestures(
			onDragStart = { p -> at = p; over(p)?.let { i -> moving = if (app.selectPages && i in app.chosenPages) app.chosenPages.sorted() else listOf(i); target = i } },
			onDrag = { c, _ -> if (moving.isNotEmpty()) { c.consume(); at = c.position; over(at)?.let { target = it } } },
			onDragCancel = { moving = emptyList(); target = null },
			onDragEnd = {
				val t = target
				val pages = moving
				moving = emptyList(); target = null
				if (t != null && pages.isNotEmpty()) app.movePages(doc, pages, t)
			}
		)
	}
	LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize().padding(4.dp, 0.dp, 10.dp, 0.dp).then(drag), state) {
		items(count, { it }) { i ->
			val on = i in app.chosenPages
			var menu by remember { mutableStateOf(false) }
			fun click() { if (app.selectPages) { if (on) app.chosenPages.remove(i) else app.chosenPages.add(i) } else doc.jump(i) }
			Column(
				Modifier.fillMaxWidth().alpha(if (i in moving) 0.4f else 1f)
					.clip(RoundedCornerShape(6.dp)).background(if (target == i && i !in moving) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else Color.Transparent)
					.onPointerEvent(PointerEventType.Press) { if (it.button == PointerButton.Secondary) menu = true }
					.pointerInput(doc, i, on, app.selectPages) { detectTapGestures { click() } }.padding(6.dp),
				horizontalAlignment = Alignment.CenterHorizontally
			) {
				Box {
					Thumb(doc, i, on)
					if (app.selectPages) Box(
						Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).clip(CircleShape).background(if (on) MaterialTheme.colorScheme.primary else Color.White).border(1.dp, Color.Gray, CircleShape),
						Alignment.Center
					) { if (on) Glyph(Icons.CHECK, "selected", 13.dp, Color.White) }
					Menu(menu, { menu = false }) {
						fun run(body: () -> Unit) { menu = false; body() }
						MenuItem("Go to page ${i + 1}") { run { doc.jump(i) } }
						MenuItem("Save this page as a PDF…") { run { app.export(doc, listOf(i)) } }
						MenuItem("Copy this page", Icons.COPY) { run { app.copyPages(doc, listOf(i)) } }
						if (doc !== app.notebook) MenuItem("To the notebook", Icons.NOTEBOOK) { run { app.pagesToNotebook(doc, listOf(i)) } }
						if (count > 1) MenuItem("Move it to…") { run { askWhere(app, doc, count, listOf(i)) } }
						if (app.settings.blankPages && !doc.isNotebook && !app.mayArrange(doc)) MenuItem("Add a blank page after it", Icons.PLUS) { run { app.addBlankPage(doc, i) } }
						if (app.mayArrange(doc)) {
							MenuItem("Add a page after it", Icons.PLUS) { run { app.addPage(doc, i) } }
							MenuItem("Paste after it", Icons.PASTE, enabled = app.copiedPages != null) { run { app.pastePages(doc, i) } }
							MenuItem("Delete it…", Icons.TRASH) { run { app.deletePages(doc, listOf(i)) } }
						}
					}
				}
				Text("${i + 1}", style = MaterialTheme.typography.bodySmall)
			}
		}
	}
	if (moving.isNotEmpty()) Surface(Modifier.layout { m, room ->
		// Beside the pointer, and never past the edge of the panel.
		val p = m.measure(room.copy(minWidth = 0, minHeight = 0))
		layout(p.width, p.height) { p.place((at.x.roundToInt() + 14).coerceAtMost(room.maxWidth - p.width).coerceAtLeast(0), (at.y.roundToInt() + 10).coerceAtMost(room.maxHeight - p.height).coerceAtLeast(0)) }
	}, RoundedCornerShape(8.dp), MaterialTheme.colorScheme.primary, shadowElevation = 6.dp) {
		val to = target?.takeIf { it !in moving }
		Text((if (moving.size == 1) "Page ${moving[0] + 1}" else "${moving.size} pages") + if (to != null) " to place ${to + 1}" else "", Modifier.padding(10.dp, 5.dp), style = MaterialTheme.typography.bodySmall)
	}
	VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
}

@Composable
private fun Thumb(doc: DocState, page: Int, chosen: Boolean) {
	var image by remember(doc, page) { mutableStateOf<ImageBitmap?>(null) }
	val e = doc.engine ?: return
	// Drawn again after a change, but not after each stroke of a pen.
	LaunchedEffect(doc, page, doc.changes) {
		if (image != null) delay(600)
		e.render(page, 240, prio = PdfEngine.P_BACKGROUND) { if (it != null) image = it.toImage() }
	}
	if (page >= e.widths.size) return
	val here = page == doc.currentPage
	Box(
		Modifier.width(116.dp).aspectRatio((e.widths[page] / e.heights[page]).coerceIn(0.2f, 5f)).background(Color.White)
			.border(if (here || chosen) 2.dp else 1.dp, if (here || chosen) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.4f))
	) { image?.let { Image(it, "Page ${page + 1}", Modifier.fillMaxSize()) } }
}
