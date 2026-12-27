package com.indexium.linux.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.indexium.linux.core.RectF
import kotlin.math.abs

private enum class Side(val label: String) { ALL("All pages"), ODD("Pages 1, 3, 5…"), EVEN("Pages 2, 4, 6…") }

/** Choosing by hand which part of the pages is shown. */
@Composable
fun CropDialog(app: AppState, d: Dialog.Crop, shut: () -> Unit) {
	val doc = d.doc
	val page = remember(d) { doc.currentPage }
	var side by remember(d) { mutableStateOf(Side.ALL) }
	var image by remember(d) { mutableStateOf<ImageBitmap?>(null) }
	var box by remember(d) { mutableStateOf(((if (page % 2 == 0) doc.cropOdd else doc.cropEven) ?: RectF(0f, 0f, 1f, 1f)).let { Rect(it.left, it.top, it.right, it.bottom) }) }
	// The page shown is one of the pages the choice is for.
	val shown = when (side) { Side.ALL -> page; Side.ODD -> page - page % 2; Side.EVEN -> if (page % 2 == 1) page else if (page + 1 < (doc.layout?.count ?: 1)) page + 1 else page - 1 }.coerceAtLeast(0)
	LaunchedEffect(shown) { doc.engine?.render(shown, 700) { it?.let { p -> image = p.toImage() } } }
	val size = doc.pageSize(shown)
	val fit = minOf(420f / size.width, 440f / size.height)
	val accent = MaterialTheme.colorScheme.primary
	AlertDialog(
		shut, title = { Text("What should stay visible?") },
		text = {
			Column(horizontalAlignment = Alignment.CenterHorizontally) {
				Row { for (s in Side.entries) Choice(s.label, s == side) { side = s } }
				Text("Drag the edges or corners of the frame.", style = MaterialTheme.typography.bodySmall)
				Canvas(Modifier.size((size.width * fit).dp, (size.height * fit).dp).pointerInput(shown) {
					// Which edges are being dragged; all four move the frame.
					var l = false; var t = false; var r = false; var b = false
					detectDragGestures(onDragStart = { at ->
						val x = at.x / this.size.width
						val y = at.y / this.size.height
						l = abs(x - box.left) < 0.06f; r = !l && abs(x - box.right) < 0.06f
						t = abs(y - box.top) < 0.06f; b = !t && abs(y - box.bottom) < 0.06f
						if (!l && !r && !t && !b && box.contains(Offset(x, y))) { l = true; t = true; r = true; b = true }
					}) { c, by ->
						c.consume()
						val dx = by.x / this.size.width
						val dy = by.y / this.size.height
						box = if (l && r) box.translate(dx.coerceIn(-box.left, 1f - box.right), dy.coerceIn(-box.top, 1f - box.bottom)) else Rect(
							if (l) (box.left + dx).coerceIn(0f, box.right - 0.1f) else box.left, if (t) (box.top + dy).coerceIn(0f, box.bottom - 0.1f) else box.top,
							if (r) (box.right + dx).coerceIn(box.left + 0.1f, 1f) else box.right, if (b) (box.bottom + dy).coerceIn(box.top + 0.1f, 1f) else box.bottom
						)
					}
				}) {
					drawRect(Color.White)
					image?.let { drawImage(it, dstSize = IntSize(this.size.width.toInt(), this.size.height.toInt())) }
					val f = Rect(box.left * this.size.width, box.top * this.size.height, box.right * this.size.width, box.bottom * this.size.height)
					val shade = Color.Black.copy(alpha = 0.4f)
					drawRect(shade, Offset.Zero, Size(this.size.width, f.top))
					drawRect(shade, Offset(0f, f.bottom), Size(this.size.width, this.size.height - f.bottom))
					drawRect(shade, Offset(0f, f.top), Size(f.left, f.height))
					drawRect(shade, Offset(f.right, f.top), Size(this.size.width - f.right, f.height))
					drawRect(accent, f.topLeft, f.size, style = Stroke(2.dp.toPx()))
					for (p in listOf(f.topLeft, f.topRight, f.bottomLeft, f.bottomRight)) drawCircle(accent, 6.dp.toPx(), p)
				}
			}
		},
		confirmButton = { TextButton({
			shut()
			val r = RectF(box.left, box.top, box.right, box.bottom).takeIf { it.width() < 0.995f || it.height() < 0.995f }
			app.crop(doc, if (side == Side.EVEN) doc.cropOdd else r, if (side == Side.ODD) doc.cropEven else r)
		}) { Text("Apply") } },
		dismissButton = { TextButton({ shut(); app.crop(doc, null, null) }) { Text("Show whole pages") }; TextButton(shut) { Text("Cancel") } }
	)
}
