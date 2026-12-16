package dev.webasto.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

// Symbols of pwa/index.html that Icons.kt does not have: filled flame and fan, power, warning, share and bluetooth.
private fun filled(name: String, vararg paths: Pair<String, Float>): ImageVector {
    val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    for ((d, alpha) in paths) b.addPath(pathData = addPathNodes(d), fill = SolidColor(Color.Black), fillAlpha = alpha)
    return b.build()
}

private fun stroked(name: String, width: Float, vararg paths: String): ImageVector {
    val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    for (d in paths) b.addPath(
        pathData = addPathNodes(d), stroke = SolidColor(Color.Black), strokeLineWidth = width,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
    return b.build()
}

object OverviewIcons {
    val Flame = filled(
        "flame",
        "M12 2c1 3.5-1.5 5-3 7.5C7.6 12 8 14 9 15c-.2-1.8.6-3 1.8-3.8C10.5 13.5 12 14.5 12 16.5c0 1-.5 1.8-1.2 2.3 3.8.2 6.2-2.4 6.2-5.8C17 9 13.5 6.5 12 2z" to 1f,
        "M7 15.5C7 19 9.5 22 12.5 22 15.8 22 18 19.5 18 16.5c-1 1.8-2.6 2.8-4.4 3C10.5 19.7 7.5 18.5 7 15.5z" to .55f,
    )
    val Fan = filled(
        "fan",
        "M12 11c-1.5-3.5-1-7 2-8 2.5-.8 3.5 1.5 2.5 3.5C15.5 8.5 14 10 12 11z" to 1f,
        "M13 12c3.5-1.5 7-1 8 2 .8 2.5-1.5 3.5-3.5 2.5C15.5 15.5 14 14 13 12z" to 1f,
        "M12 13c1.5 3.5 1 7-2 8-2.5.8-3.5-1.5-2.5-3.5C8.5 15.5 10 14 12 13z" to 1f,
        "M11 12c-3.5 1.5-7 1-8-2-.8-2.5 1.5-3.5 3.5-2.5C8.5 8.5 10 10 11 12z" to 1f,
    )
    val Power = stroked("power", 2.2f, "M12 3v9M6.3 6.5a8 8 0 1 0 11.4 0")
    val Warn = stroked("warn", 2f, "M12 3 2 20h20L12 3z", "M12 10v4.5M12 17.2v.1")
    val Share = stroked("share", 2f, "M12 15V4m0 0L8 8m4-4 4 4M5 12v8h14v-8")
    val Bluetooth = stroked("bluetooth", 2f, "m7 7 10 10-5 4.5V2.5L17 7 7 17")
    val Chevron = stroked("chevron", 2.4f, "M8 10l4 4 4-4")
    val Minus = stroked("minus", 2.6f, "M5 12h14")
    val Plus = stroked("plus", 2.6f, "M5 12h14M12 5v14")
}
