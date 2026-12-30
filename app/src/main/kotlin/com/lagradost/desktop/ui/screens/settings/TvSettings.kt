package com.lagradost.desktop.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.tv.TvChoice
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.ComboBox

/** Settings > General > TV mode */
@Composable
internal fun GroupBuilder.tvModeItems() {
    val state = if (TvMode.active) "TV mode is on now." else "TV mode is off now."
    card(
        "TV mode",
        "For a TV and a remote: full screen, large cards and text, and everything reachable with the arrow keys, OK and Back.\n" +
            "Automatic turns it on inside a TV desktop (Plasma Bigscreen). The app can also be started with --tv.\n" +
            if (TvMode.decidedAtStart) "This start asked for it; a choice made here takes over." else state,
        "television remote couch sofa big screen bigscreen 10 foot ten foot htpc full screen fullscreen remote control leanback",
    ) {
        ComboBox(TvChoice.entries.toList(), TvMode.choice, { it.label }, { chooseTvMode(it) }, minWidth = 230.dp)
    }
}

internal fun chooseTvMode(choice: TvChoice) {
    val wasLight = Appearance.light
    val wasHigh = Appearance.highPerformance
    TvMode.choose(choice)
    applyLightChange(wasLight, wasHigh)
}
