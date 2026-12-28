package com.indexium.linux.app

import androidx.compose.ui.geometry.Offset
import com.indexium.linux.app.PenReader.What
import com.sun.jna.Native
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.Toolkit
import java.awt.Window
import java.awt.AWTEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

/**
 * The pen. Java sees a pen only as a mouse: it merges the movements that wait while the window is busy,
 * which turned strokes into straight lines, and on Wayland desktops it can miss the pen altogether. So the
 * points come from [PenReader] and go into the window as mouse events, one for each point, and what Java
 * makes of the same pen is dropped. Without X11 or its input library the pen stays a mouse.
 *
 * Except for what the reader's thread sets, everything here belongs to the UI thread.
 */
object Pen {
	private class PenEvent(c: Component, id: Int, time: Long, keys: Int, x: Int, y: Int, clicks: Int, button: Int) :
		MouseEvent(c, id, time, keys, x, y, clicks, false, button)

	/** 0 to 1, or null when the pen is up or not in use. */
	var pressure: Float? = null; private set
	/** Degrees from upright. */
	var tilt = 0f; private set
	/** The pen is held upside down. */
	var erasing = false; private set
	/** The button on the pen's side is held. */
	var side = false; private set
	/** A pen event is being handled now. */
	var acting = false; private set
	/** Mouse events have whole numbers; this is the rest of the pen's place, in pixels. */
	var rest = Offset.Zero; private set
	/** How long the last event waited for the window, in milliseconds. */
	var waited = 0L; private set
	var problem: String? = null; private set
	val found get() = (reader?.pens ?: 0) > 0

	/** Says whether the side button rubs out now. Otherwise it is the right mouse button. */
	var sideErases: () -> Boolean = { false }
	/** The pen touched a page or a button. */
	var used: () -> Unit = { }

	private var reader: PenReader? = null
	private var started = false
	private val canvases = HashMap<Long, Canvas>()
	/** Where the pen went down; it stays there until it is lifted. */
	private var held: Canvas? = null
	private var heldButton = 0
	/** Java's own press got through before the pen was known. */
	private var pressedByJava = false

	/** When the pen was last heard of, and since when without a break. */
	@Volatile private var since = 0L
	@Volatile private var lastAt = 0L
	/** The tip is down, or the side button held. */
	@Volatile private var tipDown = false
	@Volatile private var sideDown = false
	@Volatile private var touchedAt = 0L

	private fun start() {
		if (started) return
		started = true
		// Throwable: a missing native library is an Error.
		reader = try { PenReader(::heard) { touchedAt = it } } catch (t: Throwable) {
			problem = t.message ?: t.toString()
			System.err.println("The pen works as a mouse, without pressure: $problem")
			return
		}
		Toolkit.getDefaultToolkit().systemEventQueue.push(object : EventQueue() {
			override fun dispatchEvent(e: AWTEvent) { if (e !is MouseEvent || !isPens(e)) super.dispatchEvent(e) }
		})
	}

	fun attach(w: Window) {
		start()
		if (reader == null) return
		if (w.isShowing) add(w)
		else w.addWindowListener(object : WindowAdapter() {
			override fun windowOpened(e: WindowEvent) { w.removeWindowListener(this); add(w) }
		})
	}

	private fun add(w: Window) {
		val canvas = canvasIn(w) ?: return
		val id = Native.getComponentID(canvas)
		canvases[id] = canvas
		reader?.listen(id)
	}

	fun detach(w: Window) {
		for (id in canvases.filterValues { it === canvasIn(w) }.keys.toList()) { canvases.remove(id); reader?.forget(id) }
		if (held != null && held !in canvases.values) { held = null; pressure = null }
	}

	/** What Compose draws on and listens to. */
	private fun canvasIn(c: Container): Canvas? = c.components.firstNotNullOfOrNull { it as? Canvas ?: (it as? Container)?.let(::canvasIn) }

	/** On the reader's thread. */
	private fun heard(p: PenReader.Point) {
		if (p.at - lastAt > BREAK) since = p.at
		lastAt = p.at
		when (p.what) {
			What.DOWN -> tipDown = true
			What.UP -> tipDown = false
			What.SIDE_DOWN -> sideDown = true
			What.SIDE_UP -> sideDown = false
			What.MOVE -> { }
		}
		// invokeLater keeps every point, where mouse events that wait are merged.
		EventQueue.invokeLater { act(p) }
	}

	/** Whether Java made this event from the pen, or from a palm while the pen is in use. */
	private fun isPens(e: MouseEvent): Boolean {
		if (e is PenEvent || e is MouseWheelEvent || e.component !in canvases.values) return false
		val now = System.currentTimeMillis()
		val pen = e.`when` in since - EARLY..lastAt + BREAK || (tipDown || sideDown) && now - lastAt < LOST
		if (e.button == MouseEvent.BUTTON1) {
			if (!pen && e.id == MouseEvent.MOUSE_PRESSED) pressedByJava = true
			else if (!pen && e.id == MouseEvent.MOUSE_RELEASED) pressedByJava = false
		}
		return pen
	}

	private fun act(p: PenReader.Point) {
		waited = System.currentTimeMillis() - p.at
		val canvas = held ?: canvases[p.window] ?: return
		if (!canvas.isShowing) { held = null; return }
		pressure = p.pressure; tilt = p.tilt; erasing = p.eraser
		val scale = canvas.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
		var x = p.x; var y = p.y
		if (x.isNaN()) { x = lastX; y = lastY }
		lastX = x; lastY = y
		fun send(id: Int, button: Int, down: Int) {
			val ux = Math.floor(x / scale).toInt(); val uy = Math.floor(y / scale).toInt()
			rest = Offset((x - ux * scale).toFloat(), (y - uy * scale).toFloat())
			val keys = keys(p.keys) or when (down) { MouseEvent.BUTTON1 -> InputEvent.BUTTON1_DOWN_MASK; MouseEvent.BUTTON3 -> InputEvent.BUTTON3_DOWN_MASK; else -> 0 }
			acting = true
			try { canvas.dispatchEvent(PenEvent(canvas, id, p.at, keys, ux, uy, if (button == 0) 0 else 1, button)) } finally { acting = false; rest = Offset.Zero }
		}
		when (p.what) {
			What.MOVE -> if (heldButton != 0) send(MouseEvent.MOUSE_DRAGGED, 0, heldButton) else send(MouseEvent.MOUSE_MOVED, 0, 0)
			What.DOWN -> if (heldButton == 0) {
				used()
				held = canvas
				heldButton = if (side && !sideErases()) MouseEvent.BUTTON3 else MouseEvent.BUTTON1
				sideUsed = true
				if (!canvas.isFocusOwner) canvas.requestFocus()
				if (!pressedByJava) send(MouseEvent.MOUSE_PRESSED, heldButton, heldButton)
			}
			What.UP -> if (heldButton != 0) {
				val b = heldButton
				heldButton = 0; held = null; pressedByJava = false
				send(MouseEvent.MOUSE_RELEASED, b, 0)
				pressure = null
			}
			What.SIDE_DOWN -> { side = true; sideUsed = heldButton != 0 }
			What.SIDE_UP -> {
				side = false
				// Clicked in the air, with the tip off the screen.
				if (!sideUsed && !sideErases()) { send(MouseEvent.MOUSE_PRESSED, MouseEvent.BUTTON3, MouseEvent.BUTTON3); send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON3, 0) }
			}
		}
	}

	/** The tip was down since the side button was pressed, so letting go of it is no click. */
	private var sideUsed = false
	private var lastX = 0.0
	private var lastY = 0.0

	private fun keys(x: Int) = (if (x and 1 != 0) InputEvent.SHIFT_DOWN_MASK else 0) or (if (x and 4 != 0) InputEvent.CTRL_DOWN_MASK else 0) or (if (x and 8 != 0) InputEvent.ALT_DOWN_MASK else 0)

	/** A finger touched the screen since [time], so the pointer is moved by it and not by a mouse. */
	fun fingerSince(time: Long) = !acting && touchedAt >= time - EARLY

	/** The pen is gone when nothing is heard of it for this long. Until then a palm does nothing. */
	private const val BREAK = 400L
	private const val EARLY = 100L
	/** A pen that is held down but silent for this long is taken for lost. */
	private const val LOST = 10_000L
}
