package com.lagradost.desktop.tv

/** What Back does next in TV mode */
enum class TvBackAction { CloseOverlay, CloseDialog, PopPage, FocusNav, GoHomeFromNav, QuitPrompt }

/**
 * The order of Back in TV mode: the top layer closes first (the on-screen keyboard or a menu of TV mode, then a dialog of the app), then a page
 * pushed on top goes away, then the focus goes to the navigation; there a page other than Home goes Home, and on Home's navigation Back asks
 * before the app quits.
 */
object TvBack {
    fun decide(overlayOpen: Boolean, dialogOpen: Boolean, canPop: Boolean, navFocused: Boolean, onHome: Boolean): TvBackAction = when {
        overlayOpen -> TvBackAction.CloseOverlay
        dialogOpen -> TvBackAction.CloseDialog
        canPop -> TvBackAction.PopPage
        !navFocused -> TvBackAction.FocusNav
        !onHome -> TvBackAction.GoHomeFromNav
        else -> TvBackAction.QuitPrompt
    }
}
