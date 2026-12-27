package com.indexium.linux.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.artifex.mupdf.fitz.PDFWidget
import com.indexium.linux.core.NoteLink
import com.indexium.linux.core.Pictures
import com.indexium.linux.core.TextStyle
import java.io.File

@Composable
fun Dialogs(app: AppState, onPenTest: () -> Unit) {
	// Closed before its action runs, because that may show the next dialog.
	fun shut() { app.dialog = null }
	when (val d = app.dialog) {
		null -> { }
		is Dialog.Write -> NoteEditor(app, d, ::shut)
		is Dialog.Ask -> AskDialog(d, ::shut)
		is Dialog.Confirm -> AlertDialog(
			{ shut(); d.cancelled() }, title = { Text(d.title) }, text = { Text(d.text) },
			confirmButton = { TextButton({ shut(); d.done() }) { Text(d.action) } },
			dismissButton = {
				if (d.other != null) TextButton({ shut(); d.other.second() }) { Text(d.other.first) }
				TextButton({ shut(); d.cancelled() }) { Text("Cancel") }
			}
		)
		is Dialog.Fill -> FillDialog(app, d, ::shut)
		is Dialog.PickNotebook -> PickNotebookDialog(app, d, ::shut)
		is Dialog.NewNotebook -> NewNotebookDialog(app, d, ::shut)
		is Dialog.Crop -> CropDialog(app, d, ::shut)
		is Dialog.Settings -> SettingsDialog(app, d.page, ::shut, onPenTest)
	}
}

fun Modifier.onEnter(action: () -> Unit) = onPreviewKeyEvent {
	(it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)).also { enter -> if (enter) action() }
}

@Composable
private fun AskDialog(d: Dialog.Ask, shut: () -> Unit) {
	var text by remember(d) { mutableStateOf(TextFieldValue(d.text, TextRange(0, d.text.length))) }
	val focus = remember { FocusRequester() }
	LaunchedEffect(d) { focus.requestFocus() }
	fun ok() { shut(); d.done(text.text) }
	AlertDialog(
		shut, title = { Text(d.title) },
		text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus).onEnter(::ok), singleLine = true, label = { Text(d.label) }) },
		confirmButton = { TextButton(::ok) { Text(d.action) } }, dismissButton = { TextButton(shut) { Text("Cancel") } }
	)
}

@Composable
fun PasswordDialog(name: String, wrong: Boolean, onOk: (String) -> Unit, onCancel: () -> Unit) {
	var password by remember { mutableStateOf("") }
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { focus.requestFocus() }
	AlertDialog(
		onCancel, title = { Text("“$name” needs a password") },
		text = {
			OutlinedTextField(
				password, { password = it }, Modifier.focusRequester(focus).onEnter { onOk(password) }, singleLine = true, isError = wrong,
				label = { Text(if (wrong) "Wrong password, try again" else "Password") }, visualTransformation = PasswordVisualTransformation()
			)
		},
		confirmButton = { TextButton({ onOk(password) }) { Text("Open") } }, dismissButton = { TextButton(onCancel) { Text("Cancel") } }
	)
}

@Composable
private fun FillDialog(app: AppState, d: Dialog.Fill, shut: () -> Unit) {
	val f = d.field
	fun set(v: String) { shut(); app.setField(d.doc, d.page, f, v) }
	if (f.type == PDFWidget.TYPE_COMBOBOX || f.type == PDFWidget.TYPE_LISTBOX) AlertDialog(
		shut, title = { Text(f.name.ifBlank { "Choose" }) },
		text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) { for (o in f.options) Choice(o, o == f.value) { set(o) } } },
		confirmButton = { TextButton(shut) { Text("Cancel") } }
	) else {
		var text by remember(d) { mutableStateOf(f.value) }
		val focus = remember { FocusRequester() }
		LaunchedEffect(d) { focus.requestFocus() }
		AlertDialog(
			shut, title = { Text("Fill in") },
			text = {
				OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus).then(if (f.multiline) Modifier else Modifier.onEnter { set(text) }),
					singleLine = !f.multiline, label = { Text(f.name) })
			},
			confirmButton = { TextButton({ set(text) }) { Text("OK") } }, dismissButton = { TextButton(shut) { Text("Cancel") } }
		)
	}
}
