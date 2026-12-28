package com.indexium.reader

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** The look from the approved canvas: warm paper colours, line icons, thin borders, no heavy shadows.
 *  App theme (THEME_PLAN.md): the tokens below are the active [Palette], resolved by
 *  [applyTheme] from the user's Light/Dark/System choice ([Store.themeMode]). They are
 *  `var`s, read fresh at every view construction — callers must not cache them across a
 *  theme change; activities [android.app.Activity.recreate] instead. */
object Ui {
	data class Palette(
		val ground: Int, val panel: Int, val card: Int,
		val ink: Int, val muted: Int, val line: Int,
		val accent: Int, val accentFill: Int, val accentSoft: Int,
		val mark: Int, val danger: Int, val dangerOn: Int,
		val rippleColor: Int, val bar: Int,
	)

	private val LIGHT = Palette(
		ground = 0xFFE9E6DF.toInt(), panel = 0xFFF7F5F0.toInt(), card = 0xFFFFFFFF.toInt(),
		ink = 0xFF1C1B19.toInt(), muted = 0xFF6B6862.toInt(), line = 0xFFD9D5CC.toInt(),
		accent = 0xFF0F766E.toInt(), accentFill = 0xFF0F766E.toInt(), accentSoft = 0x1F0F766E,
		mark = 0xFFE07B39.toInt(), danger = 0xFFB3261E.toInt(), dangerOn = 0xFFB3261E.toInt(),
		rippleColor = 0x22000000, bar = 0xF21C1B19.toInt(),
	)

	/** Warm near-black, derived from the Night page colours (PageScrollView.setPageColour).
	 *  [accent] (text/icons on a surface) lightens for contrast; [accentFill] (under white
	 *  text) and [bar] (floats over the page) deliberately stay put. */
	private val DARK = Palette(
		ground = 0xFF1A1917.toInt(), panel = 0xFF242220.toInt(), card = 0xFF2E2B27.toInt(),
		ink = 0xFFF1EDE3.toInt(), muted = 0xFFA8A29A.toInt(), line = 0xFF3D3A35.toInt(),
		accent = 0xFF3EC6B0.toInt(), accentFill = 0xFF0F766E.toInt(), accentSoft = 0x333EC6B0,
		mark = 0xFFE07B39.toInt(), danger = 0xFFB3261E.toInt(), dangerOn = 0xFFFF8A7A.toInt(),
		rippleColor = 0x33FFFFFF, bar = 0xF21C1B19.toInt(),
	)

	private var pal: Palette = LIGHT

	var GROUND: Int = LIGHT.ground
	var PANEL: Int = LIGHT.panel
	var CARD: Int = LIGHT.card
	var INK: Int = LIGHT.ink
	var MUTED: Int = LIGHT.muted
	var LINE: Int = LIGHT.line
	var ACCENT: Int = LIGHT.accent
	var ACCENT_FILL: Int = LIGHT.accentFill
	var ACCENT_SOFT: Int = LIGHT.accentSoft
	var MARK: Int = LIGHT.mark
	var DANGER: Int = LIGHT.danger
	var DANGER_ON: Int = LIGHT.dangerOn
	var RIPPLE: Int = LIGHT.rippleColor
	var DARK_BAR: Int = LIGHT.bar

	/** Whether the Dark palette is in effect for [c] under the user's theme mode. */
	fun isDark(c: Context): Boolean = when (Store.themeMode(c)) {
		Store.THEME_DARK -> true
		Store.THEME_SYSTEM -> (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
		else -> false
	}

	/** Resolves the theme choice into the token vars. Call first in every
	 *  Activity.onCreate, before any view is built. Returns whether Dark is now active. */
	fun applyTheme(c: Context): Boolean {
		loadFonts(c)
		val dark = isDark(c)
		pal = if (dark) DARK else LIGHT
		GROUND = pal.ground; PANEL = pal.panel; CARD = pal.card
		INK = pal.ink; MUTED = pal.muted; LINE = pal.line
		ACCENT = pal.accent; ACCENT_FILL = pal.accentFill; ACCENT_SOFT = pal.accentSoft
		MARK = pal.mark; DANGER = pal.danger; DANGER_ON = pal.dangerOn
		RIPPLE = pal.rippleColor; DARK_BAR = pal.bar
		return dark
	}

	/** Platform-chrome styles (dialogs, activity widgets, popups) follow the same choice. */
	fun dialogStyle(c: Context): Int = if (isDark(c)) R.style.IndexiumDialogDark else R.style.IndexiumDialog
	fun activityStyle(c: Context): Int = if (isDark(c)) R.style.IndexiumThemeDark else R.style.IndexiumTheme
	fun popupContext(c: Context): Context =
		if (isDark(c)) ContextThemeWrapper(c, R.style.IndexiumPopupDark) else c

	/** Bare EditTexts inherit platform text colours; pin them to the palette instead. */
	fun styleEditText(e: EditText): EditText = e.apply {
		setTextColor(INK)
		setHintTextColor(MUTED)
	}

	/** WCAG relative luminance of a colour (alpha ignored). */
	fun luminance(c: Int): Float {
		fun lin(v: Int): Float {
			val s = v / 255f
			return if (s <= 0.03928f) s / 12.92f else Math.pow(((s + 0.055) / 1.055).toDouble(), 2.4).toFloat()
		}
		return 0.2126f * lin(Color.red(c)) + 0.7152f * lin(Color.green(c)) + 0.0722f * lin(Color.blue(c))
	}

	/** WCAG contrast ratio between two colours (1 = identical, 21 = black on white). */
	fun contrast(a: Int, b: Int): Float {
		val x = luminance(a); val y = luminance(b)
		return (maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f)
	}

	/**
	 * [fg] unchanged unless it would (nearly) vanish on [bg] — contrast under 1.6,
	 * e.g. the default document ink on a dark panel or Night page. Then the ink
	 * that reads on [bg]: light ink on a dark ground, dark ink on a light one.
	 * Deliberately keyed to [bg], not to the app theme, so a
	 * field over a white page keeps dark text in Dark chrome and vice-versa.
	 * Palette colours with real contrast (red, blue, …) always pass through.
	 */
	fun readableOn(fg: Int, bg: Int): Int =
		if (contrast(fg, bg) >= 1.6f) fg
		else if (luminance(bg) > 0.18f) 0xFF1C1B19.toInt()
		else 0xFFF1EDE3.toInt()

	// Inter from Android 8; older versions keep the system fonts. SERIF is the heading face.
	var SANS: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
	var SANS_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
	var SERIF: Typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)

	private fun loadFonts(c: Context) {
		if (android.os.Build.VERSION.SDK_INT < 26) return
		try {
			SANS = c.resources.getFont(R.font.inter_regular)
			SANS_MEDIUM = c.resources.getFont(R.font.inter_medium)
			SERIF = c.resources.getFont(R.font.inter_semibold)
		} catch (_: Throwable) { }
	}

	fun portrait(c: Context) = c.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
	/** An upright phone. Tablets (600dp and up) and sideways phones get tabs and small pop-up boxes. */
	fun uprightPhone(c: Context) = portrait(c) && c.resources.configuration.smallestScreenWidthDp < 600

	/** A sideways phone, where height is scarce. */
	fun flatPhone(c: Context) = !portrait(c) && c.resources.configuration.smallestScreenWidthDp < 600

	fun dp(c: Context, v: Float): Int =
		TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics).toInt()

	fun dpf(c: Context, v: Float): Float =
		TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics)

	fun round(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = LINE): GradientDrawable =
		GradientDrawable().apply {
			setColor(color)
			cornerRadius = radius
			if (stroke > 0) setStroke(stroke, strokeColor)
		}

	fun ripple(content: Drawable?, radius: Float = 0f): Drawable {
		val mask = if (radius > 0f) round(Color.WHITE, radius) else ColorDrawable(Color.WHITE)
		return RippleDrawable(ColorStateList.valueOf(RIPPLE), content, mask)
	}

	fun text(c: Context, s: CharSequence, sizeSp: Float = 15f, color: Int = INK, face: Typeface = SANS): TextView =
		TextView(c).apply {
			text = s
			setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
			setTextColor(color)
			typeface = face
			includeFontPadding = false
		}

	fun icon(c: Context, res: Int, tint: Int = INK, sizeDp: Float = 44f, desc: String? = null, onClick: (View) -> Unit): ImageView =
		ImageView(c).apply {
			setImageResource(res)
			imageTintList = ColorStateList.valueOf(tint)
			scaleType = ImageView.ScaleType.CENTER
			background = ripple(null, dpf(c, sizeDp / 2))
			layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
			isClickable = true
			contentDescription = desc
			setOnClickListener { onClick(it) }
		}

	/** A tile with an icon over a label, for docks and sheets.
	 *  The label is always one centred line: it shrinks to fit a narrow tile
	 *  (reflowing automatically on rotation / resize / split-screen) instead
	 *  of wrapping mid-word, and the minimum height keeps every tile in a
	 *  row the same height so icons and labels stay aligned.
	 *  The dock passes device-sized [iconDp]/label sizes (and hides the label
	 *  when a side dock is too short for readable text); sheets keep the defaults. */
	fun tile(c: Context, res: Int, label: String, tint: Int = INK, iconDp: Float = 24f, labelSp: Float = 11.5f,
		minLabelSp: Int = 8, maxLabelSp: Int = 11, minHeightDp: Float = 54f, showLabel: Boolean = true,
		onClick: (View) -> Unit): LinearLayout =
		LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			background = ripple(null, dpf(c, 10f))
			// Small side padding: dock tiles share the screen width equally, so
			// wide padding eats the space a long label needs on a phone.
			val padV = if (minHeightDp < 48f) 3f else 6f
			setPadding(dp(c, 4f), dp(c, padV), dp(c, 4f), dp(c, padV))
			minimumHeight = dp(c, minHeightDp)
			addView(ImageView(c).apply {
				setImageResource(res)
				imageTintList = ColorStateList.valueOf(tint)
			}, LinearLayout.LayoutParams(dp(c, iconDp), dp(c, iconDp)))
			addView(text(c, label, labelSp, tint).apply {
				gravity = Gravity.CENTER
				maxLines = 1
				ellipsize = TextUtils.TruncateAt.END
				contentDescription = label
				visibility = if (showLabel) View.VISIBLE else View.GONE
				if (Build.VERSION.SDK_INT >= 26) {
					setAutoSizeTextTypeUniformWithConfiguration(minLabelSp, maxLabelSp, 1, TypedValue.COMPLEX_UNIT_SP)
				}
				setPadding(0, dp(c, if (showLabel) 4f else 0f), 0, 0)
			}, LinearLayout.LayoutParams(MATCH, WRAP))
			isClickable = true
			setOnClickListener { onClick(it) }
		}

	fun button(c: Context, label: String, filled: Boolean, onClick: (View) -> Unit): TextView =
		text(c, label, 14.5f, if (filled) Color.WHITE else ACCENT, SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			val r = dpf(c, 22f)
			background = ripple(if (filled) round(ACCENT_FILL, r) else round(Color.TRANSPARENT, r, dp(c, 1f), LINE), r)
			setPadding(dp(c, 18f), 0, dp(c, 18f), 0)
			minHeight = dp(c, 44f)
			isClickable = true
			setOnClickListener { onClick(it) }
		}

	fun line(c: Context, vertical: Boolean = false): View = View(c).apply {
		setBackgroundColor(LINE)
		layoutParams = if (vertical) LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT)
		else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
	}

	fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

	fun flp(w: Int, h: Int, gravity: Int) = FrameLayout.LayoutParams(w, h, gravity)

	const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
	const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
}
