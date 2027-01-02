package com.indexium.linux.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.indexium.linux.core.Notebooks
import com.indexium.linux.core.Subject
import com.indexium.linux.core.Subjects

enum class SettingsPage(val label: String, val icon: String) {
	READING("Reading", Icons.BOOK), NOTEBOOKS("Notebooks", Icons.NOTEBOOK), TOOLS("Tools", Icons.PEN), LIBRARY("Library", Icons.LIBRARY), ABOUT("About", Icons.MORE)
}

@Composable
private fun <T> Pick(title: String, all: List<T>, now: T, label: (T) -> String, onPick: (T) -> Unit) = Column {
	Text(title)
	Row(Modifier.padding(top = 3.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) { for (x in all) Choice(label(x), x == now) { onPick(x) } }
}

@Composable
private fun Toggle(title: String, detail: String, on: Boolean, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
	Column(Modifier.weight(1f)) {
		Text(title)
		if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
	}
	Switch(on, set)
}

@Composable
fun SettingsDialog(app: AppState, first: SettingsPage, shut: () -> Unit, onPenTest: () -> Unit) {
	var page by remember { mutableStateOf(first) }
	AlertDialog(
		shut, modifier = Modifier.width(800.dp), title = { Text("Settings") },
		text = {
			Row(Modifier.fillMaxWidth().height(460.dp), Arrangement.spacedBy(20.dp)) {
				Column(Modifier.width(170.dp), Arrangement.spacedBy(2.dp)) {
					for (p in SettingsPage.entries) Row(
						Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (p == page) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
							.clickable { page = p }.padding(10.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically
					) { Glyph(p.icon, size = 18.dp); Text(p.label) }
				}
				Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(end = 6.dp), Arrangement.spacedBy(14.dp)) {
					when (page) {
						SettingsPage.READING -> Reading(app)
						SettingsPage.NOTEBOOKS -> NotebookSettings(app)
						SettingsPage.TOOLS -> ToolSettings(app, onPenTest)
						SettingsPage.LIBRARY -> LibrarySettings(app)
						SettingsPage.ABOUT -> About(app)
					}
				}
			}
		},
		confirmButton = { TextButton(shut) { Text("Close") } }
	)
}

@Composable
private fun Reading(app: AppState) {
	val s = app.settings
	Pick("Window", Theme.entries, s.theme, Theme::label) { s.theme = it }
	Pick("Size of the words in the window", TextSize.entries, s.textSize, TextSize::label) { s.textSize = it }
	Pick("Page colour", PageColour.entries, s.pageColour, PageColour::label) { app.usualLook { s.pageColour = it } }
	Toggle("Night pages in a dark window", "When the window is dark, day pages are shown as night pages.", s.pagesFollowTheme) { app.usualLook { s.pagesFollowTheme = it } }
	Pick("Page layout", Layout.entries, s.layout, Layout::label) { app.usualLayout(it) }
	Toggle("Save by itself", "Writes changes into the PDF a moment after you make them. Notebooks always do.", s.autosave) { on ->
		s.autosave = on
		// Already-open PDFs follow the switch now, not only after their next change.
		for (d in app.tabs + listOfNotNull(app.notebook)) d.autosaveNow()
	}
	Toggle("Blank pages in a book", "Adds an empty page to any PDF for your notes. The first time, your copy is saved in Indexium Copies so the original stays untouched.", s.blankPages) { s.blankPages = it }
}

@Composable
private fun NotebookSettings(app: AppState) {
	val s = app.settings
	Pick("Where a notebook opens", Place.entries, s.notebookPlace, Place::label) { s.notebookPlace = it }
	Toggle("Put a floating notebook away when you click the book", "F8 or the Notebook button brings it back.", s.notebookAutoHide) { s.notebookAutoHide = it }
	Toggle("Type anywhere", "Clicking an empty place in a notebook starts typing there.", s.directTyping) { s.directTyping = it }
	Pick("Paper for new pages", Notebooks.PAPERS.indices.toList(), s.paper, { Notebooks.PAPERS[it] }) { s.paper = it }
	Pick("A new notebook is first offered", listOf(false, true), s.subjectNotebooks, { if (it) "For the subject" else "For the book" }) { s.subjectNotebooks = it }
	Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
		Column(Modifier.weight(1f)) { Text("Notebooks folder"); Text(s.notebooksFolder, style = MaterialTheme.typography.bodySmall) }
		TextButton({ Files.chooseFolder("Folder for notebooks", app.notebookFolder())?.let { s.notebooksFolder = it.path; app.libraryChanged() } }) { Text("Change…") }
	}
}

@Composable
private fun ToolSettings(app: AppState, onPenTest: () -> Unit) {
	val s = app.settings
	Toggle("Names under the tools", "", s.toolNames) { s.toolNames = it }
	if (s.noteKinds.isNotEmpty()) Text("Your kinds of note")
	for (k in s.noteKinds) Row(verticalAlignment = Alignment.CenterVertically) {
		ColourDot(k.colour) { }
		Text(k.name, Modifier.weight(1f))
		IconBtn(Icons.TRASH, "Remove this kind (notes keep their name)", size = 28.dp) { s.noteKinds -= k }
	}
	if (s.stamps.isNotEmpty()) Text("Stamps")
	for (x in s.stamps) Row(verticalAlignment = Alignment.CenterVertically) {
		ColourDot(x.colour) { }
		Text(x.label, Modifier.weight(1f))
		IconBtn(Icons.TRASH, "Remove this stamp", enabled = s.stamps.size > 1, size = 28.dp) { s.stamps -= x }
	}
	Toggle("Pen pressure", "Pressing harder draws a wider line.", s.pressure) { s.pressure = it }
	TextButton(onPenTest) { Text("Pen test…") }
}

@Composable
private fun LibrarySettings(app: AppState) {
	val s = app.settings
	Toggle("Books as a list", "Instead of covers.", s.libraryList) { s.libraryList = it }
	Toggle("Sort books by subject", "From their names and what is written in them. It learns from the books you move by hand.", s.subjects) { s.subjects = it; app.libraryChanged() }
	if (s.subjects) SubjectList(app)
}

/** The user's own subjects and the words that find their books. */
@Composable
private fun SubjectList(app: AppState) = Column {
	val mine = app.libraryChanges.let { app.library.subjects.toList() }
	val back = { app.dialog = Dialog.Settings(SettingsPage.LIBRARY) }
	for (x in mine) Row(verticalAlignment = Alignment.CenterVertically) {
		Text("${x.name}: ${x.words.joinToString(", ")}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
		IconBtn(Icons.EDIT, "Change", size = 28.dp) { app.editSubject(x, back) }
		IconBtn(Icons.TRASH, "Remove this subject", size = 28.dp) { app.library.deleteSubject(x); app.libraryChanged() }
	}
	TextButton({ app.editSubject(null, back) }) { Text("Add a subject…") }
	val others = remember(app.libraryChanges) { app.library.all.filter { app.library.subjectOf(it) == Subjects.OTHER }.map { it.name + " " + it.words.orEmpty() } }
	val ideas = remember(others) { Subjects.suggestions(others) }
	if (ideas.isNotEmpty()) {
		Text("Words in several unsorted books. Click one to make it a subject:", style = MaterialTheme.typography.bodySmall)
		Row { for (w in ideas.take(6)) Choice(w, false) { app.editSubject(Subject(w.replaceFirstChar(Char::uppercase), listOf(w)), back, new = true) } }
	}
}

@Composable
private fun About(app: AppState) {
	Text("Indexium for Linux", style = MaterialTheme.typography.titleLarge)
	Text("Version $VERSION · by Faisol Kabir")
	Text("Free software under the GNU AGPL 3.0. PDFs are drawn by MuPDF.")
	Row {
		TextButton({ app.browse("https://www.gnu.org/licenses/agpl-3.0.html") }) { Text("Licence") }
		TextButton({
			Files.copy("Indexium for Linux $VERSION · ${System.getProperty("os.name")} ${System.getProperty("os.version")} · ${System.getenv("XDG_CURRENT_DESKTOP").orEmpty()} ${System.getenv("XDG_SESSION_TYPE").orEmpty()} · Java ${System.getProperty("java.version")}")
			app.say("Copied. Nothing was sent.")
		}) { Text("Copy version and system") }
		app.book?.let { d -> TextButton({ Files.copy(d.log); app.say("The log of “${d.title}” is copied") }) { Text("Copy this PDF's log") } }
	}
	Text("Keys", style = MaterialTheme.typography.titleMedium)
	for ((k, what) in KEYS) Row { Text(k, Modifier.width(150.dp), color = MaterialTheme.colorScheme.primary); Text(what) }
}

const val VERSION = "0.4.2"

private val KEYS = listOf(
	"Ctrl+O, Ctrl+W" to "Open, close", "Ctrl+Tab" to "Next tab", "Ctrl+F, F3" to "Search, next one", "F8" to "Notebook", "F9" to "Contents", "F11" to "Only the pages",
	"H P M E" to "Highlight, pen, marker, eraser", "N T B A" to "Note, type, text box, capture", "Esc" to "Let go", "Ctrl+Z, Ctrl+Shift+Z" to "Undo, redo",
	"Ctrl+L, Tab" to "Bullet points, one step in", "Ctrl+S" to "Save now", "Ctrl+D, Del" to "Duplicate, delete", "Alt+Left" to "Back to where you were", "Space" to "One screen on; hold it to drag the page",
)
