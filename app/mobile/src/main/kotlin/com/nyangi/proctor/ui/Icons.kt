package com.nyangi.proctor.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** 선 굵기 2로 맞춘 24dp 그림. */
object Icons {
    val Seats = icon("M4,11 h6 v5 h-6 z M14,11 h6 v5 h-6 z M7,4 v3 M17,4 v3 M8,20 h8")
    val Sensor = icon("M12,12 v8 M9,20 h6 M9.2,13.3 a4,4 0 1 1 5.6,0 M6.3,16.2 a8,8 0 1 1 11.4,0")
    val Records = icon("M9,6 h11 M9,12 h11 M9,18 h11 M4,6 h0.5 M4,12 h0.5 M4,18 h0.5")
    val Room = icon("M4,20 l1,-4.5 L16.5,4 l3.5,3.5 L8.5,19 z M14,6.5 l3.5,3.5")
    val Back = icon("M20,12 H5 M11,5 l-7,7 l7,7")
    val Close = icon("M6,6 L18,18 M18,6 L6,18")
    val Next = icon("M9,5 l7,7 l-7,7")
    val Down = icon("M6,9 l6,6 l6,-6")
    val Plus = icon("M12,5 V19 M5,12 H19")
    val Minus = icon("M5,12 H19")
    val Undo = icon("M8,5 L4,9 l4,4 M4,9 h10 a5.5,5.5 0 0 1 0,11 h-4")
    val Whole = icon("M4,9 V4 h5 M20,9 V4 h-5 M4,15 v5 h5 M20,15 v5 h-5")
    val Camera = icon("M4,8 h4 l1.5,-3 h5 L16,8 h4 v11 H4 z M12,10 a3.2,3.2 0 1 1 0,6.4 a3.2,3.2 0 1 1 0,-6.4")
    val Notice = icon("M12,4 L21,19.5 H3 z M12,10 v4.5 M12,17 v0.1")
    val Done = icon("M5,12.5 l4.5,4.5 L19,7.5")

    private fun icon(path: String) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            addPathNodes(path),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}
