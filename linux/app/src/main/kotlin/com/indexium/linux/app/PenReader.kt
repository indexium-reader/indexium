package com.indexium.linux.app

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.NativeLongByReference
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.hypot

/**
 * Reads the pen's own device from X11 (XInput 2), on its own connection and thread, so that no point is
 * lost while the window is busy. Works the same through XWayland, where the pen's device often appears
 * only after the app has started.
 */
internal class PenReader(private val got: (Point) -> Unit, private val touched: (Long) -> Unit) {
	enum class What { MOVE, DOWN, UP, SIDE_DOWN, SIDE_UP }

	/**
	 * What the pen did at [x], [y] in this [window], in real pixels. The window is 0 when the pen was
	 * taken away while it was down.
	 */
	class Point(
		val what: What, val window: Long, val x: Double, val y: Double, val pressure: Float?, val tilt: Float,
		val eraser: Boolean, val keys: Int, val at: Long = System.currentTimeMillis()
	)

	@Suppress("FunctionName")
	private interface X11 : Library {
		fun XOpenDisplay(name: String?): Pointer?
		fun XDefaultRootWindow(d: Pointer): NativeLong
		fun XConnectionNumber(d: Pointer): Int
		fun XQueryExtension(d: Pointer, name: String, opcode: IntByReference, event: IntByReference, error: IntByReference): Int
		fun XInternAtom(d: Pointer, name: String, onlyIfExists: Int): NativeLong
		fun XPending(d: Pointer): Int
		fun XNextEvent(d: Pointer, event: Pointer): Int
		fun XGetEventData(d: Pointer, cookie: Pointer): Int
		fun XFreeEventData(d: Pointer, cookie: Pointer)
		fun XTranslateCoordinates(d: Pointer, from: NativeLong, to: NativeLong, x: Int, y: Int, toX: IntByReference, toY: IntByReference, child: NativeLongByReference): Int
		fun XGetWindowAttributes(d: Pointer, w: NativeLong, attributes: Pointer): Int
		fun XFlush(d: Pointer): Int
	}

	@Suppress("FunctionName")
	private interface Xi : Library {
		fun XIQueryVersion(d: Pointer, major: IntByReference, minor: IntByReference): Int
		fun XIQueryDevice(d: Pointer, device: Int, count: IntByReference): Pointer?
		fun XIFreeDeviceInfo(info: Pointer)
		fun XISelectEvents(d: Pointer, window: NativeLong, masks: Pointer, count: Int): Int
	}

	private interface C : Library {
		fun poll(fds: Pointer, count: NativeLong, timeout: Int): Int
		fun pipe(fds: IntArray): Int
		fun write(fd: Int, data: ByteArray, size: NativeLong): NativeLong
		fun read(fd: Int, data: ByteArray, size: NativeLong): NativeLong
	}

	private class Axis(val number: Int, val min: Double, val max: Double)
	private class Device(val eraser: Boolean, val acrossX: Axis, val acrossY: Axis, val pressure: Axis, val tiltX: Int, val tiltY: Int) {
		var down = false
		/** Where it went down, or was last. */
		var window = 0L
		var corner = 0 to 0
		val last = HashMap<Int, Double>()
	}

	private val x = Native.load("libX11.so.6", X11::class.java)
	private val xi = Native.load("libXi.so.6", Xi::class.java)
	private val c = Native.load("c", C::class.java)
	private val d = x.XOpenDisplay(null) ?: error("there is no X11 display")
	private val root = x.XDefaultRootWindow(d)
	private val opcode = IntByReference()
	private val wake = IntArray(2)
	/** The screen's XWindowAttributes, for its size. */
	private val screen = Memory(ATTRIBUTES)
	private val asked = ConcurrentLinkedQueue<() -> Unit>()
	/** The windows to listen in. Only the thread touches it. */
	private val windows = LinkedHashSet<Long>()
	private val devices = ConcurrentHashMap<Int, Device>()
	@Volatile private var wayland = false

	val pens get() = devices.size

	init {
		check(x.XQueryExtension(d, "XInputExtension", opcode, IntByReference(), IntByReference()) != 0) { "the X server has no XInput" }
		check(xi.XIQueryVersion(d, IntByReference(2), IntByReference(2)) == 0) { "the X server has no XInput 2" }
		check(c.pipe(wake) == 0) { "no pipe" }
		thread(isDaemon = true, name = "Pen") { run() }
	}

	fun listen(window: Long) = ask { if (windows.add(window)) select(window) }
	/** The window is gone or about to be, and what was selected in it with it. */
	fun forget(window: Long) = ask { windows.remove(window) }

	private fun ask(what: () -> Unit) { asked.add(what); c.write(wake[1], ByteArray(1), NativeLong(1)) }

	private fun run() {
		choose(root.toLong(), ALL_DEVICES, HIERARCHY)
		// Raw touches only tell that a finger is there. They take nothing away from the window.
		choose(root.toLong(), ALL_MASTERS, RAW_TOUCH_BEGIN)
		findPens()
		val fds = Memory(16)
		fds.setInt(0, x.XConnectionNumber(d)); fds.setInt(8, wake[0])
		val event = Memory(24L * 8)
		while (true) {
			while (true) asked.poll()?.invoke() ?: break
			while (x.XPending(d) > 0) {
				x.XNextEvent(d, event)
				// The places of the fields are those of 64-bit Xlib: XGenericEventCookie.
				if (event.getInt(0) != GENERIC || event.getInt(32) != opcode.value || x.XGetEventData(d, event) == 0) continue
				try { take(event.getInt(36), event.getPointer(48)) } finally { x.XFreeEventData(d, event) }
			}
			x.XFlush(d)
			fds.setInt(4, POLL_IN); fds.setInt(12, POLL_IN)
			c.poll(fds, NativeLong(2), -1)
			if (fds.getShort(14).toInt() != 0) c.read(wake[0], ByteArray(64), NativeLong(64))
		}
	}

	private fun choose(window: Long, device: Int, vararg events: Int) {
		val bits = Memory(4).apply { clear() }
		for (e in events) bits.setByte(e / 8L, (bits.getByte(e / 8L).toInt() or (1 shl (e % 8))).toByte())
		val mask = Memory(16)
		mask.setInt(0, device); mask.setInt(4, 4); mask.setPointer(8, bits)
		xi.XISelectEvents(d, NativeLong(window), mask, 1)
	}

	private fun select(window: Long) { for (id in devices.keys) choose(window, id, BUTTON_DOWN, BUTTON_UP, MOTION) }

	/** Pens and their eraser ends are devices with pressure that aren't touchscreens. */
	private fun findPens() {
		val acrossX = x.XInternAtom(d, "Abs X", 0)
		val acrossY = x.XInternAtom(d, "Abs Y", 0)
		val pressure = x.XInternAtom(d, "Abs Pressure", 0)
		val tiltX = x.XInternAtom(d, "Abs Tilt X", 0)
		val tiltY = x.XInternAtom(d, "Abs Tilt Y", 0)
		val count = IntByReference()
		val all = xi.XIQueryDevice(d, ALL_DEVICES, count) ?: return
		val found = HashMap<Int, Device>()
		for (i in 0 until count.value) {
			val info = all.share(i * 40L)
			val name = info.getPointer(8)?.getString(0).orEmpty().lowercase()
			if (name.startsWith("xwayland")) wayland = true
			if (info.getInt(16) != SLAVE_POINTER || name.endsWith(" pad")) continue
			val axes = HashMap<NativeLong, Axis>()
			var touch = false
			for (k in 0 until info.getInt(28)) {
				val cls = info.getPointer(32).getPointer(k * 8L)
				when (cls.getInt(0)) {
					TOUCH_CLASS -> touch = true
					VALUATOR_CLASS -> axes[cls.getNativeLong(16)] = Axis(cls.getInt(8), cls.getDouble(24), cls.getDouble(32))
				}
			}
			val across = axes[acrossX] ?: continue
			val down = axes[acrossY] ?: continue
			val p = axes[pressure] ?: continue
			if (touch || p.max <= p.min) continue
			found[info.getInt(0)] = Device("eraser" in name, across, down, p, axes[tiltX]?.number ?: -1, axes[tiltY]?.number ?: -1)
		}
		xi.XIFreeDeviceInfo(all)
		for (gone in devices.keys - found.keys) devices.remove(gone)?.let { if (it.down) got(Point(What.UP, 0, Double.NaN, Double.NaN, null, 0f, it.eraser, 0)) }
		for ((id, dev) in found) if (devices.putIfAbsent(id, dev) == null) {
			for (w in windows) choose(w, id, BUTTON_DOWN, BUTTON_UP, MOTION)
			// XWayland loses track of the window under the pen when the mouse isn't in it, and says "the screen".
			if (wayland) choose(root.toLong(), id, BUTTON_DOWN, BUTTON_UP, MOTION)
		}
	}

	private fun take(type: Int, e: Pointer) {
		if (type == HIERARCHY) { findPens(); return }
		if (type == RAW_TOUCH_BEGIN) { touched(System.currentTimeMillis()); return }
		// XIDeviceEvent, in 64-bit Xlib.
		val dev = devices[e.getInt(48)] ?: return
		val values = e.getPointer(160)
		val mask = e.getPointer(152)
		var n = 0
		for (i in 0 until e.getInt(144) * 8) if (mask.getByte(i / 8L).toInt() shr (i % 8) and 1 != 0) dev.last[i] = values.getDouble(8L * n++)
		val button = e.getInt(56)
		val what = when {
			type == MOTION -> What.MOVE
			button == 1 -> if (type == BUTTON_DOWN) What.DOWN else What.UP
			button == 2 || button == 3 -> if (type == BUTTON_DOWN) What.SIDE_DOWN else What.SIDE_UP
			else -> return
		}
		// The event's own place is where the pointer was before it, maybe under a palm. The axes are the pen's.
		if (!dev.down) x.XGetWindowAttributes(d, root, screen)
		val px = across(dev, dev.acrossX, screen.getInt(8)) ?: return
		val py = across(dev, dev.acrossY, screen.getInt(12)) ?: return
		if (!dev.down) {
			val window = e.getNativeLong(72)
			// With a child of the screen it is in another app's window, and not lost.
			dev.window = if (window != root) window.toLong() else if (e.getNativeLong(80).toLong() == 0L) under(px, py) else 0
			if (dev.window != 0L) dev.corner = corner(dev.window) ?: return
		}
		if (dev.window == 0L) return
		if (what == What.DOWN) dev.down = true else if (what == What.UP) dev.down = false
		val p = dev.pressure
		val pressure = dev.last[p.number]?.let { ((it - p.min) / (p.max - p.min)).toFloat().coerceIn(0f, 1f) }?.takeIf { it > 0f }
		val tilt = hypot(dev.last[dev.tiltX] ?: 0.0, dev.last[dev.tiltY] ?: 0.0).toFloat()
		got(Point(
			what, dev.window, px - dev.corner.first, py - dev.corner.second, pressure, tilt, dev.eraser, e.getInt(180)
		))
	}

	private fun across(dev: Device, a: Axis, size: Int): Double? = dev.last[a.number]?.let { (it - a.min) / (a.max - a.min + 1) * size }

	/** Our window at a place on the screen. The newest, if there are several. */
	private fun under(px: Double, py: Double): Long {
		val a = Memory(ATTRIBUTES)
		return windows.lastOrNull { w ->
			val (left, top) = corner(w) ?: return@lastOrNull false
			// XWindowAttributes: width, height and whether it can be seen.
			x.XGetWindowAttributes(d, NativeLong(w), a) != 0 && a.getInt(92) == 2 &&
				px >= left && py >= top && px < left + a.getInt(8) && py < top + a.getInt(12)
		} ?: 0
	}

	/** Where a window is on the screen. Java's own idea of it can be off by the size of a title bar. */
	private fun corner(w: Long): Pair<Int, Int>? {
		val left = IntByReference(); val top = IntByReference()
		return if (x.XTranslateCoordinates(d, NativeLong(w), root, 0, 0, left, top, NativeLongByReference()) == 0) null else left.value to top.value
	}

	private companion object {
		const val ATTRIBUTES = 136L
		const val ALL_DEVICES = 0
		const val ALL_MASTERS = 1
		const val SLAVE_POINTER = 3
		const val VALUATOR_CLASS = 2
		const val TOUCH_CLASS = 3
		const val GENERIC = 35
		const val BUTTON_DOWN = 4
		const val BUTTON_UP = 5
		const val MOTION = 6
		const val HIERARCHY = 11
		const val RAW_TOUCH_BEGIN = 22
		const val POLL_IN = 1
	}
}
