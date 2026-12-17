package dev.webasto.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

// Stroke icons (24 x 24 path data, stroke 2).
private fun icon(name: String, vararg paths: String): ImageVector {
    val b = ImageVector.Builder(name, 22.dp, 22.dp, 24f, 24f)
    for (p in paths) b.addPath(
        pathData = addPathNodes(p), stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
    return b.build()
}

private fun circle(cx: Float, cy: Float, r: Float) = "M$cx ${cy - r}a$r $r 0 1 0 0 ${2 * r}a$r $r 0 1 0 0 ${-2 * r}z"

object WebastoIcons {
    val Home = icon("home", "M3.5 11 12 4l8.5 7M6 9.5V20h12V9.5")
    val Climate = icon("climate", "M10 14.5V5a2 2 0 1 1 4 0v9.5a4 4 0 1 1-4 0z", "M12 9v7")
    val Chart = icon("chart", "M4 4v16h16M8 15l3.5-4 3 2.5L19 8")
    val Route = icon("route", circle(6f, 18f, 2f), circle(18f, 6f, 2f), "M8 18h7a3 3 0 0 0 0-6H9a3 3 0 0 1 0-6h7")
    val Gear = icon(
        "gear", "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        "M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3M5.3 5.3l2.1 2.1M16.6 16.6l2.1 2.1M5.3 18.7l2.1-2.1M16.6 7.4l2.1-2.1",
    )
    val Chevron = icon("chevron", "M9 6l6 6-6 6")
    val Back = icon("back", "M19 12H5M11 6l-6 6 6 6")
    val Link = icon("link", "M7 7l10 10-5 5V2l5 5L7 17")
    val Key = icon("key", circle(15f, 8.5f, 4.5f), "M11.3 11.3L4 18.5V21h2.5v-2h2v-2h2l1.6-1.6")
    val Sliders = icon("sliders", "M4 7h9M17 7h3M4 17h3M11 17h9", circle(15f, 7f, 2f), circle(9f, 17f, 2f))
    val Radio = icon("radio", "M12 13v7M8.5 9.5a5 5 0 0 1 7 0M5.5 6.5a9 9 0 0 1 13 0", circle(12f, 11.5f, 1.5f))
    val Sun = icon(
        "sun", circle(12f, 12f, 4f),
        "M12 3v2M12 19v2M3 12h2M19 12h2M5.6 5.6l1.4 1.4M17 17l1.4 1.4M5.6 18.4L7 17M17 7l1.4-1.4",
    )
    val Terminal = icon("terminal", "M4 5h16v14H4z", "M8 10l3 2-3 2M13 15h4")
    val Download = icon("download", "M12 4v11M7.5 11l4.5 4.5 4.5-4.5M5 20h14")
    val Upload = icon("upload", "M12 16V4M7 9l5-5 5 5M5 20h14")
    val Contrast = icon("contrast", circle(12f, 12f, 9f), "M12 3v18")
    val Flask = icon("flask", "M9 3h6M10 3v6l-5 9a2 2 0 0 0 1.8 3h10.4a2 2 0 0 0 1.8-3l-5-9V3M7.5 14h9")
    val Info = icon("info", circle(12f, 12f, 9f), "M12 11v6M12 7.5v.01")
    val List = icon("list", "M4 7h16M4 12h16M4 17h10")
}
