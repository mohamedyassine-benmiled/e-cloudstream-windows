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
 *  - [plain]: no picture, the lifted slate gradient of the Home header (a card without artwork).
 * [bandHeight] is measured from the top of the window: the Home header band reaches from there down behind the first row's heading.
 */
internal data class TvBackdropSpec(
    val wide: String? = null,
    val poster: String? = null,
    val headers: Map<String, String>? = null,
    val bandHeight: Dp? = null,
    val bias: Float = 0.22f,
    val alpha: Float = 0.86f,
    val plain: Boolean = false,
) {
    val hasArt: Boolean get() = !wide.isNullOrBlank() || !poster.isNullOrBlank()
}

/** The Home header's backdrop band: from the top of the window behind the top bar and the slide/hero, down behind the first row's heading */
internal val TvHomeBackdropBand: Dp get() = 372.dp

/** How far the dark fade of the top bar runs on below the bar (so its end is no line) */
internal val TvNavFadeTail: Dp = 52.dp

/** The height of the top bar's dark fade: the bar and the tail below it */
internal val TvNavFadeHeight: Dp get() = TvNavHeight + TvNavFadeTail

/**
 * The dark fade of the top bar over a backdrop: the same on every page that has a backdrop. Dark enough that the tabs, Source and profile
 * stay readable over even a white picture (the bar has no solid colour of its own over a backdrop), and fading out below the bar.
 */
internal val tvTopBarScrim: Brush
    get() = Brush.verticalGradient(
        // the bar's own lower edge (the fade's half) is dark enough for the unselected tabs (0xB3) over a white picture at 4.5:1
        0f to TvTokens.Bg.copy(alpha = 0.88f),
        0.40f to TvTokens.Bg.copy(alpha = 0.78f),
        0.50f to TvTokens.Bg.copy(alpha = 0.74f),
        0.72f to TvTokens.Bg.copy(alpha = 0.26f),
        1f to TvTokens.Bg.copy(alpha = 0f),
    )

/** How far down a title page's picture reaches: below it the page colour */
private val TvPageBackdropHeight: Dp = 450.dp

/** The shade on the side of the text, eased so no edge shows */
private val tvBackdropSideScrim: Brush = Brush.horizontalGradient(
    0f to TvTokens.Bg.copy(alpha = 0.96f), 0.22f to TvTokens.Bg.copy(alpha = 0.9f), 0.40f to TvTokens.Bg.copy(alpha = 0.7f),
    0.55f to TvTokens.Bg.copy(alpha = 0.4f), 0.70f to TvTokens.Bg.copy(alpha = 0.14f), 0.84f to TvTokens.Bg.copy(alpha = 0f),
)

/** The fade into the page colour towards the bottom of the picture */
private val tvBackdropBottomScrim: Brush = Brush.verticalGradient(
    0.22f to TvTokens.Bg.copy(alpha = 0f), 0.38f to TvTokens.Bg.copy(alpha = 0.12f), 0.54f to TvTokens.Bg.copy(alpha = 0.36f),
    0.68f to TvTokens.Bg.copy(alpha = 0.66f), 0.81f to TvTokens.Bg.copy(alpha = 0.88f), 0.91f to TvTokens.Bg.copy(alpha = 0.97f), 1f to TvTokens.Bg,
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
                TvBackdropArt(spec, Modifier.fillMaxSize())
            }
        } else {
            // a title page: the picture from the top, fading into the page colour above the lower part
            Box(Modifier.fillMaxWidth().height(TvPageBackdropHeight).align(Alignment.TopCenter).clipToBounds()) {
                TvBackdropArt(spec, Modifier.fillMaxSize())
            }
        }
        // the top bar's dark fade over the picture: dark through the bar, fading out over the tail below it
        Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).height(TvNavFadeHeight).background(tvTopBarScrim))
    }
}

@Composable
private fun TvBackdropArt(spec: TvBackdropSpec, modifier: Modifier) {
    val c = Fluent.colors
    val wide = spec.wide?.takeIf { it.isNotBlank() }
    val poster = spec.poster?.takeIf { it.isNotBlank() }
    when {
        wide != null -> {
            TvArtImage(
                wide, modifier, ContentScale.Crop, alpha = spec.alpha, headers = spec.headers, alignment = tvCropAlignment(spec.bias),
            )
        }
        poster != null -> {
            // the soft enlarged copy of the poster: the scaled picture is clipped by the box around it (it never paints outside its area)
            Box(modifier) {
                TvSoftImage(poster, spec.headers, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.35f; scaleY = 1.35f }, alpha = spec.alpha)
            }
        }
        else -> Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(TvTokens.BgLift, c.bg))))
    }
    // the same two shades over every picture (a plain page needs none)
    if (wide != null || poster != null) {
        Box(Modifier.fillMaxSize().background(tvBackdropSideScrim))
        Box(Modifier.fillMaxSize().background(tvBackdropBottomScrim))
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
