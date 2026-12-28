package com.indexium.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Bottom sheets and small dialogs in the canvas style. */
object Sheets {

	fun segment(c: Context, labels: Array<String>, selected: Int, pick: (Int) -> Unit): View {
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)) }
		val views = ArrayList<TextView>()
		fun mark(sel: Int) {
			for ((i, v) in views.withIndex()) {
				v.background = if (i == sel) Ui.round(Ui.CARD, Ui.dpf(c, 8f), Ui.dp(c, 1f), Ui.LINE) else null
				v.setTextColor(if (i == sel) Ui.INK else Ui.MUTED)
			}
		}
		for ((i, l) in labels.withIndex()) {
			val v = Ui.text(c, l, 13.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f))
				isClickable = true
				setOnClickListener { mark(i); pick(i) }
				contentDescription = "Select $l"
			}
			views.add(v)
			row.addView(v, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f)) })
		}
		mark(selected)
		return row
	}


	/** A sheet that slides up from the bottom, with a title and any content. */
	/** [flat] is for a sideways phone: wider, no title, less padding. */
	fun bottom(a: Activity, title: String, content: View, flat: Boolean = false): Dialog {
		val d = Dialog(a)
		d.requestWindowFeature(Window.FEATURE_NO_TITLE)
		val box = LinearLayout(a).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(a, 18f))
			setPadding(Ui.dp(a, 20f), Ui.dp(a, if (flat) 4f else 10f), Ui.dp(a, 20f), Ui.dp(a, if (flat) 8f else 24f))
		}
		// Drag handle with a roomy touch area: swipe down past ~72dp dismisses the sheet (U5).
		val handleWrap = FrameLayout(a).apply {
			layoutParams = LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(a, if (flat) 14f else 22f)).apply { bottomMargin = Ui.dp(a, if (flat) 2f else 10f) }
			addView(View(a).apply { background = Ui.round(Ui.LINE, Ui.dpf(a, 2f)) },
				FrameLayout.LayoutParams(Ui.dp(a, 36f), Ui.dp(a, 4f), Gravity.CENTER))
			var dy0 = 0f; var dragged = false
			setOnTouchListener { _, ev ->
				when (ev.actionMasked) {
					MotionEvent.ACTION_DOWN -> { dy0 = ev.rawY; dragged = false; true }
					MotionEvent.ACTION_MOVE -> {
						val dy = ev.rawY - dy0
						if (dy > Ui.dpf(a, 6f)) { dragged = true; box.translationY = dy }
						dragged
					}
					MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
						if (dragged && ev.rawY - dy0 > Ui.dp(a, 72f)) d.dismiss() else box.translationY = 0f
						dragged = false; true
					}
					else -> dragged
				}
			}
		}
		box.addView(handleWrap)
		if (!flat) box.addView(Ui.text(a, title, 17f, Ui.INK, Ui.SERIF).apply { setPadding(0, 0, 0, Ui.dp(a, 12f)) })
		box.addView(content)
		d.setContentView(box)
		d.window?.let { w ->
			w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
			w.setGravity(Gravity.BOTTOM)
			val wide = a.resources.displayMetrics.widthPixels
			w.setLayout(minOf(wide, Ui.dp(a, if (flat) 760f else 560f)), WindowManager.LayoutParams.WRAP_CONTENT)
			w.setDimAmount(0.25f)
		}
		d.show()
		return d
	}

	/** A small box in the top right corner, under the header buttons. */
	fun corner(a: Activity, title: String, content: View): Dialog {
		val d = Dialog(a)
		d.requestWindowFeature(Window.FEATURE_NO_TITLE)
		val box = LinearLayout(a).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(a, 14f), Ui.dp(a, 1f), Ui.LINE)
			setPadding(Ui.dp(a, 14f), Ui.dp(a, 10f), Ui.dp(a, 14f), Ui.dp(a, 12f))
		}
		box.addView(Ui.text(a, title, 16f, Ui.INK, Ui.SERIF).apply { setPadding(0, 0, 0, Ui.dp(a, 8f)) })
		box.addView(content)
		d.setContentView(box)
		d.window?.let { w ->
			w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
			w.setGravity(Gravity.TOP or Gravity.END)
			w.attributes = w.attributes.apply { x = Ui.dp(a, 8f); y = Ui.dp(a, 56f) }
			w.setLayout(minOf(a.resources.displayMetrics.widthPixels - Ui.dp(a, 16f), Ui.dp(a, 320f)), WindowManager.LayoutParams.WRAP_CONTENT)
			w.setDimAmount(0.08f)
		}
		d.show()
		return d
	}

	/** A row with a label and a switch. */
	fun switchRow(c: Context, label: String, on: Boolean, change: (Boolean) -> Unit): View =
		LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			minimumHeight = Ui.dp(c, 48f)
			contentDescription = "Toggle $label"
			addView(Ui.text(c, label, 15f), Ui.lp(0, Ui.WRAP, 1f))
			val s = Switch(c).apply {
				isChecked = on
				// Platform track/thumb follow the palette instead of the Light activity theme
				// (tint APIs are API 23+; below that the activity's dark style covers it).
				if (android.os.Build.VERSION.SDK_INT >= 23) {
					trackTintList = android.content.res.ColorStateList(
						arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
						intArrayOf(Ui.ACCENT_FILL, Ui.LINE))
					thumbTintList = android.content.res.ColorStateList(
						arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
						intArrayOf(Color.WHITE, if (Ui.isDark(c)) Ui.MUTED else Ui.CARD))
				}
				setOnCheckedChangeListener { _, v -> change(v) }
			}
			addView(s)
			setOnClickListener { s.toggle() }
		}

	/** A plain row that runs [run] when tapped. */
	fun row(c: Context, icon: Int, label: String, run: () -> Unit): View =
		LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			minimumHeight = Ui.dp(c, 50f)
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			contentDescription = "Tap $label"
			addView(android.widget.ImageView(c).apply {
				setImageResource(icon)
				imageTintList = android.content.res.ColorStateList.valueOf(Ui.INK)
			}, LinearLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f)).apply { rightMargin = Ui.dp(c, 16f) })
			addView(Ui.text(c, label, 15f))
			isClickable = true
			setOnClickListener { run() }
		}

	fun askNumber(a: Activity, title: String, hint: String, ok: (Int) -> Unit) {
		val e = Ui.styleEditText(EditText(a)).apply {
			inputType = InputType.TYPE_CLASS_NUMBER
			this.hint = hint
			setSingleLine()
		}
		val pad = LinearLayout(a).apply { setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		val d = AlertDialog.Builder(a, Ui.dialogStyle(a))
			.setTitle(title)
			.setView(pad)
			.setPositiveButton("Go") { _, _ -> e.text.toString().toIntOrNull()?.let(ok) }
			.setNegativeButton("Cancel", null)
			.create()
		e.setOnEditorActionListener { _, _, _ -> e.text.toString().toIntOrNull()?.let(ok); d.dismiss(); true }
		d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
		d.show()
	}

	fun askPassword(a: Activity, wrong: Boolean, ok: (String) -> Unit, cancel: () -> Unit) {
		val e = Ui.styleEditText(EditText(a)).apply {
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
			hint = "Password"
			setSingleLine()
		}
		val pad = LinearLayout(a).apply { setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		AlertDialog.Builder(a, Ui.dialogStyle(a))
			.setTitle(if (wrong) "Wrong password, try again" else "This PDF needs a password")
			.setView(pad)
			.setCancelable(false)
			.setPositiveButton("Open") { _, _ -> ok(e.text.toString()) }
			.setNegativeButton("Cancel") { _, _ -> cancel() }
			.show()
	}

	/** Long text (the Open log) with a Copy button. */
	fun textDialog(a: Activity, title: String, body: String) {
		val tv = TextView(a).apply {
			text = body
			setTextIsSelectable(true)
			typeface = android.graphics.Typeface.MONOSPACE
			textSize = 12f
			setTextColor(Ui.INK)
			setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), Ui.dp(a, 8f))
		}
		val sv = ScrollView(a).apply { addView(tv) }
		AlertDialog.Builder(a, Ui.dialogStyle(a))
			.setTitle(title)
			.setView(sv)
			.setPositiveButton("Copy") { _, _ ->
				val cm = a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
				cm.setPrimaryClip(ClipData.newPlainText(title, body))
				Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
			}
			.setNegativeButton("Close", null)
			.show()
	}

	fun hstack(c: Context, vararg views: View): LinearLayout = LinearLayout(c).apply {
		orientation = LinearLayout.HORIZONTAL
		for (v in views) addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
	}


/** A simple colour picker: swatches, a hex code and an opacity slider.
 *  The returned colour carries the slider's alpha (100% by default, as before);
 *  [PdfEngine] writes it as the annotation's PDF opacity for standard
 *  annotations. With [applyOnSwatch] (tool-strip dot editing) tapping a swatch
 *  applies and closes immediately, like GoodNotes; otherwise swatches just
 *  preview and OK confirms.
 *  [showOpacity] can hide the slider (the text‑colour picker does: PDF rich
 *  text carries RGB only, so an alpha there would be lost in other viewers). */
	fun pickColour(a: Activity, title: String, initial: Int, applyOnSwatch: Boolean = false, showOpacity: Boolean = true, done: (Int) -> Unit) {
		val c = a
		val swatches = intArrayOf(
			0xFFFFD60A.toInt(), 0xFFFFEB3B.toInt(), 0xFFFFE58A.toInt(), 0xFFFF9F0A.toInt(), 0xFFFF6B5E.toInt(), 0xFFFF3B30.toInt(),
			0xFFFF5FA2.toInt(), 0xFFF5B8CF.toInt(), 0xFFB07CF0.toInt(), 0xFFAF52DE.toInt(), 0xFF5E5CE6.toInt(), 0xFF1E5EFF.toInt(),
			0xFF4AA3FF.toInt(), 0xFFA9D4F5.toInt(), 0xFF64D2FF.toInt(), 0xFF30D5C8.toInt(), 0xFF0F766E.toInt(), 0xFF34C759.toInt(),
			0xFFA8E6B8.toInt(), 0xFF00E676.toInt(), 0xFF8E8E93.toInt(), 0xFFA2845E.toInt(), 0xFF1C1B19.toInt(), 0xFFD7263D.toInt()
		)
		// Opacity % from the initial colour's alpha (0 = unset legacy colour → opaque).
		var opacityPct = if (!showOpacity) 100 else Color.alpha(initial).let { if (it == 0) 100 else it * 100 / 255 }
		fun withOpacity(rgb: Int): Int = ((opacityPct * 255 + 50) / 100 shl 24) or (rgb and 0xFFFFFF)
		var chosen = withOpacity(initial)
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 10f), Ui.dp(c, 20f), 0) }
		val preview = View(c).apply { background = Ui.round(chosen, Ui.dpf(c, 10f), 1, Ui.LINE) }
		val hex = Ui.styleEditText(EditText(c)).apply {
			setText(String.format("#%06X", chosen and 0xFFFFFF))
			setSingleLine()
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
		}
		var star: TextView? = null
		var slider: SeekBar? = null
		var pctLabel: TextView? = null
		fun set(col: Int, fromHex: Boolean, adoptAlpha: Boolean = false) {
			// Favourite/recent swatches carry their own opacity: adopt it. Plain
			// swatches and hex keep the slider's current opacity for the new RGB.
			if (adoptAlpha && showOpacity) {
				val a = Color.alpha(col)
				if (a in 1..254) {
					opacityPct = (a * 100 + 127) / 255
					slider?.progress = opacityPct
					pctLabel?.text = opacityPct.toString() + "%"
				}
			}
			chosen = withOpacity(col)
			preview.background = Ui.round(chosen, Ui.dpf(c, 10f), 1, Ui.LINE)
			if (!fromHex) hex.setText(String.format("#%06X", chosen and 0xFFFFFF))
			star?.text = if (Store.favouriteColours(c).contains(chosen)) "★" else "☆"
		}
		fun finish(col: Int) {
			val v = withOpacity(col)
			val r = Store.recentColours(c)
			r.remove(v); r.add(0, v)
			Store.setRecentColours(c, r.take(12))
			done(v)
		}
		var dlg: AlertDialog? = null
		fun colourRow(label: String, cols: List<Int>) {
			if (cols.isEmpty()) return
			box.addView(Ui.text(c, label, 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 5f)) })
			var rrow: LinearLayout? = null
			for ((k, col) in cols.withIndex()) {
				if (k % 6 == 0) { rrow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(rrow) }
				rrow!!.addView(View(c).apply {
					background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), 1, Ui.LINE), Ui.dpf(c, 14f))
					isClickable = true
					setOnClickListener { set(col, false, true); if (applyOnSwatch) { finish(chosen); dlg?.dismiss() } }
				}, LinearLayout.LayoutParams(0, Ui.dp(c, 30f), 1f).apply { setMargins(Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f)) })
			}
		}
		var row: LinearLayout? = null
		for ((k, col) in swatches.withIndex()) {
			if (k % 6 == 0) { row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(row) }
			row!!.addView(View(c).apply {
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 16f), 1, Ui.LINE), Ui.dpf(c, 16f))
				isClickable = true
				setOnClickListener { set(col, false); if (applyOnSwatch) { finish(chosen); dlg?.dismiss() } }
			}, LinearLayout.LayoutParams(0, Ui.dp(c, 36f), 1f).apply { setMargins(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f)) })
		}
		colourRow("Favourites", Store.favouriteColours(c))
		colourRow("Recent", Store.recentColours(c))
		val hr = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		hr.addView(preview, LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 32f)).apply { rightMargin = Ui.dp(c, 12f) })
		hr.addView(hex, Ui.lp(0, Ui.WRAP, 1f))
		star = Ui.text(c, if (Store.favouriteColours(c).contains(chosen)) "★" else "☆", 20f, Ui.ACCENT).apply {
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 4f), Ui.dp(c, 8f))
			isClickable = true
			contentDescription = "Favourite this colour"
			setOnClickListener {
				val favs = Store.favouriteColours(c)
				val v = chosen
				if (v in favs) favs.remove(v) else favs.add(0, v)
				Store.setFavouriteColours(c, favs)
				text = if (v in favs) "★" else "☆"
			}
		}
		hr.addView(star!!)
		box.addView(hr)
		// Opacity: the chosen colour's alpha, previewed on the swatch above.
		pctLabel = Ui.text(c, opacityPct.toString() + "%", 12f, Ui.INK).apply { minWidth = Ui.dp(c, 40f); gravity = Gravity.END }
		slider = SeekBar(c).apply {
			max = 100; progress = opacityPct
			progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
			thumbTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
			setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
				override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
					opacityPct = progress
					pctLabel?.text = progress.toString() + "%"
					chosen = withOpacity(chosen)
					preview.background = Ui.round(chosen, Ui.dpf(c, 10f), 1, Ui.LINE)
					star?.text = if (Store.favouriteColours(c).contains(chosen)) "★" else "☆"
				}
				override fun onStartTrackingTouch(sb: SeekBar?) {}
				override fun onStopTrackingTouch(sb: SeekBar?) {}
			})
		}
		if (showOpacity) box.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(0, Ui.dp(c, 10f), 0, 0)
			addView(Ui.text(c, "Opacity", 12f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
			addView(slider!!, Ui.lp(0, Ui.WRAP, 1f))
			addView(pctLabel!!)
		})
		hex.addTextChangedListener(object : TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: Editable?) {
				val t = s?.toString()?.trim()?.removePrefix("#") ?: return
				if (t.length == 6) t.toIntOrNull(16)?.let { set(it, true) }
			}
		})
		dlg = AlertDialog.Builder(c, Ui.dialogStyle(c)).setTitle(title).setView(box)
			.setPositiveButton("OK") { _, _ -> finish(chosen) }
			.setNegativeButton("Cancel", null).show()
	}

}
