package com.indexium.reader

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Customize Tools: one screen with a tab for the lower bar and each long-press menu, a preview, and one list
 * where a switch shows or hides a tool and the dots drag it into place. Changes are saved as they are made.
 */
object Tools {

	private class Surface(
		val tab: String, val note: String, val all: List<String>, val def: List<String>, val max: Int,
		val save: (Context, List<String>) -> Unit, var cur: MutableList<String>
	)

	fun open(a: Activity, onClosed: () -> Unit) {
		val c: Context = a
		val tabs = listOf(
			Surface("Lower bar", "Shown under the page. Other tools are under More; Search and Contents are also at the top.", Store.BAR_ITEMS, Store.BAR_DEFAULT, 6, { x, l -> Store.setMainBar(x, l) }, Store.mainBar(c).toMutableList()),
			Surface("On text", "Shown when you hold selected text. The highlight colours always come first.", Store.TEXT_ITEMS, Store.TEXT_DEFAULT, 7, { x, l -> Store.setTextMenu(x, l) }, Store.textMenu(c).toMutableList()),
			Surface("On empty space", "Shown when you hold an empty place on the page.", Store.EMPTY_ITEMS, Store.EMPTY_DEFAULT, 8, { x, l -> Store.setEmptyMenu(x, l) }, Store.emptyMenu(c).toMutableList())
		)
		var tab = 0
		var show: () -> Unit = {}
		val dlg = Dialog(a, Ui.activityStyle(a))

		val root = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 8f), 0); minimumHeight = Ui.dp(c, 56f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { dlg.dismiss() })
		top.addView(Ui.text(c, "Customize Tools", 20f, Ui.INK, Ui.SERIF).apply { setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, Ui.lp(0, Ui.WRAP, 1f))
		top.addView(Ui.text(c, "Reset", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minHeight = Ui.dp(c, 44f); setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
			background = Ui.ripple(null, Ui.dpf(c, 22f)); isClickable = true; contentDescription = "Reset this tab to default"
			setOnClickListener { val s = tabs[tab]; s.cur = s.def.toMutableList(); s.save(c, s.cur); show() }
		})
		root.addView(top)

		val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 16f), 0, Ui.dp(c, 16f), Ui.dp(c, 24f)) }
		root.addView(ScrollView(c).apply { addView(body) }, Ui.lp(Ui.MATCH, 0, 1f))

		fun card() = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 4f), Ui.dp(c, 8f), Ui.dp(c, 4f))
		}
		fun gap(h: Float) = View(c).also { body.addView(it, LinearLayout.LayoutParams(1, Ui.dp(c, h))) }

		show = {
			val s = tabs[tab]
			body.removeAllViews()
			body.addView(Sheets.segment(c, tabs.map { it.tab }.toTypedArray(), tab) { tab = it; show() })
			gap(12f)

			/* ---- preview ---- */
			val preview = card().apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; minimumHeight = Ui.dp(c, 56f) }
			for (id in s.cur) preview.addView(ImageView(c).apply {
				setImageResource(Store.itemIcon(id)); imageTintList = ColorStateList.valueOf(Ui.INK); contentDescription = Store.itemLabel(id)
			}, LinearLayout.LayoutParams(0, Ui.dp(c, 24f), 1f))
			if (s.cur.isEmpty()) preview.addView(Ui.text(c, "Nothing shown", 13f, Ui.MUTED))
			body.addView(preview)
			body.addView(Ui.text(c, s.note, 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })

			/* ---- one list: shown tools first, in order ---- */
			val list = card()
			val rowH = Ui.dp(c, 52f)
			for (id in s.cur + s.all.filter { it !in s.cur }) {
				val on = id in s.cur
				val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
				val dots = Ui.text(c, if (on) "⋮⋮" else "", 16f, Ui.MUTED).apply { gravity = Gravity.CENTER }
				if (on) {
					dots.contentDescription = "Move " + Store.itemLabel(id)
					var startY = 0f
					var from = 0
					var to = 0
					dots.setOnTouchListener { v, e ->
						when (e.actionMasked) {
							MotionEvent.ACTION_DOWN -> {
								startY = e.rawY; from = s.cur.indexOf(id); to = from
								v.parent.requestDisallowInterceptTouchEvent(true)
								row.elevation = Ui.dpf(c, 6f); row.setBackgroundColor(Ui.CARD)
							}
							MotionEvent.ACTION_MOVE -> {
								val dy = (e.rawY - startY).coerceIn(-from * rowH.toFloat(), (s.cur.size - 1 - from) * rowH.toFloat())
								row.translationY = dy
								to = from + Math.round(dy / rowH)
								for (i in 0 until s.cur.size) if (i != from) list.getChildAt(i).translationY =
									if (i in (from + 1)..to) -rowH.toFloat() else if (i >= to && i < from) rowH.toFloat() else 0f
							}
							MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
								if (to != from) { s.cur.add(to, s.cur.removeAt(from)); s.save(c, s.cur) }
								show()
							}
						}
						true
					}
				}
				row.addView(dots, LinearLayout.LayoutParams(Ui.dp(c, 36f), rowH))
				row.addView(ImageView(c).apply { setImageResource(Store.itemIcon(id)); imageTintList = ColorStateList.valueOf(if (on) Ui.INK else Ui.MUTED) },
					LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 12f) })
				row.addView(Ui.text(c, Store.itemLabel(id), 15f, if (on) Ui.INK else Ui.MUTED), Ui.lp(0, Ui.WRAP, 1f))
				val sw = toggle(c, on, "Show " + Store.itemLabel(id)) {
					if (on) { s.cur.remove(id); s.save(c, s.cur) }
					else if (s.cur.size >= s.max) Toast.makeText(c, "Only ${s.max} fit here. Turn one off first.", Toast.LENGTH_SHORT).show()
					else { s.cur.add(id); s.save(c, s.cur) }
					show()
				}
				row.addView(sw)
				list.addView(row, LinearLayout.LayoutParams(Ui.MATCH, rowH))
			}
			body.addView(list)
			gap(16f)

			/* ---- floating capture button ---- */
			val capture = card().apply { setPadding(Ui.dp(c, 14f), Ui.dp(c, 2f), Ui.dp(c, 14f), Ui.dp(c, 2f)) }
			capture.addView(Sheets.switchRow(c, "Floating capture button", Store.floatingCapture(c)) { Store.setFloatingCapture(c, it); show() })
			if (Store.floatingCapture(c)) capture.addView(Sheets.row(c, R.drawable.ic_crop, "Reset capture button position") {
				Store.setCaptureBtnPosition(c, Float.NaN, Float.NaN); Toast.makeText(c, "Capture button position reset", Toast.LENGTH_SHORT).show()
			})
			body.addView(capture)
		}
		show()

		dlg.setContentView(root)
		dlg.setOnDismissListener { onClosed() }
		dlg.window?.setLayout(Ui.MATCH, Ui.MATCH)
		dlg.window?.statusBarColor = Ui.GROUND
		dlg.show()
	}

	/** A switch in the app's colours; [tapped] rebuilds the list, so the switch never drifts from the saved list. */
	private fun toggle(c: Context, on: Boolean, label: String, tapped: () -> Unit) = Switch(c).apply {
		isChecked = on
		contentDescription = label
		if (android.os.Build.VERSION.SDK_INT >= 23) {
			val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
			trackTintList = ColorStateList(states, intArrayOf(Ui.ACCENT_FILL, Ui.MUTED))
			thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, Ui.MUTED))
		}
		setOnCheckedChangeListener { _, _ -> post { tapped() } }
	}
}
