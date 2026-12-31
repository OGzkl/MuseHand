// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.theme

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import gg.ogzkl.musehand.R

@OptIn(ExperimentalTextApi::class)
private val MuseWordmarkUpright = FontFamily(
    Font(
        resId = R.font.fraunces_soft,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(
            FontVariation.weight(660),
            FontVariation.Setting("SOFT", 100f),
            FontVariation.Setting("WONK", 1f),
            FontVariation.Setting("opsz", 72f),
        ),
    ),
)

@OptIn(ExperimentalTextApi::class)
private val MuseWordmarkItalic = FontFamily(
    Font(
        resId = R.font.fraunces_soft_italic,
        weight = FontWeight.Medium,
        style = FontStyle.Italic,
        variationSettings = FontVariation.Settings(
            FontVariation.weight(520),
            FontVariation.Setting("SOFT", 100f),
            FontVariation.Setting("WONK", 1f),
            FontVariation.Setting("opsz", 72f),
        ),
    ),
)

/** Expressive soft-serif editorial wordmark for the Home top-left "MuseHand" title. */
@Composable
fun MuseBrandTitle(modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val text = buildAnnotatedString {
        withStyle(
            SpanStyle(
                fontFamily = MuseWordmarkUpright,
                fontWeight = FontWeight.SemiBold,
                fontSize = 24.sp,
                letterSpacing = (-0.5).sp,
                color = palette.ink,
            )
        ) {
            append("Muse")
        }
        withStyle(
            SpanStyle(
                fontFamily = MuseWordmarkItalic,
                fontWeight = FontWeight.Medium,
                fontStyle = FontStyle.Italic,
                fontSize = 24.5.sp,
                letterSpacing = 0.2.sp,
                color = palette.ink.copy(alpha = 0.82f),
            )
        ) {
            append("Hand")
        }
    }
    Text(
        text = text,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Visible,
        modifier = modifier.padding(end = 8.dp),
    )
}
