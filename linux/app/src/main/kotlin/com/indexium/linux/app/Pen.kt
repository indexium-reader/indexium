package com.indexium.linux.app

import org.lecturestudio.stylus.StylusCursor
import org.lecturestudio.stylus.StylusEvent
import org.lecturestudio.stylus.StylusListener
import org.lecturestudio.stylus.awt.AwtStylusManager
import java.awt.Window

/**
 * What the pen is doing now, from the X11 stylus library. Compose gives the positions but not the
 * pressure. When the library can't start, everything works with an even pressure.
 */
object Pen : StylusListener {
	@Volatile private var last: StylusEvent? = null
	@Volatile private var lastAt = 0L

	fun attach(w: Window) {
		// Throwable: a missing native library is an Error.
		try { AwtStylusManager.getInstance().attachStylusListener(w, this) } catch (t: Throwable) { System.err.println("Pen pressure is not available: $t") }
	}

	fun detach(w: Window) {
		try { AwtStylusManager.getInstance().detachStylusListener(w) } catch (_: Throwable) { }
	}

	private fun got(e: StylusEvent) { last = e; lastAt = System.nanoTime() }
	override fun onCursorChange(e: StylusEvent) = got(e)
	override fun onCursorMove(e: StylusEvent) = got(e)
	override fun onButtonDown(e: StylusEvent) = got(e)
	override fun onButtonUp(e: StylusEvent) = got(e)

	/** The pen's event if it moved just now; a mouse gives none. */
	private fun now(): StylusEvent? = last?.takeIf { System.nanoTime() - lastAt < 150_000_000 && it.cursor != StylusCursor.MOUSE }

	/** 0 to 1, or null when no pen is in use. */
	val pressure: Float? get() = now()?.axesData?.pressure?.toFloat()?.takeIf { it > 0f }
	/** The pen is held upside down. */
	val erasing: Boolean get() = now()?.cursor == StylusCursor.ERASER
}
