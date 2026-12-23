package com.nyangi.proctor.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 색과 글자의 뜻은 app/DESIGN.md에 적혀 있다.

val Paper = Color(0xFFFFFFFF)
val Tint = Color(0xFFFDEEF0)
val Soft = Color(0xFFF0A9B5)
val Line = Color(0xFFE0697C)
val Print = Color(0xFF8A3F4C)
val Red = Color(0xFFC4122F)
val Ink = Color(0xFF17151A)

val EdgePadding = 20.dp

private fun style(size: Int, line: Int, weight: FontWeight) = TextStyle(
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    fontFeatureSettings = "tnum",
    lineBreak = LineBreak.Heading,
)

private val type = Typography(
    displaySmall = style(34, 38, FontWeight.Bold),
    headlineMedium = style(26, 32, FontWeight.Bold),
    titleLarge = style(20, 26, FontWeight.Bold),
    titleMedium = style(16, 22, FontWeight.Bold),
    bodyLarge = style(16, 24, FontWeight.Normal),
    bodyMedium = style(14, 20, FontWeight.Normal),
    labelLarge = style(16, 20, FontWeight.Bold),
    labelMedium = style(14, 18, FontWeight.Medium),
)

private val scheme = lightColorScheme(
    primary = Ink,
    onPrimary = Paper,
    primaryContainer = Tint,
    onPrimaryContainer = Ink,
    secondary = Ink,
    onSecondary = Paper,
    secondaryContainer = Ink,
    onSecondaryContainer = Paper,
    background = Paper,
    onBackground = Ink,
    surface = Paper,
    onSurface = Ink,
    surfaceVariant = Tint,
    onSurfaceVariant = Print,
    surfaceContainer = Paper,
    outline = Print,
    outlineVariant = Soft,
    error = Ink,
    onError = Paper,
)

@Composable
fun NyangiTheme(content: @Composable () -> Unit) {
    MaterialTheme(scheme, Shapes(small = RoundedCornerShape(8.dp), extraSmall = RoundedCornerShape(8.dp)), type) {
        CompositionLocalProvider(LocalTextStyle provides type.bodyLarge, content = content)
    }
}
