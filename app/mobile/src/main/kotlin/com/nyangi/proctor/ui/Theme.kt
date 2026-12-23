package com.nyangi.proctor.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 색과 글자의 뜻은 app/DESIGN.md에 적혀 있다.

val Night = Color(0xFF131116)
val Cell = Color(0xFF211E27)
val Edge = Color(0xFF3B3642)
val Rule = Color(0xFF322E39)
val Frame = Color(0xFF716979)
val Bright = Color(0xFFF3F0F4)
val Dim = Color(0xFFAAA3B0)
val Now = Color(0xFFFF8A9A)
val NowInk = Color(0xFF2A0A10)
val Alarm = Color(0xFFD41B38)
val Warm = Color(0xFF4A1A25)
val Hot = Color(0xFFFF5A70)
val Low = Color(0xFF5D5666)

val EdgePadding = 20.dp
val ControlShape = RoundedCornerShape(6.dp)

private fun style(size: Int, line: Int, weight: FontWeight) = TextStyle(
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    fontFeatureSettings = "tnum",
    lineBreak = LineBreak.Heading,
)

private val type = Typography(
    headlineMedium = style(26, 32, FontWeight.Bold),
    titleLarge = style(20, 26, FontWeight.Bold),
    titleMedium = style(16, 22, FontWeight.Bold),
    bodyLarge = style(16, 24, FontWeight.Normal),
    bodyMedium = style(14, 20, FontWeight.Normal),
    labelLarge = style(16, 20, FontWeight.Bold),
    labelMedium = style(14, 18, FontWeight.Medium),
)

private val scheme = darkColorScheme(
    primary = Bright,
    onPrimary = Night,
    primaryContainer = Cell,
    onPrimaryContainer = Bright,
    secondary = Bright,
    onSecondary = Night,
    secondaryContainer = Edge,
    onSecondaryContainer = Bright,
    background = Night,
    onBackground = Bright,
    surface = Night,
    onSurface = Bright,
    surfaceVariant = Cell,
    onSurfaceVariant = Dim,
    surfaceContainer = Night,
    outline = Frame,
    outlineVariant = Rule,
    error = Bright,
    onError = Night,
)

@Composable
fun NyangiTheme(content: @Composable () -> Unit) {
    MaterialTheme(scheme, Shapes(small = ControlShape, extraSmall = ControlShape), type) {
        CompositionLocalProvider(LocalTextStyle provides type.bodyLarge, LocalContentColor provides Bright, content = content)
    }
}
