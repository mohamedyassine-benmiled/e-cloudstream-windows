package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.tv.TvKeyRingGap
import com.lagradost.desktop.ui.tv.TvScale
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.TvTokens
import com.lagradost.desktop.ui.tv.tvFocus

// The pieces of the TV player's controls, drawn by the overlay and by the preview used for screenshots

private val Shade = Color(0xFF080A0E)

internal val tvPlayerTopScrim: Brush = Brush.verticalGradient(
    0f to Shade.copy(alpha = 0.82f), 0.45f to Shade.copy(alpha = 0.55f), 0.78f to Shade.copy(alpha = 0.18f), 1f to Shade.copy(alpha = 0f),
)
internal val tvPlayerBottomScrim: Brush = Brush.verticalGradient(
    0f to Shade.copy(alpha = 0f), 0.18f to Shade.copy(alpha = 0.14f), 0.40f to Shade.copy(alpha = 0.48f),
    0.62f to Shade.copy(alpha = 0.78f), 0.84f to Shade.copy(alpha = 0.92f), 1f to Shade.copy(alpha = 0.95f),
)
internal val tvPlayerTopScrimHeight = 150.dp
internal val tvPlayerBottomScrimHeight = 290.dp

/** What is playing, at the top left */
@Composable
internal fun TvPlayerTitle(title: String, subtitle: String?, modifier: Modifier = Modifier) {
    Column(modifier.padding(start = 48.dp, end = 48.dp, top = 27.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        TvText(title, size = 24f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 30f)
        if (!subtitle.isNullOrBlank()) TvText(subtitle, size = 14f, color = TvTokens.Text2, maxLines = 1, lineHeight = 20f)
    }
}

/** Play, skip and the 10 s steps stand apart from the track, source and episode buttons */
private fun transport(b: TvPlayerButton): Boolean =
    b == TvPlayerButton.PlayPause || b == TvPlayerButton.Skip || b == TvPlayerButton.Rewind || b == TvPlayerButton.Forward

/** The row of control buttons with its two groups */
@Composable
internal fun TvPlayerBarRow(buttons: List<TvPlayerButton>, button: @Composable (TvPlayerButton) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        buttons.forEachIndexed { i, b ->
            if (i > 0 && transport(buttons[i - 1]) && !transport(b)) Spacer(Modifier.width(22.dp))
            androidx.compose.runtime.key(b) { button(b) }
        }
    }
}

/** One button of the bar: icon over its word; only the focused one has a fill */
@Composable
internal fun TvPlayerBarButton(label: String, icon: String, focused: Boolean, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    val color = if (focused) c.text else c.textSecondary
    Column(
        Modifier.height(54.dp).widthIn(min = 62.dp).tvFocus(focused, RoundedCornerShape(14.dp), TvScale.BUTTON)
            .clip(RoundedCornerShape(14.dp))
            .background(if (focused) TvTokens.FocusFill else Color.Transparent)
            .then(modifier)
            .padding(horizontal = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, size = 22.dp, tint = color)
        TvText(label, size = 12f, weight = if (focused) FontWeight.Bold else FontWeight.SemiBold, color = color, maxLines = 1, softWrap = false, lineHeight = 15f)
    }
}

/**
 * The time, the bar and the length. With a seek pending ([targetMs]) the bar shows the stretch between here and there in the accent, a mark
 * where the video is now and a knob where it will go.
 */
@Composable
internal fun TvPlayerProgressBar(positionMs: Long, targetMs: Long?, durationMs: Long, live: Boolean) {
    val c = Fluent.colors
    val accent = c.accent
    fun fraction(ms: Long) = if (durationMs > 0) (ms.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val now = fraction(positionMs)
    val target = targetMs?.let { fraction(it) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp).height(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvText(fmt(targetMs ?: positionMs), size = 14f, weight = FontWeight.Bold, color = if (targetMs != null) accent else c.text, maxLines = 1, softWrap = false, lineHeight = 18f)
        Canvas(Modifier.weight(1f).height(14.dp)) {
            val bar = 6.dp.toPx()
            val top = (size.height - bar) / 2f
            val round = CornerRadius(bar / 2f)
            drawRoundRect(TvTokens.Text.copy(alpha = 0.28f), Offset(0f, top), Size(size.width, bar), round)
            val from = minOf(now, target ?: now)
            val to = maxOf(now, target ?: now)
            if (from > 0f) drawRoundRect(TvTokens.Text, Offset(0f, top), Size(size.width * from, bar), round)
            if (target != null) {
                drawRect(accent, Offset(size.width * from, top), Size(size.width * (to - from), bar))
                drawRect(TvTokens.Text, Offset(size.width * now - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                drawCircle(accent, size.height / 2f, Offset(size.width * target, size.height / 2f))
            }
        }
        TvText(if (live && durationMs <= 0) "Live" else fmt(durationMs), size = 14f, color = TvTokens.Text2, maxLines = 1, softWrap = false, lineHeight = 18f)
    }
}

/** The seek preview: the time to go to and how far that is, over a soft round shade */
@Composable
internal fun TvSeekReadout(targetMs: Long, deltaMs: Long, modifier: Modifier = Modifier, targetModifier: Modifier = Modifier) {
    val c = Fluent.colors
    Box(
        modifier.size(500.dp, 260.dp).drawWithCache {
            val radius = size.height / 2f
            val brush = Brush.radialGradient(
                0f to Shade.copy(alpha = 0.74f), 0.30f to Shade.copy(alpha = 0.62f), 0.55f to Shade.copy(alpha = 0.40f),
                0.76f to Shade.copy(alpha = 0.17f), 1f to Shade.copy(alpha = 0f), center = center(size), radius = radius.coerceAtLeast(1f),
            )
            onDrawBehind { scale(size.width / size.height, 1f) { drawCircle(brush, radius) } }
        },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            TvText(fmt(targetMs), size = 48f, heading = true, weight = FontWeight.Bold, maxLines = 1, softWrap = false, lineHeight = 56f, modifier = targetModifier)
            val sign = if (deltaMs >= 0) "+" else "−"
            TvText("$sign${fmt(kotlin.math.abs(deltaMs))}", size = 18f, weight = FontWeight.Bold, color = c.accent, maxLines = 1, softWrap = false, lineHeight = 24f)
        }
    }
}

private fun center(size: Size) = Offset(size.width / 2f, size.height / 2f)

/** A row of the player's menus; [modifier] carries the click, the semantics and the tag */
@Composable
internal fun TvPlayerMenuRow(label: String, hint: String?, checked: Boolean, focused: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp).height(42.dp).tvFocus(focused, shape, 1f, gap = TvKeyRingGap).clip(shape)
            .background(if (focused) TvTokens.FocusFill else Color.Transparent)
            .then(modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TvText(if (checked) "✓" else " ", size = 14f, weight = FontWeight.Bold, color = c.accent, maxLines = 1, modifier = Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            TvText(label, size = 14f, weight = if (focused || checked) FontWeight.SemiBold else FontWeight.Normal, color = if (!enabled) c.textDisabled else if (focused) c.text else c.textSecondary, maxLines = 1)
            if (!hint.isNullOrBlank()) TvText(hint, size = 11f, color = if (focused) c.textSecondary else c.textTertiary, maxLines = 1)
        }
    }
}
