package com.prakash.pmeeting.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * "PRAKASH" brand watermark: bold italic extended lettering with a
 * cyan -> blue -> violet gradient, a soft glow and a thin gradient underline.
 * Purely decorative UI (not a background image); legible on light and dark.
 */
@Composable
fun PrakashWatermark(modifier: Modifier = Modifier) {
    val cyan = Color(0xFF00E5FF)
    val blue = Color(0xFF2979FF)
    val violet = Color(0xFF7C4DFF)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "PRAKASH",
            style = TextStyle(
                brush = Brush.horizontalGradient(listOf(cyan, blue, violet)),
                fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Italic,
                letterSpacing = 6.sp,
                shadow = Shadow(
                    color = cyan.copy(alpha = 0.55f),
                    offset = Offset(0f, 0f),
                    blurRadius = 12f
                )
            )
        )
        Spacer(Modifier.height(3.dp))
        Box(
            modifier = Modifier
                .height(1.dp)
                .width(64.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(Color.Transparent, violet, cyan, Color.Transparent)
                    )
                )
        )
    }
}