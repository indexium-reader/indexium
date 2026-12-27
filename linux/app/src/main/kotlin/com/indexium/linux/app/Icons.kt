package com.indexium.linux.app

import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Line icons on a 24 by 24 grid, as path data. */
object Icons {
	const val POINTER = "M6 3l12 9-5.5 1L16 19.5l-2.5 1.2L10.200 14.200 6 18z"
	const val HIGHLIGHT = "M7.500 15L12 4l4.500 11M9.200 11h5.600M4 18.500h16M4 20.500h16"
	const val UNDERLINE = "M7 4v7a5 5 0 0 0 10 0V4M5 20h14"
	const val PEN = "M4 20l1-4L16.500 4.500l3 3L8 19zM14 7l3 3"
	const val MARKER = "M9 15l-3 5h5l1.500-2M9 15l3.500 3 7.500-10-4-4z"
	const val SHAPE = "M4 4h11v11H4zM15 9.500a5.500 5.500 0 1 1-5.500 5.500"
	const val ERASER = "M8 20h12M5 14.500L14 5.500l5.500 5.500-9 9H8.500zM9.500 10l5.500 5.500"
	const val NOTE = "M4 5h16v11H11l-4 4v-4H4zM8 9h8M8 12h5"
	const val TEXT = "M5 7V5h14v2M12 5v14M9 19h6"
	const val TEXTBOX = "M4 5h16v14H4zM8.500 9.500v-1h7v1M12 8.500v7M10.500 15.500h3"
	const val PICTURE = "M4 5h16v14H4zM4 16l5-5 4 4 2.500-2.500L20 17M15.500 9a1 1 0 1 0 .01 0"
	const val STAMP = "M5 20h14M6 16h12v-2.500h-4c-1-3 1-4 1-6.500a3 3 0 0 0-6 0c0 2.500 2 3.500 1 6.500H6z"
	const val CLIP = "M18 11l-6.500 6.500a3.900 3.900 0 0 1-5.500-5.500L13 5a2.600 2.600 0 0 1 3.700 3.700l-6.700 6.700a1.300 1.300 0 0 1-1.900-1.900L14 7.500"
	const val CROP = "M7 3v14h14M3 7h14v14"
	const val UNDO = "M8 5L4 9l4 4M4 9h10a5 5 0 0 1 0 10h-4"
	const val REDO = "M16 5l4 4-4 4M20 9H10a5 5 0 0 0 0 10h4"
	const val BACK = "M19 12H5M11 6l-6 6 6 6"
	const val FORWARD = "M5 12h14M13 6l6 6-6 6"
	const val PANEL = "M4 5h16v14H4zM10 5v14"
	const val NOTEBOOK = "M6 3h13v18H6zM3.500 7H8M3.500 12H8M3.500 17H8M11 8h5"
	const val SEARCH = "M10.500 4a6.500 6.500 0 1 0 .01 0M15.500 15.500L20 20"
	const val MORE = "M12 5.500a.6.6 0 1 0 .01 0M12 11.500a.6.6 0 1 0 .01 0M12 17.500a.6.6 0 1 0 .01 0"
	const val CLOSE = "M6 6l12 12M18 6L6 18"
	const val PLUS = "M12 5v14M5 12h14"
	const val MINUS = "M5 12h14"
	const val LIBRARY = "M5 4v16M9 4v16M13 4.500l5.500 15M3 20h18"
	const val SETTINGS = "M4 7h9M17 7h3M15 4.800v4.400M4 17h3M11 17h9M9 14.800v4.400"
	const val COPY = "M9 9h11v11H9zM5 15H4V4h11v1"
	const val TRASH = "M5 7h14M10 4h4M7 7l1 13h8l1-13M10.500 11v5M13.500 11v5"
	const val EDIT = PEN
	const val REPLY = "M9 6l-5 5 5 5M4 11h9a7 7 0 0 1 7 7"
	const val ARROW = "M5 19L18 6M10 6h8v8"
	const val LINK = "M10 14a4 4 0 0 0 5.700 0l3-3a4 4 0 0 0-5.700-5.700l-1 1M14 10a4 4 0 0 0-5.700 0l-3 3a4 4 0 0 0 5.700 5.700l1-1"
	const val STAR = "M12 4l2.400 5.200 5.600.6-4.200 3.800 1.200 5.600L12 16.400l-5 2.800 1.200-5.600L4 9.800l5.600-.6z"
	const val FOLDER = "M3 6h6l2 2.500h10V19H3z"
	const val GRID = "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z"
	const val LIST = "M4 6h16M4 12h16M4 18h16"
	const val BULLETS = "M10 6h10M10 12h10M10 18h10M5 5.200a.8.8 0 1 0 .01 0M5 11.200a.8.8 0 1 0 .01 0M5 17.200a.8.8 0 1 0 .01 0"
	const val INWARD = "M4 5h16M11 10h9M11 14h9M4 19h16M4 9.500l3 2.500-3 2.500"
	const val OUTWARD = "M4 5h16M11 10h9M11 14h9M4 19h16M7 9.500L4 12l3 2.500"
	const val CHECK = "M5 12.500l4.500 4.500L19 7"
	const val UP = "M6 15l6-6 6 6"
	const val DOWN = "M6 9l6 6 6-6"
	const val NOTES = "M4 5h16M4 10h9M4 15h6M13 19l.8-3 5.200-5.200 2.200 2.200-5.200 5.200z"
	const val CLOCK = "M12 4a8 8 0 1 0 .01 0M12 7.500V12l3 2"
	const val STRIKE = "M4 12h16M16 7.500c-.6-1.800-2.200-2.500-4-2.500-2.300 0-4 1.200-4 3 0 1 .5 1.700 1.300 2.200M8 16c.5 2 2.200 3 4.200 3 2.400 0 4.200-1.200 4.200-3.200 0-.7-.2-1.300-.6-1.800"
	const val BESIDE = "M4 5h16v14H4zM13 5v14M15.500 9h2M15.500 12h2"
	const val BELOW = "M4 5h16v14H4zM4 13h16M8 16h8"
	const val FLOAT = "M4 5h16v14H4zM11 10h6.500v6H11z"
	const val PAGES = "M8 4h11v13H8zM5 7v13h11"
	const val PASTE = "M8 5H5v15h14V5h-3M9 3.500h6v3H9zM8.500 11h7M8.500 15h5"
	const val LEFT = "M15 6l-6 6 6 6"
	const val RIGHT = "M9 6l6 6-6 6"
	const val FULL = "M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5"
	const val BOOK = "M12 6c-2-1.500-5-2-8-2v14c3 0 6 .5 8 2 2-1.500 5-2 8-2V4c-3 0-6 .5-8 2zM12 6v14"
	const val OPEN = "M13 4h7v7M20 4l-9 9M10 6H4v14h14v-6"

	private val made = HashMap<String, ImageVector>()

	fun vector(path: String): ImageVector = made.getOrPut(path) {
		ImageVector.Builder("icon", 24.dp, 24.dp, 24f, 24f).addPath(
			addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f,
			strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
		).build()
	}
}

@Composable
fun Glyph(path: String, label: String? = null, size: Dp = 20.dp, tint: Color = LocalContentColor.current) =
	Icon(Icons.vector(path), label, Modifier.size(size), tint)
