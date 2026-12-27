package dev.akbxr.herdsman

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * The app's icons: one family, drawn in lines of one weight. Shapes after
 * Lucide (lucide.dev): ISC License, Copyright (c) Lucide Icons and
 * Contributors; some from Feather, MIT License, Copyright (c) Cole Bemis.
 */
object Glyph {
    private const val CIRCLE = "M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0z"
    private const val SQUARE = "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z"

    private fun draw(name: String, lines: List<String>, solid: List<String> = emptyList()): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            lines.forEach {
                addPath(
                    addPathNodes(it), stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
                    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
                )
            }
            solid.forEach { addPath(addPathNodes(it), fill = SolidColor(Color.Black)) }
        }.build()

    private fun icon(name: String, vararg lines: String) = lazy { draw(name, lines.toList()) }

    val Back by icon("Back", "M15 18l-6-6 6-6")
    val Down by icon("Down", "M6 9l6 6 6-6")
    val Right by icon("Right", "M9 18l6-6-6-6")
    val Search by icon("Search", "M19 11a8 8 0 1 1-16 0a8 8 0 1 1 16 0z", "M21 21l-4.3-4.3")
    val Plus by icon("Plus", "M5 12h14", "M12 5v14")
    val Close by icon("Close", "M18 6L6 18", "M6 6l12 12")
    val Screen by icon("Screen", "M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M8 21h8", "M12 17v4")
    val Group by icon("Group", "M3 6h18", "M7 12h10", "M10 18h4")
    val Machines by icon(
        "Machines", "M4 2h16a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z",
        "M4 14h16a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2v-4a2 2 0 0 1 2-2z", "M6 6h.01", "M6 18h.01",
    )
    val Bell by icon(
        "Bell", "M10.27 21a2 2 0 0 0 3.46 0",
        "M3.26 15.33A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.67C19.41 13.96 18 12.5 18 8A6 6 0 0 0 6 8c0 4.5-1.41 5.96-2.74 7.33z",
    )
    val Send by icon("Send", "M5 12l7-7 7 7", "M12 19V5")
    val ToEnd by icon("ToEnd", "M12 5v14", "M19 12l-7 7-7-7")
    val Expand by icon("Expand", "M15 3h6v6", "M21 3l-7 7", "M3 21l7-7", "M9 21H3v-6")
    val Shrink by icon("Shrink", "M4 14h6v6", "M20 10h-6V4", "M14 10l7-7", "M3 21l7-7")
    val Shell by icon("Shell", SQUARE, "M7 11l2-2-2-2", "M11 13h4")
    val File by icon("File", "M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7z", "M14 2v4a2 2 0 0 0 2 2h4", "M16 13H8", "M16 17H8")
    val Edit by icon(
        "Edit", "M21.17 6.81a1 1 0 0 0-3.99-3.99L3.84 16.17a2 2 0 0 0-.5.83l-1.32 4.35a.5.5 0 0 0 .62.62l4.35-1.32a2 2 0 0 0 .83-.5z", "M15 5l4 4",
    )
    val Web by icon("Web", CIRCLE, "M12 3a13 13 0 0 0 0 18a13 13 0 0 0 0-18", "M3 12h18")
    val Agent by icon(
        "Agent", "M12 8V4H8", "M6 8h12a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2z", "M2 14h2", "M20 14h2", "M15 13v2", "M9 13v2",
    )
    // Going through a video frame by frame, and drawing on a picture.
    val FrameBack by icon("FrameBack", "M18 20V4", "M14 20L4 12l10-8z")
    val FrameOn by icon("FrameOn", "M6 4v16", "M10 4l10 8-10 8z")
    val Undo by icon("Undo", "M9 14L4 9l5-5", "M4 9h10.5a5.5 5.5 0 0 1 0 11H11")
    val Clear by icon("Clear", "M3 6h18", "M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6", "M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2")
    val Todo by icon("Todo", "M3 17l2 2 4-4", "M3 7l2 2 4-4", "M13 6h8", "M13 12h8", "M13 18h8")
    val Tool by icon(
        "Tool", "M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94z",
    )

    // A state's mark, before its heading in the herd.
    val NeedsYou by icon("NeedsYou", CIRCLE, "M12 8v4", "M12 16h.01")
    val Done by icon("Done", CIRCLE, "M9 12l2 2 4-4")
    val Working by lazy { draw("Working", listOf(CIRCLE), listOf("M12 7a5 5 0 0 1 0 10z")) }
    val Idle by icon("Idle", CIRCLE, "M9 12h6")

    val More by lazy { draw("More", emptyList(), listOf(5, 12, 19).map { "M${it - 1.5f} 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0z" }) }
    val MoreDown by lazy { draw("MoreDown", emptyList(), listOf(5, 12, 19).map { "M10.5 ${it}a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0z" }) }
    val Stop by lazy { draw("Stop", emptyList(), listOf("M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z")) }
    val Play by lazy { draw("Play", emptyList(), listOf("M7 4.5v15a1 1 0 0 0 1.53.85l12-7.5a1 1 0 0 0 0-1.7l-12-7.5A1 1 0 0 0 7 4.5z")) }
    val Pause by lazy { draw("Pause", emptyList(), listOf("M7 4h2.5a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1z", "M14.5 4H17a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1h-2.5a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1z")) }
}
