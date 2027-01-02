package com.indexium.linux.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.indexium.linux.core.Pictures
import kotlin.math.pow

/** A picture that can be shown small and large. */
class Shown(val bytes: ByteArray) {
	val image: ImageBitmap? by lazy { try { org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap() } catch (_: Exception) { null } }
}

/** Pictures being looked at large, beginning with the one at [first]. */
class Preview(val pictures: List<Shown>, val first: Int = 0)

/** Small pictures in a row. A click shows one large; [remove] adds a cross to each. */
@Composable
fun PictureStrip(app: AppState, list: List<Shown>, height: Dp = 84.dp, remove: ((Shown) -> Unit)? = null) =
	Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), Arrangement.spacedBy(8.dp)) {
		list.forEachIndexed { i, p ->
			val im = p.image ?: return@forEachIndexed
			Box {
				Image(
					im, "Picture ${i + 1}, click to see it large",
					Modifier.height(height).widthIn(max = height * 2.2f).aspectRatio((im.width.toFloat() / im.height).coerceIn(0.3f, 2.2f)).clip(RoundedCornerShape(8.dp))
						.background(Color.White).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)).clickable { app.preview = Preview(list, i) },
					contentScale = ContentScale.Crop
				)
				if (remove != null) Box(Modifier.align(Alignment.TopEnd).padding(3.dp).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.9f))) {
					IconBtn(Icons.CLOSE, "Take this picture out", size = 22.dp, tint = Color.Black) { remove(p) }
				}
			}
		}
	}

/** The pictures kept inside note [id], small, or a single one as wide as there is room when [wide]. Read again when the note has another number of them. */
@Composable
fun NotePictures(app: AppState, doc: DocState, page: Int, id: Int, count: Int, height: Dp = 84.dp, wide: Boolean = false) {
	var list by remember(doc, page, id) { mutableStateOf<List<Shown>>(emptyList()) }
	LaunchedEffect(doc, page, id, count) { doc.engine?.loadPictures(page, id) { l -> list = l.map(::Shown) } }
	if (wide) WidePictures(app, list) else if (list.isNotEmpty()) PictureStrip(app, list, height)
}

/** A single picture as wide as there is room, several in a row. */
@Composable
fun WidePictures(app: AppState, list: List<Shown>, remove: ((Shown) -> Unit)? = null) {
	val one = list.singleOrNull()?.image
	if (one == null) { if (list.isNotEmpty()) PictureStrip(app, list, 130.dp, remove); return }
	Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.White).clickable { app.preview = Preview(list) }) {
		Image(one, "Picture, click to see it large", Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(6.dp), contentScale = ContentScale.Fit)
		if (remove != null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xE6FFFFFF))) {
			IconBtn(Icons.CLOSE, "Take this picture out", size = 26.dp, tint = Color.Black) { remove(list[0]) }
		}
	}
}

/** One picture over the whole window. The wheel zooms, dragging moves it, Esc or a click beside it closes. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PreviewWindow(app: AppState) {
	val p = app.preview ?: return
	val since = remember(p) { System.currentTimeMillis() }
	fun close() { app.preview = null }
	var at by remember(p) { mutableStateOf(p.first.coerceIn(p.pictures.indices)) }
	var zoom by remember(p, at) { mutableStateOf(1f) }
	var by by remember(p, at) { mutableStateOf(Offset.Zero) }
	fun zoom(f: Float) { zoom = (zoom * f).coerceIn(0.5f, 12f); if (zoom <= 1f) by = Offset.Zero }
	Dialog(::close, DialogProperties(usePlatformDefaultWidth = false)) {
		Box(
			Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.82f))
				// The second click of a double click must not close what the first one opened.
				.pointerInput(p) { detectTapGestures { if (System.currentTimeMillis() - since > 500) close() } }
				.onPointerEvent(PointerEventType.Scroll) { e -> zoom(1.15f.pow(-e.changes.first().scrollDelta.y).coerceIn(0.75f, 1.34f)) },
			Alignment.Center
		) {
			val im = p.pictures[at].image
			if (im == null) Text("This picture could not be read", color = Color.White)
			else Box(Modifier.fillMaxSize().padding(48.dp, 64.dp, 48.dp, 24.dp), Alignment.Center) {
				Image(
					im, "Picture",
					Modifier.aspectRatio(im.width.toFloat() / im.height).graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = by.x; translationY = by.y }
						.pointerInput(p, at) { detectTapGestures { } }
						.pointerInput(p, at) { detectDragGestures { c, d -> c.consume(); by += d * zoom } }.fillMaxSize(),
					contentScale = ContentScale.Fit
				)
			}
			Row(Modifier.align(Alignment.TopEnd).padding(14.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF22292D)).padding(6.dp, 3.dp), verticalAlignment = Alignment.CenterVertically) {
				val n = p.pictures.size
				if (n > 1) {
					IconBtn(Icons.LEFT, "The one before", enabled = at > 0, tint = Color.White) { at-- }
					Text("${at + 1} of $n", color = Color.White, style = MaterialTheme.typography.bodyMedium)
					IconBtn(Icons.RIGHT, "The next one", enabled = at < n - 1, tint = Color.White) { at++ }
				}
				IconBtn(Icons.MINUS, "Smaller", tint = Color.White) { zoom(1 / 1.3f) }
				IconBtn(Icons.PLUS, "Larger", tint = Color.White) { zoom(1.3f) }
				IconBtn(Icons.COPY, "Copy the picture", tint = Color.White) { Pictures.decode(p.pictures[at].bytes)?.let { Files.copy(it); app.say("Copied") } }
				IconBtn(Icons.CLOSE, "Close (Esc)", tint = Color.White) { close() }
			}
		}
	}
}
