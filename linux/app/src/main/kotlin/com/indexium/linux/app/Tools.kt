package com.indexium.linux.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.artifex.mupdf.fitz.PDFAnnotation

enum class Tool(val label: String, val icon: String, val hint: String, val coloured: Boolean = true, val key: String? = null) {
	SELECT("Select", Icons.POINTER, "Select text and notes, or drag the page", false, "Esc"),
	MARK("Highlight", Icons.HIGHLIGHT, "Drag over text to mark it", key = "H"),
	PEN("Pen", Icons.PEN, "Draw", key = "P"),
	MARKER("Marker", Icons.MARKER, "Draw a see-through line", key = "M"),
	SHAPE("Shape", Icons.SHAPE, "Drag to draw a shape"),
	ERASER("Eraser", Icons.ERASER, "Rub out lines and shapes", false, "E"),
	NOTE("Note", Icons.NOTE, "Click where the note goes", key = "N"),
	TEXT("Text box", Icons.TEXTBOX, "Click where the box goes, then type", key = "B"),
	TYPE("Type", Icons.TEXT, "Click anywhere and type on the page", key = "T"),
	PICTURE("Picture", Icons.PICTURE, "Click where the picture goes", false),
	STAMP("Stamp", Icons.STAMP, "Click where the stamp goes", false),
	ATTACH("File", Icons.CLIP, "Click where the file goes", false),
	AREA("Capture", Icons.CROP, "Drag around what you want to copy", false, "A"),
}

enum class MarkKind(val label: String, val type: Int) {
	HIGHLIGHT("Highlight", PDFAnnotation.TYPE_HIGHLIGHT), UNDERLINE("Underline", PDFAnnotation.TYPE_UNDERLINE),
	STRIKE("Strike through", PDFAnnotation.TYPE_STRIKE_OUT), SQUIGGLY("Squiggle", PDFAnnotation.TYPE_SQUIGGLY)
}

/** In the order the engine numbers them. */
enum class ShapeKind(val label: String) { RECTANGLE("Rectangle"), OVAL("Oval"), LINE("Line"), ARROW("Arrow") }

/** The tool in hand and how it is set. Shared by the book and the notebook beside it. */
class ToolBox(private val settings: Settings) {
	var tool by mutableStateOf(Tool.SELECT)
	var mark by mutableStateOf(MarkKind.HIGHLIGHT)
	var shape by mutableStateOf(ShapeKind.RECTANGLE)
	var stampIndex by mutableIntStateOf(0)
	private val own = mutableStateMapOf<Tool, Int>()

	val stamp: Stamp get() = settings.stamps.let { it.getOrNull(stampIndex) ?: it.firstOrNull() ?: Stamp("DONE", INK, 0) }

	/** Pens start with ink, everything else with the first of the four colours. */
	fun colour(t: Tool = tool): Int = own[t] ?: if (t == Tool.PEN || t == Tool.SHAPE || t == Tool.TEXT || t == Tool.TYPE) INK else settings.colours[0]
	fun colour(t: Tool, c: Int) { own[t] = c }

	var width: Float
		get() = when (tool) { Tool.MARKER -> settings.markerWidth; Tool.SHAPE -> settings.shapeWidth; else -> settings.penWidth }
		set(v) = when (tool) { Tool.MARKER -> settings.markerWidth = v; Tool.SHAPE -> settings.shapeWidth = v; else -> settings.penWidth = v }

	val widths: ClosedFloatingPointRange<Float> get() = if (tool == Tool.MARKER) 4f..30f else 0.4f..8f

	/** The tool in hand as a look to keep, and taking one again. */
	val look: Look get() = Look(tool, when (tool) { Tool.MARK -> mark.ordinal; Tool.SHAPE -> shape.ordinal; else -> 0 }, colour(), if (hasWidth) width else 0f)
	/** Tools that draw on the page, where a finger scrolls once a pen has been used. */
	val draws get() = tool == Tool.MARK || hasWidth || tool == Tool.ERASER
	/** Tools with which the button on the pen's side rubs out. */
	val sideErases get() = tool == Tool.PEN || tool == Tool.MARKER || tool == Tool.ERASER
	val hasWidth get() = tool == Tool.PEN || tool == Tool.MARKER || tool == Tool.SHAPE

	fun take(l: Look) {
		tool = l.tool
		colour(l.tool, l.colour)
		if (l.tool == Tool.MARK) mark = MarkKind.entries[l.kind.coerceIn(0, 3)]
		if (l.tool == Tool.SHAPE) shape = ShapeKind.entries[l.kind.coerceIn(0, 3)]
		if (hasWidth) width = l.width
	}

	companion object { const val INK = 0xFF1C1B19.toInt() }
}
