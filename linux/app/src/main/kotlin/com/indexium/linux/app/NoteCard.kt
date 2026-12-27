package com.indexium.linux.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.indexium.linux.core.Annot
import com.indexium.linux.core.NoteLink
import com.indexium.linux.core.Pictures
import com.indexium.linux.core.TextStyle
import java.io.File
import kotlin.math.roundToInt

private val WIDTH = 440.dp
/** How large a point of a note's words is on its card, in sp. */
private const val SCALE = 1.3f

@Composable
private fun onDark() = MaterialTheme.colorScheme.surfaceContainerHigh.luminance() < 0.5f

/** The note's colour along the top of its card. */
@Composable
private fun Edge(c: Int) = Box(Modifier.fillMaxWidth().height(4.dp).background(Color(c or (0xFF shl 24))))

@Composable
private fun Replies(list: List<Annot>) {
	for (r in list) Row(
		Modifier.fillMaxWidth().padding(16.dp, 0.dp, 16.dp, 8.dp).clip(RoundedCornerShape(9.dp)).background(MaterialTheme.colorScheme.background).padding(12.dp, 8.dp), Arrangement.spacedBy(8.dp)
	) {
		Glyph(Icons.REPLY, "Reply", 16.dp, MaterialTheme.colorScheme.onSurfaceVariant)
		Text(r.text, style = MaterialTheme.typography.bodyMedium)
	}
}

/** A clicked note: its words, pictures and replies, and what can be done with it. */
@Composable
fun NoteCard(app: AppState, doc: DocState, page: Int, a: Annot, replies: List<Annot>) = Column(Modifier.width(WIDTH)) {
	Edge(a.color)
	Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(top = 10.dp)) {
		if (a.cat.isNotEmpty()) Text(a.cat, Modifier.padding(20.dp, 0.dp), MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
		val words = a.contents
		if (words.isNotBlank() || a.pics == 0) {
			val style = a.style
			val text = remember(words, style?.json()) { RichText(words, style?.copy() ?: TextStyle(pt = 12)) }
			val blank = words.isBlank()
			Text(
				if (blank) AnnotatedString("Click to write here") else text.shown(SCALE, onDark()).filter(AnnotatedString(words)).text,
				Modifier.fillMaxWidth().clickable { app.editNote(doc, page, a) }.padding(20.dp, 6.dp, 20.dp, 12.dp),
				color = if (blank) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface, fontFamily = text.family, lineHeight = 1.4.em
			)
		}
		if (a.pics > 0) Box(Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp)) { NotePictures(app, doc, page, a.id, a.pics, wide = true) }
		Replies(replies)
	}
	HorizontalDivider()
	Row(Modifier.fillMaxWidth().padding(10.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
		ColourButton(app.settings, a.color) { app.recolour(doc, page, a, it) }
		NoteButtons(app, doc, page, a, card = true)
		Spacer(Modifier.weight(1f))
		IconBtn(Icons.TRASH, "Delete (Del)") { app.delete(doc) }
	}
}

/** Writes a note or a text box in a card beside its place on the page: words and their look, pictures, files and a link. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun NoteEditor(app: AppState, d: Dialog.Write, shut: () -> Unit) {
	val note = d.note
	val text = remember(d) { RichText(d.text, d.style) }
	var icon by remember(d) { mutableStateOf(note?.icon?.ifEmpty { null } ?: "Note") }
	var colour by remember(d) { mutableStateOf<Int?>(null) }
	var kind by remember(d) { mutableStateOf(note?.cat?.takeIf { it.isNotEmpty() }?.let { NoteKind(it, note.icon, note.color) }) }
	val pictures = remember(d) { mutableStateListOf<Shown>() }
	val files = remember(d) { mutableStateListOf<File>() }
	var link by remember(d) { mutableStateOf(note?.link) }
	var linkChanged by remember(d) { mutableStateOf(false) }
	var naming by remember(d) { mutableStateOf(false) }
	val focus = remember { FocusRequester() }
	LaunchedEffect(d) { focus.requestFocus() }
	val shade = colour ?: note?.color ?: if (d.sticky) app.tools.colour(Tool.NOTE) else app.settings.colours[0]

	fun add(im: java.awt.image.BufferedImage) { pictures.add(Shown(Pictures.jpeg(im))) }
	fun paste() { Files.pastedPicture()?.let(::add) ?: app.say("There is no picture on the clipboard") }
	fun done() {
		shut()
		app.settings.textStyle = text.style.base()
		d.done(Written(text.value.text, text.style, icon, pictures.map { it.bytes }, files.toList(), link, linkChanged, kind, colour))
	}
	/** Esc keeps what was written, as it does on the page. */
	fun leave() = if (note == null && text.value.text.isBlank() && pictures.isEmpty() && files.isEmpty() && !linkChanged) shut() else done()

	Dialog(::leave, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, scrimColor = Color.Black.copy(alpha = 0.12f))) {
		Box(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
			// An open menu does not get the keys itself.
			val menu = OpenMenu.close
			if (e.key == Key.Escape && e.type == KeyEventType.KeyDown && menu != null) { menu(); true } else false
		}) {
			val at = d.place?.let { d.doc.toView(d.page, it).translate(d.doc.inWindow.topLeft) }
			Surface(
				Modifier.layout { m, room ->
					val p = m.measure(room.copy(minWidth = 0, minHeight = 0))
					val gap = 12.dp.roundToPx()
					val far = room.maxWidth - p.width - gap
					val x = when {
						at == null -> far / 2
						at.right + gap <= far -> at.right.roundToInt() + gap
						at.left - gap - p.width >= gap -> at.left.roundToInt() - gap - p.width
						else -> far
					}
					val y = at?.top?.roundToInt() ?: ((room.maxHeight - p.height) / 2)
					layout(room.maxWidth, room.maxHeight) { p.place(x.coerceIn(0, maxOf(0, far)), y.coerceIn(gap, maxOf(gap, room.maxHeight - p.height - gap))) }
				}.width(WIDTH),
				RoundedCornerShape(16.dp), MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 16.dp, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
			) {
				Column {
					Edge(shade)
					Row(Modifier.fillMaxWidth().padding(14.dp, 6.dp, 8.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
						if (d.sticky) {
							ColourButton(app.settings, shade) { colour = it }
							KindButton(app, kind, icon, { kind = it; if (it != null) { icon = it.icon; colour = it.colour } }, { icon = it }) { naming = true }
							Spacer(Modifier.weight(1f))
						} else Text(d.title, Modifier.weight(1f).padding(6.dp, 6.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
						IconBtn(Icons.CLOSE, if (note == null) "Don't keep it" else "Leave it as it was") { shut() }
					}
					if (naming) KindName { name ->
						naming = false
						if (name.isNotEmpty()) NoteKind(name, icon, shade).let { k -> app.settings.noteKinds = app.settings.noteKinds.filter { it.name != name } + k; kind = k; colour = k.colour }
						focus.requestFocus()
					}
					Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
						BasicTextField(
							text.value, text::type,
							Modifier.fillMaxWidth().padding(20.dp, 6.dp, 20.dp, 12.dp).heightIn(min = 72.dp).focusRequester(focus).onPreviewKeyEvent {
								when {
									text.key(it) -> true
									it.type != KeyEventType.KeyDown || !it.isCtrlPressed -> false
									it.key == Key.Enter -> { done(); true }
									it.key == Key.V && Files.hasOnlyPicture() -> { paste(); true }
									else -> false
								}
							},
							textStyle = androidx.compose.ui.text.TextStyle(fontFamily = text.family, fontSize = (text.style.pt * SCALE).sp, lineHeight = 1.4.em),
							visualTransformation = text.shown(SCALE, onDark()), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)
						)
						if (note != null && note.pics > 0) Box(Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp)) { NotePictures(app, d.doc, d.page, note.id, note.pics, wide = true) }
						if (pictures.isNotEmpty()) Box(Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp)) { WidePictures(app, pictures.toList()) { pictures.remove(it) } }
						if (note != null) Replies(d.doc.notes[d.page].orEmpty().filter { it.replyTo == note.id })
						val parts = listOfNotNull((files.size + (note?.files?.size ?: 0)).takeIf { it > 0 }?.let { app.count(it, "file") }, link?.chip(null))
						if (parts.isNotEmpty()) Row(Modifier.padding(20.dp, 0.dp, 12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
							Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
							if (link != null) IconBtn(Icons.CLOSE, "Take the link away", size = 24.dp) { link = null; linkChanged = true }
						}
					}
					HorizontalDivider()
					Row(Modifier.fillMaxWidth().padding(8.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
						WordButtons(app, text)
						Spacer(Modifier.weight(1f))
						MenuBtn(Icons.PICTURE, "Add a picture") { close ->
							MenuItem("Paste (Ctrl+V)", Icons.PASTE) { close(); paste() }
							MenuItem("From a file…", Icons.FOLDER) { close(); for (f in Files.choosePictures()) try { add(Pictures.load(f)) } catch (_: Exception) { app.say("${f.name} could not be read as a picture") } }
						}
						IconBtn(Icons.CLIP, "Keep a file in the note") { files.addAll(Files.chooseAny()) }
						IconBtn(Icons.LINK, "Add the copied link: a web address or a place in a PDF") {
							val l = NoteLink.fromClip(Files.pastedText())
							if (l == null) app.say("Copy a web address or a link to a place first") else { link = l; linkChanged = true }
						}
						Hint("Ctrl+Enter") {
							Text(
								"Done", Modifier.padding(start = 8.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.primary).clickable(onClick = ::done).padding(18.dp, 7.dp),
								MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge
							)
						}
					}
				}
			}
		}
	}
}

/** Bold, italic and bullet points, with size, font and colour behind one button. */
@Composable
private fun WordButtons(app: AppState, text: RichText) {
	val now = text.now
	Choice("B", now[1] == 1) { text.bold() }
	Choice("I", now[2] == 1) { text.italic() }
	BulletButtons(text)
	var open by remember { mutableStateOf(false) }
	Box {
		Hint("Size, font and colour") { Choice("Aa", open) { open = true } }
		Menu(open, { open = false }) {
			Row(Modifier.padding(8.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) { SizeAndFont(text) }
			AllColours(app.settings, now[0]) { text.colour(it) }
		}
	}
}

/** What sort of note it is: the user's own kinds, and the sign it has on the page. */
@Composable
private fun KindButton(app: AppState, kind: NoteKind?, icon: String, onKind: (NoteKind?) -> Unit, onSign: (String) -> Unit, onNew: () -> Unit) {
	var open by remember { mutableStateOf(false) }
	Box {
		Row(Modifier.clip(RoundedCornerShape(9.dp)).clickable { open = true }.padding(8.dp, 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
			Text(kind?.name ?: icon, style = MaterialTheme.typography.titleSmall, maxLines = 1)
			Glyph(Icons.DOWN, size = 14.dp)
		}
		Menu(open, { open = false }) {
			@Composable fun title(t: String) = Text(t, Modifier.padding(14.dp, 6.dp, 14.dp, 0.dp), MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
			title("Kind")
			MenuItem("Plain", checked = kind == null) { open = false; onKind(null) }
			for (k in app.settings.noteKinds) MenuItem(k.name, checked = kind?.name == k.name) { open = false; onKind(k) }
			MenuItem("New kind…", Icons.PLUS) { open = false; onNew() }
			HorizontalDivider()
			title("Sign on the page")
			for (n in listOf("Note", "Comment", "Help", "Insert", "Key", "Paragraph")) MenuItem(n, checked = icon == n) { open = false; onSign(n) }
		}
	}
}

@Composable
private fun KindName(done: (String) -> Unit) {
	var name by remember { mutableStateOf("") }
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { focus.requestFocus() }
	OutlinedTextField(name, { name = it.take(30) }, Modifier.fillMaxWidth().padding(16.dp, 4.dp).focusRequester(focus).onEnter { done(name.trim()) }, singleLine = true, placeholder = { Text("Name of the new kind, then Enter") })
}
