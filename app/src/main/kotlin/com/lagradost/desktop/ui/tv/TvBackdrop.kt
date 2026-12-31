package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.fluent.Fluent

/** The crop alignment that keeps the subject of a picture: about [bias] (0.22 = a little over a fifth) of the cropped-away height is cut off the top */
internal fun tvCropAlignment(bias: Float = 0.22f): Alignment = BiasAlignment(0f, (bias * 2f - 1f).coerceIn(-1f, 1f))

/**
 * What a TV page puts behind the whole window, the top bar included ([TvBackdropLayer] draws it):
 *  - [wide]: a wide picture (a title's backdrop, a Home slide or header) from the very top of the screen down to [bandHeight] when set,
 *    else over the whole window, cropped with a [bias] towards the top, fading into the page colour with a shade on the text side;
 *  - [poster] (only a portrait poster, no wide picture): its soft enlarged copy, clipped to its area so it never paints outside it;
 *  - [plain]: no picture, the dark blue gradient of the Home header (a card without artwork).
 * [bandHeight] is measured from the top of the window: the Home header band reaches from there down behind the first row's heading.
 */
internal data class TvBackdropSpec(
    val wide: String? = null,
    val poster: String? = null,
    val headers: Map<String, String>? = null,
    val bandHeight: Dp? = null,
    val bias: Float = 0.22f,
    val alpha: Float = 0.72f,
    val plain: Boolean = false,
) {
    val hasArt: Boolean get() = !wide.isNullOrBlank() || !poster.isNullOrBlank()
}

/** The Home header's backdrop band: from the top of the window behind the top bar and the slide/hero, down behind the first row's heading */
internal val TvHomeBackdropBand: Dp get() = TvNavHeight + 196.dp + 44.dp

/** How far the dark fade of the top bar runs on below the bar (so its end is no line) */
internal val TvNavFadeTail: Dp = 40.dp

/** The height of the top bar's dark fade: the bar and the tail below it */
internal val TvNavFadeHeight: Dp get() = TvNavHeight + TvNavFadeTail

/**
 * The dark fade of the top bar over a backdrop: the same on every page that has a backdrop. Dark enough that the tabs, Source and profile
 * stay readable over even a white picture (the bar has no solid colour of its own over a backdrop), and fading out below the bar.
 */
internal val tvTopBarScrim: Brush
    get() = Brush.verticalGradient(
        0f to Color(0xF5101010),
        0.55f to Color(0xD9101010),
        0.72f to Color(0x99101010),
        1f to Color(0x00101010),
    )

/**
 * The backdrop of the page in front, behind the whole window: the picture clipped to its own area (a band from the top of the screen, or the
 * whole window) with its fades to the page colour, and the top bar's dark fade over it. Nothing is drawn outside its area and no fade ends
 * in a hard edge. A page without a backdrop leaves the bar its solid colour.
 */
@Composable
internal fun TvBackdropLayer(spec: TvBackdropSpec?, modifier: Modifier = Modifier) {
    if (spec == null) return
    val band = spec.bandHeight
    Box(modifier.fillMaxSize().testTag("tv-backdrop")) {
        if (band != null) {
            // a band from the very top of the screen: picture and fades inside a box clipped to the band, so nothing paints below it
            Box(Modifier.fillMaxWidth().height(band).align(Alignment.TopCenter).clipToBounds()) {
                TvBackdropArt(spec, Modifier.fillMaxSize(), banded = true)
            }
        } else {
            // the whole window (title page): the picture fills it from the top and fades into the page colour towards the lower part
            Box(Modifier.fillMaxSize().clipToBounds()) {
                TvBackdropArt(spec, Modifier.fillMaxSize(), banded = false)
            }
        }
        // the top bar's dark fade over the picture: dark through the bar, fading out over the tail below it
        Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).height(TvNavFadeHeight).background(tvTopBarScrim))
    }
}

@Composable
private fun TvBackdropArt(spec: TvBackdropSpec, modifier: Modifier, banded: Boolean) {
    val c = Fluent.colors
    val wide = spec.wide?.takeIf { it.isNotBlank() }
    val poster = spec.poster?.takeIf { it.isNotBlank() }
    when {
        wide != null -> {
            TvArtImage(
                wide, modifier, ContentScale.Crop, alpha = spec.alpha, headers = spec.headers, alignment = tvCropAlignment(spec.bias),
            )
            if (banded) {
                // fades out to the page colour before the band ends (the first row's heading lies over the end of it)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x33101010), 0.36f to Color(0x99101010), 0.78f to c.bg, 1f to c.bg)))
            } else {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(0f to Color(0x40101010), 0.28f to Color(0x73101010), 0.44f to Color(0xCC101010), 0.62f to c.bg, 1f to c.bg),
                    ),
                )
            }
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xCC101010), 0.52f to Color(0x66101010), 0.82f to Color.Transparent)))
        }
        poster != null -> {
            // the soft enlarged copy of the poster: the scaled picture is clipped by the box around it (it never paints outside its area)
            Box(modifier) {
                TvSoftImage(poster, spec.headers, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.35f; scaleY = 1.35f }, alpha = spec.alpha)
            }
            if (banded) {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x33101010), 0.40f to Color(0xA6101010), 0.82f to c.bg, 1f to c.bg)))
            } else {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x4D101010), 0.30f to Color(0xA6101010), 0.60f to c.bg, 1f to c.bg)))
            }
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xCC101010), 0.52f to Color(0x66101010), 1f to Color(0x1A101010))))
        }
        else -> {
            if (banded) {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF152B3A), Color(0xFF101010), c.bg))))
            } else {
                Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF1A2E3B), Color(0xFF101010)))))
            }
        }
    }
}

/** Where the page in front registers its backdrop ([TvPageBackdrop]); the shell draws it and gives the top bar no solid colour while it is set */
internal class TvBackdropState {
    var spec by mutableStateOf<TvBackdropSpec?>(null)
    internal var holder: Any? = null
}

/** The shell's backdrop host (null outside the TV shell: pages composed on their own draw no backdrop behind a bar) */
internal val LocalTvBackdropState = compositionLocalOf<TvBackdropState?> { null }

/**
 * Puts [spec] behind the whole window while this page is in front (null: none). Leaving the page clears it; a newer page sets its own and
 * its token wins, so an old page leaving afterwards cannot clear the new one.
 */
@Composable
internal fun TvPageBackdrop(spec: TvBackdropSpec?) {
    val host = LocalTvBackdropState.current ?: return
    val token = remember { Any() }
    SideEffect {
        host.holder = token
        host.spec = spec
    }
    DisposableEffect(host, token) {
        onDispose {
            if (host.holder === token) {
                host.holder = null
                host.spec = null
            }
        }
    }
}
