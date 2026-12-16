package dev.webasto.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

// Stroke icons with the path data of the symbols in pwa/index.html (24 x 24, stroke 2).
private fun icon(name: String, vararg paths: String): ImageVector {
    val b = ImageVector.Builder(name, 22.dp, 22.dp, 24f, 24f)
    for (p in paths) b.addPath(
        pathData = addPathNodes(p), stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
    return b.build()
}

object WebastoIcons {
    val Home = icon("home", "M3.5 11 12 4l8.5 7M6 9.5V20h12V9.5")
    val Climate = icon("climate", "M10 14.5V5a2 2 0 1 1 4 0v9.5a4 4 0 1 1-4 0z", "M12 9v7")
    val Chart = icon("chart", "M4 4v16h16M8 15l3.5-4 3 2.5L19 8")
    val Gear = icon(
        "gear", "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        "M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3M5.3 5.3l2.1 2.1M16.6 16.6l2.1 2.1M5.3 18.7l2.1-2.1M16.6 7.4l2.1-2.1",
    )
}
