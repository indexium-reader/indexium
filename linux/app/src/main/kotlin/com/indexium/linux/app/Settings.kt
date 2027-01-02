package com.indexium.linux.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.indexium.linux.core.Library
import com.indexium.linux.core.TextStyle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Where Indexium keeps its own files, following the usual Linux folders. */
object Places {
	private val home = System.getProperty("user.home")
	private fun of(variable: String, otherwise: String) =
		File(System.getenv(variable)?.takeIf { it.startsWith("/") } ?: "$home/$otherwise", "indexium")

	val config = of("XDG_CONFIG_HOME", ".config")
	val data = of("XDG_DATA_HOME", ".local/share")
	val cache = of("XDG_CACHE_HOME", ".cache")
	val documents = File(home, "Documents")
	val notebooks = File(documents, "Indexium Notebooks")
	/** Copies made from borrowed PDFs when a blank page is added to them; pages may change here. */
	val copies = File(documents, "Indexium Copies")
}

enum class Layout(val label: String) { SCROLL("Scroll"), SINGLE("One page"), TWO("Two pages") }
enum class PageColour(val label: String) { DAY("Day"), SEPIA("Sepia"), NIGHT("Night"), BLACK("Black") }
enum class Place(val label: String) { RIGHT("Beside the book"), BELOW("Below the book"), FLOAT("Floating over the book") }
enum class TextSize(val label: String, val scale: Float) { SMALL("Small", 0.88f), NORMAL("Normal", 1f), LARGE("Large", 1.15f) }
enum class Theme(val label: String) { SYSTEM("Same as system"), LIGHT("Light"), DARK("Dark") }

class Stamp(val label: String, val colour: Int, val design: Int)
/** A kind of note the user made: its name, the standard PDF sign it uses, and its colour. */
class NoteKind(val name: String, val icon: String, val colour: Int)
/** A tool with its settings, kept to be taken again with one click. */
data class Look(val tool: Tool, val kind: Int, val colour: Int, val width: Float)

/** The user's choices. Each change is written to disk at once. */
class Settings(private val file: File) {
	private val stored: JSONObject = try { JSONObject(file.readText()) } catch (_: Exception) { JSONObject() }

	init {
		// Up to 0.2.0 writing began at 11 points, which was hard to read. A size the user chose stays.
		if (!stored.has("largerWriting")) {
			TextStyle.parse(stored.optString("textStyle"))?.takeIf { it.pt == 11 }?.let { it.pt = WRITING; stored.put("textStyle", it.json()) }
			stored.put("largerWriting", true)
		}
	}

	private inner class Kept<T>(private val default: T, private val read: (Any) -> T, private val write: (T) -> Any) : ReadWriteProperty<Settings, T> {
		private var loaded = false
		private var value by mutableStateOf(default)

		override fun getValue(thisRef: Settings, property: KProperty<*>): T {
			if (!loaded) {
				loaded = true
				stored.opt(property.name)?.let { value = try { read(it) } catch (_: Exception) { default } }
			}
			return value
		}

		override fun setValue(thisRef: Settings, property: KProperty<*>, value: T) {
			loaded = true
			this.value = value
			stored.put(property.name, write(value))
			try { Library.writeText(file, stored.toString(1)) } catch (e: java.io.IOException) { System.err.println("Settings not saved: $e") }
		}
	}

	private fun flag(default: Boolean) = Kept(default, { it as Boolean }, { it })
	private fun number(default: Float) = Kept(default, { (it as Number).toFloat() }, { it.toDouble() })
	private fun text(default: String) = Kept(default, { it as String }, { it })
	private inline fun <reified E : Enum<E>> choice(default: E) = Kept(default, { enumValueOf<E>(it as String) }, { it.name })
	private fun texts() = Kept(emptyList(), { (it as JSONArray).map { x -> x as String } }, { JSONArray(it) })
	private fun numbers(default: List<Int>) = Kept(default, { (it as JSONArray).map { x -> (x as Number).toInt() } }, { JSONArray(it) })

	var theme by choice(Theme.SYSTEM)
	var textSize by choice(TextSize.NORMAL)
	var pageColour by choice(PageColour.DAY)
	var layout by choice(Layout.SCROLL)
	/** Whether the window is dark now; set by the window. */
	var dark by mutableStateOf(false)
	val usualPages: PageColour get() = if (pagesFollowTheme && dark && pageColour == PageColour.DAY) PageColour.NIGHT else pageColour
	var autosave by flag(true)
	/** Blank pages can be added inside a book; the first one is saved into the copies folder. */
	var blankPages by flag(false)
	var subjects by flag(true)
	var libraryList by flag(false)
	var notebooksFolder by text(Places.notebooks.path)
	var colours by numbers(COLOUR_SETS[0].second)
	var penWidth by number(1.6f)
	var markerWidth by number(12f)
	var shapeWidth by number(1.6f)
	var pressure by flag(true)
	/** A pen has been used, so fingers scroll and only the pen draws. */
	var penSeen by flag(false)
	/** The eraser takes whole lines, or only the part it touches. */
	var eraseWhole by flag(true)
	/** Names under the tools. */
	var toolNames by flag(true)
	/** Dark windows show dark pages. */
	var pagesFollowTheme by flag(false)
	/** The paper of new notebook pages, as in [com.indexium.linux.core.Notebooks.PAPERS]. */
	var paper by Kept(1, { (it as Number).toInt() }, { it })
	/** The tabs to open again next time, and the last notebook. */
	var tabs by texts()
	var lastNotebook by text("")
	var windowWidth by number(1180f)
	var windowHeight by number(800f)
	var notebookPlace by choice(Place.RIGHT)
	/** How much of the window the notebook takes beside and below the book. */
	var notebookShare by number(0.42f)
	var notebookShareBelow by number(0.42f)
	/** Where the floating notebook is and how large, as parts of the window. */
	var floatX by number(0.44f)
	var floatY by number(0.06f)
	var floatWidth by number(0.54f)
	var floatHeight by number(0.8f)
	/** Clicking the book puts a floating notebook away. */
	var notebookAutoHide by flag(false)
	/** Clicking an empty place in a notebook starts typing there. */
	var directTyping by flag(true)
	/** New notebooks are suggested for the book's subject instead of for the book. */
	var subjectNotebooks by flag(false)
	var looks by Kept(
		emptyList(), { (it as JSONArray).map { x -> (x as JSONObject).let { o -> Look(Tool.valueOf(o.getString("t")), o.optInt("k"), o.getInt("c"), o.getDouble("w").toFloat()) } } },
		{ JSONArray(it.map { l -> JSONObject().put("t", l.tool.name).put("k", l.kind).put("c", l.colour).put("w", l.width.toDouble()) }) }
	)
	var noteKinds by Kept(
		emptyList(), { (it as JSONArray).map { x -> (x as JSONObject).let { o -> NoteKind(o.getString("n"), o.optString("i", "Note"), o.getInt("c")) } } },
		{ JSONArray(it.map { k -> JSONObject().put("n", k.name).put("i", k.icon).put("c", k.colour) }) }
	)
	var stamps by Kept(
		STAMPS, { (it as JSONArray).map { x -> (x as JSONObject).let { o -> Stamp(o.getString("l"), o.getInt("c"), o.optInt("d")) } } },
		{ JSONArray(it.map { s -> JSONObject().put("l", s.label).put("c", s.colour).put("d", s.design) }) }
	)
	/** The look of the last text written, used for the next one. */
	var textStyle by Kept(TextStyle(pt = WRITING), { TextStyle.parse(it as String)!! }, { it.base().json() })

	companion object {
		/** The size of new writing, in points. */
		private const val WRITING = 16
		private fun rgb(vararg c: Long) = c.map { (0xFF000000 or it).toInt() }
		val COLOUR_SETS = listOf(
			"Classic" to rgb(0xFFD60A, 0x34C759, 0x4AA3FF, 0xFF5FA2),
			"Soft" to rgb(0xFFE58A, 0xA8E6B8, 0xA9D4F5, 0xF5B8CF),
			"Bright" to rgb(0xFFEB3B, 0x00E676, 0x2979FF, 0xFF4081),
			"Study" to rgb(0xFFD60A, 0xFF6B5E, 0x34C759, 0xB07CF0),
			"Ink" to rgb(0x1C1B19, 0xD7263D, 0x1E5EFF, 0x0F766E),
		)
		private val STAMPS = listOf(
			Stamp("IMPORTANT", 0xFFD7263D.toInt(), 0), Stamp("DONE", 0xFF2E9E5B.toInt(), 0),
			Stamp("REVISE", 0xFFE08A00.toInt(), 0), Stamp("?", 0xFF1E5EFF.toInt(), 2), Stamp("✓", 0xFF2E9E5B.toInt(), 1),
		)
	}
}
