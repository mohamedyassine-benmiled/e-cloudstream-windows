package com.lagradost.desktop.ui.tv

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The colours of TV mode and of the startup profile picker */
internal object TvTokens {
    val Bg = Color(0xFF15181E)
    val BgLift = Color(0xFF1C212A)
    val Panel = Color(0xFF1F242D)
    val Field = Color(0xFF2A313C)
    /** a button that is not the main one */
    val Tonal = Color(0x17ECEEF2)
    /** a letter key at rest */
    val KeyRest = Color(0x0BECEEF2)
    val Selected = Color(0x29ECEEF2)
    val FocusFill = Color(0xFF3B4453)
    val Text = Color(0xFFECEEF2)
    val Text2 = Color(0xFFBEC5D0)
    val Text3 = Color(0xFF979FAE)
    val Accent = Color(0xFF62BCDE)
    val AccentInk = Color(0xFF0B1B24)
    val Ring = Color(0xFFF2F4F8)
    val Warn = Color(0xFFE8C478)
    val Error = Color(0xFFF2AAAA)
    val Gold = Color(0xFFE6C277)
    val Scrim = Color(0xA8090B0F)
}

/** How much a focused element grows */
internal object TvScale {
    const val AVATAR = 1.08f
    const val CARD = 1.07f
    const val BUTTON = 1.05f
    /** rows as wide as the page: more would push their ends off the screen */
    const val ROW = 1.015f
}

internal val TvRingWidth: Dp = 2.5.dp
internal val TvRingGap: Dp = 3.dp
/** keys sit close to each other */
internal val TvKeyRingGap: Dp = 2.dp

/**
 * The focus ring, drawn outside the element with a gap: it takes no room in the layout. The outline is made once per size, so drawing it
 * costs one stroked path.
 */
internal fun Modifier.tvRing(shape: Shape, gap: Dp = TvRingGap, width: Dp = TvRingWidth, color: Color = TvTokens.Ring): Modifier = drawWithCache {
    val stroke = width.toPx()
    val out = gap.toPx() + stroke / 2f
    val bounds = Rect(Offset(-out, -out), Size(size.width + out * 2f, size.height + out * 2f))
    val path = Path()
    when (val outline = shape.createOutline(size, layoutDirection, this)) {
        is Outline.Rounded -> {
            fun grown(r: CornerRadius) = CornerRadius(r.x + out, r.y + out)
            val r = outline.roundRect
            path.addRoundRect(
                RoundRect(
                    bounds, topLeft = grown(r.topLeftCornerRadius), topRight = grown(r.topRightCornerRadius),
                    bottomRight = grown(r.bottomRightCornerRadius), bottomLeft = grown(r.bottomLeftCornerRadius),
                ),
            )
        }
        else -> path.addRect(bounds)
    }
    val style = Stroke(stroke)
    onDrawWithContent {
        drawContent()
        drawPath(path, color, style = style)
    }
}
