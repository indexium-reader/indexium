package com.indexium.linux.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import kotlin.math.roundToInt

/** Below the pages: where you are in the book, and how large it is shown. */
@Composable
fun PageBar(app: AppState, doc: DocState) = Box(Modifier.fillMaxWidth()) {
	Row(Modifier.fillMaxWidth().height(42.dp).padding(8.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
		IconBtn(Icons.LEFT, "Page before", enabled = doc.currentPage > 0, size = 30.dp) { doc.goToPage(doc.currentPage - 1) }
		PageField(doc)
		IconBtn(Icons.RIGHT, "Next page", enabled = doc.currentPage < (doc.layout?.count ?: 0) - 1, size = 30.dp) { doc.goToPage(doc.currentPage + 1) }
		PageSlider(app, doc, Modifier.weight(1f).padding(10.dp, 0.dp))
		MenuBtn(if (doc.mode == Layout.TWO) Icons.BOOK else Icons.PAGES, "How pages are shown") { close -> LookMenu(app, doc, close) }
		IconBtn(Icons.MINUS, "Smaller (Ctrl+-)", size = 30.dp) { doc.zoomBy(1 / 1.2f) }
		MenuText("${(doc.zoom / doc.actualSize * 100).roundToInt()}%") { close ->
			MenuItem("Fit width", checked = doc.fit == DocState.Fit.WIDTH) { doc.fitTo(DocState.Fit.WIDTH); close() }
			MenuItem("Fit page", checked = doc.fit == DocState.Fit.PAGE) { doc.fitTo(DocState.Fit.PAGE); close() }
			for (z in listOf(50, 100, 150, 200, 400)) MenuItem("$z%") { doc.zoomTo(doc.actualSize * z / 100); close() }
		}
		IconBtn(Icons.PLUS, "Larger (Ctrl++)", size = 30.dp) { doc.zoomBy(1.2f) }
		IconBtn(Icons.FULL, "Only the pages (F11)", size = 30.dp) { app.fullScreen = true }
	}
}

/** Layout, page colour and margins. */
@Composable
private fun LookMenu(app: AppState, doc: DocState, close: () -> Unit) {
	for (m in Layout.entries) MenuItem(m.label, checked = doc.mode == m) { doc.changeMode(m); close() }
	HorizontalDivider()
	for (c in PageColour.entries) MenuItem(c.label, checked = doc.colour == c) { doc.colour = c; close() }
	if (doc.isNotebook) return
	HorizontalDivider()
	val cropped = doc.cropOdd != null || doc.cropEven != null
	MenuItem("Hide the margins", Icons.CROP) { close(); app.cropMargins(doc) }
	MenuItem("Crop by hand…") { close(); app.dialog = Dialog.Crop(doc) }
	if (cropped) MenuItem("Show whole pages") { close(); app.crop(doc, null, null) }
}

/** The whole book as a line: notes as marks in their colour, pages found by a search as dots. Drag to move through it. */
@Composable
private fun PageSlider(app: AppState, doc: DocState, modifier: Modifier) {
	val count = doc.layout?.count ?: 0
	var dragged by remember(doc) { mutableStateOf<Int?>(null) }
	val accent = MaterialTheme.colorScheme.primary
	val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
	val dot = Color(0xFFE08A00)
	Box(modifier.height(30.dp)) {
		var width = remember { 1f }
		Canvas(Modifier.fillMaxWidth().height(30.dp).pointerInput(doc, count) {
			fun page(x: Float) = if (count < 2) 0 else (x / size.width * (count - 1)).roundToInt().coerceIn(0, count - 1)
			awaitEachGesture {
				val down = awaitFirstDown()
				dragged = page(down.position.x)
				doc.jump(dragged!!)
				drag(down.id) { c -> c.consume(); val p = page(c.position.x); if (p != dragged) { dragged = p; doc.goToPage(p) } }
				dragged = null
			}
		}) {
			width = size.width
			val y = size.height / 2
			val h = 4.dp.toPx()
			fun x(p: Int) = if (count < 2) 0f else p * size.width / (count - 1)
			drawRoundRect(line, Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h))
			drawRoundRect(accent.copy(alpha = 0.5f), Offset(0f, y - h / 2), Size(x(doc.currentPage), h), CornerRadius(h))
			val w = 3.dp.toPx()
			for ((p, c) in doc.marks.withIndex()) if (c != 0 && p < count) drawRoundRect(Color(c or (0xFF shl 24)), Offset(x(p) - w / 2, y - 9.dp.toPx()), Size(w, 7.dp.toPx()), CornerRadius(w))
			if (app.search.doc === doc) for (p in app.search.hits.mapTo(HashSet()) { it.page }) drawCircle(dot, 2.dp.toPx(), Offset(x(p), y + 8.dp.toPx()))
			drawCircle(accent, 7.dp.toPx(), Offset(x(doc.currentPage), y))
		}
		dragged?.let { p ->
			Popup(Alignment.TopStart, IntOffset(((if (count < 2) 0f else p * width / (count - 1)) - 24).roundToInt(), -64)) {
				Surface(Modifier.offset(0.dp, 0.dp), RoundedCornerShape(8.dp), MaterialTheme.colorScheme.inverseSurface, MaterialTheme.colorScheme.inverseOnSurface) { Text("${p + 1}", Modifier.padding(12.dp, 5.dp)) }
			}
		}
	}
}

/** What can be put at the place that was clicked with the right button. */
@Composable
fun PageMenu(app: AppState, doc: DocState) {
	val m = app.pageMenu?.takeIf { it.doc === doc } ?: return
	Box(Modifier.offset { IntOffset(m.at.x.roundToInt(), m.at.y.roundToInt()) }) {
		Menu(true, { app.pageMenu = null }) {
			fun run(body: () -> Unit) { app.pageMenu = null; body() }
			MenuItem("Note", Icons.NOTE) { run { app.newNote(doc, m.page, m.x, m.y) } }
			// In a notebook a plain click does this.
			if (!doc.isNotebook || !app.settings.directTyping) MenuItem("Type here", Icons.TEXT) { run { app.typeAt(doc, m.page, m.x, m.y) } }
			MenuItem("Text box", Icons.TEXTBOX) { run { app.typeAt(doc, m.page, m.x, m.y, box = true) } }
			MenuItem("Picture…", Icons.PICTURE) { run { app.placePicture(doc, m.page, m.x, m.y) } }
			MenuItem("Stamp: ${app.tools.stamp.label}", Icons.STAMP) { run { app.placeStamp(doc, m.page, m.x, m.y) } }
			MenuItem("File…", Icons.CLIP) { run { app.placeFile(doc, m.page, m.x, m.y) } }
			MenuItem("Paste", Icons.PASTE) { run { app.paste(doc, Triple(m.page, m.x, m.y)) } }
			HorizontalDivider()
			MenuItem("Copy a link to this place", Icons.LINK) { run { app.copyLink(doc, m.page, m.y) } }
			MenuItem("Capture a part of the page", Icons.CROP) { run { app.tools.tool = Tool.AREA } }
		}
	}
}
