package com.indexium.linux.app

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.NativeLongByReference
import com.sun.jna.ptr.PointerByReference
import java.io.ByteArrayOutputStream

/**
 * Reads pictures from the clipboard straight from X11. Large data is handed over in parts, and Java's
 * own clipboard loses parts of it ("INCR data is missed"), so most screenshots never arrived.
 */
internal object X11Clipboard {
	@Suppress("FunctionName")
	private interface X11 : Library {
		fun XOpenDisplay(name: String?): Pointer?
		fun XCloseDisplay(d: Pointer): Int
		fun XDefaultRootWindow(d: Pointer): NativeLong
		fun XCreateSimpleWindow(d: Pointer, parent: NativeLong, x: Int, y: Int, w: Int, h: Int, border: Int, borderColour: NativeLong, back: NativeLong): NativeLong
		fun XSelectInput(d: Pointer, w: NativeLong, mask: NativeLong): Int
		fun XInternAtom(d: Pointer, name: String, onlyIfExists: Int): NativeLong
		fun XConvertSelection(d: Pointer, selection: NativeLong, target: NativeLong, property: NativeLong, w: NativeLong, time: NativeLong): Int
		fun XGetSelectionOwner(d: Pointer, selection: NativeLong): NativeLong
		fun XPending(d: Pointer): Int
		fun XNextEvent(d: Pointer, event: Pointer): Int
		fun XGetWindowProperty(
			d: Pointer, w: NativeLong, property: NativeLong, offset: NativeLong, length: NativeLong, delete: Int, wanted: NativeLong,
			type: NativeLongByReference, format: IntByReference, items: NativeLongByReference, left: NativeLongByReference, data: PointerByReference
		): Int
		fun XFree(p: Pointer): Int
	}

	private const val PROPERTY_CHANGE = 1L shl 22
	private const val PROPERTY_NOTIFY = 28
	private const val SELECTION_NOTIFY = 31
	private const val MOST_BYTES = 400_000_000

	private val x: X11? by lazy { try { Native.load("X11", X11::class.java) } catch (_: Throwable) { try { Native.load("libX11.so.6", X11::class.java) } catch (_: Throwable) { null } } }

	/** The first of the [kinds], such as "image/png", that the clipboard holds, as it came. Null when there is none, or not on X11. */
	fun read(kinds: List<String>): ByteArray? {
		val x = x ?: return null
		val d = x.XOpenDisplay(null) ?: return null
		// Closing the connection also removes its window.
		try { return Reader(x, d).read(kinds) } catch (_: Exception) { return null } finally { x.XCloseDisplay(d) }
	}

	private class Reader(private val x: X11, private val d: Pointer) {
		private val none = NativeLong(0)
		private val window = x.XCreateSimpleWindow(d, x.XDefaultRootWindow(d), 0, 0, 1, 1, 0, none, none).also { x.XSelectInput(d, it, NativeLong(PROPERTY_CHANGE)) }
		private fun atom(name: String) = x.XInternAtom(d, name, 0)
		private val clipboard = atom("CLIPBOARD")
		private val box = atom("INDEXIUM_CLIP")
		private val inParts = atom("INCR")
		/** An XEvent is a union of 24 longs. */
		private val event = Memory(24L * 8)

		fun read(kinds: List<String>): ByteArray? {
			if (x.XGetSelectionOwner(d, clipboard).toLong() == 0L) return null
			val offered = ask(atom("TARGETS")) ?: return null
			val have = (0 until offered.size / 8).mapTo(HashSet()) { i -> (7 downTo 0).fold(0L) { v, k -> v shl 8 or (offered[i * 8 + k].toLong() and 255) } }
			return kinds.map(::atom).filter { it.toLong() in have }.firstNotNullOfOrNull { ask(it)?.takeIf(ByteArray::isNotEmpty) }
		}

		private fun ask(target: NativeLong): ByteArray? {
			x.XConvertSelection(d, clipboard, target, box, window, none)
			// The places of the fields are those of 64-bit Xlib: XSelectionEvent.property and .target.
			do { if (!next(SELECTION_NOTIFY)) return null } while (event.getNativeLong(48) != target)
			if (event.getNativeLong(56).toLong() == 0L) return null
			val (type, first) = take() ?: return null
			if (type != inParts) return first
			// Taking the property away asks for the next part; an empty one is the end.
			val all = ByteArrayOutputStream()
			while (true) {
				do { if (!next(PROPERTY_NOTIFY)) return null } while (event.getNativeLong(40) != box || event.getInt(56) != 0)
				val part = take()?.second ?: return null
				if (part.isEmpty()) return all.toByteArray()
				if (all.size() + part.size > MOST_BYTES) return null
				all.write(part)
			}
		}

		/** Waits for an event of this [type], at most three seconds. */
		private fun next(type: Int): Boolean {
			val end = System.nanoTime() + 3_000_000_000
			while (System.nanoTime() < end) {
				if (x.XPending(d) == 0) { Thread.sleep(1); continue }
				x.XNextEvent(d, event)
				if (event.getInt(0) == type) return true
			}
			return false
		}

		/** The type and bytes of what was put in the box, which is empty afterwards. */
		private fun take(): Pair<NativeLong, ByteArray>? {
			val type = NativeLongByReference(); val format = IntByReference(); val items = NativeLongByReference(); val left = NativeLongByReference(); val data = PointerByReference()
			if (x.XGetWindowProperty(d, window, box, none, NativeLong(MOST_BYTES / 4L), 1, none, type, format, items, left, data) != 0) return null
			val p = data.value ?: return type.value to ByteArray(0)
			try {
				// Xlib hands over 32-bit items as longs.
				val each = when (format.value) { 32 -> 8; 16 -> 2; else -> 1 }
				return type.value to p.getByteArray(0, (items.value.toLong() * each).toInt())
			} finally { x.XFree(p) }
		}
	}
}
