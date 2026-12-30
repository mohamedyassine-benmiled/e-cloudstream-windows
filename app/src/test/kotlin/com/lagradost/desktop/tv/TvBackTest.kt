package com.lagradost.desktop.tv

import org.junit.Test
import kotlin.test.assertEquals

class TvBackTest {
    private fun back(overlay: Boolean = false, dialog: Boolean = false, canPop: Boolean = false, nav: Boolean = false, home: Boolean = true) =
        TvBack.decide(overlayOpen = overlay, dialogOpen = dialog, canPop = canPop, navFocused = nav, onHome = home)

    @Test
    fun theOnScreenKeyboardOrAMenuClosesFirst() {
        assertEquals(TvBackAction.CloseOverlay, back(overlay = true, dialog = true, canPop = true, nav = true, home = true))
    }

    @Test
    fun thenADialogOfTheApp() {
        assertEquals(TvBackAction.CloseDialog, back(dialog = true, canPop = true, nav = true))
    }

    @Test
    fun thenAPagePushedOnTopGoesAway() {
        assertEquals(TvBackAction.PopPage, back(canPop = true, nav = false, home = false))
    }

    @Test
    fun thenTheFocusGoesToTheNavigation() {
        assertEquals(TvBackAction.FocusNav, back(canPop = false, nav = false, home = true))
        assertEquals(TvBackAction.FocusNav, back(canPop = false, nav = false, home = false))
    }

    @Test
    fun onTheNavigationAnotherPageGoesHome() {
        assertEquals(TvBackAction.GoHomeFromNav, back(nav = true, home = false))
    }

    @Test
    fun onHomesNavigationBackAsksBeforeQuitting() {
        assertEquals(TvBackAction.QuitPrompt, back(nav = true, home = true))
    }

    @Test
    fun theWholeOrderFromATitlePageWithAMenuOpen() {
        // a title page in the history, its navigation focused, the page not Home: what Back does at every step of the way out
        assertEquals(TvBackAction.CloseOverlay, back(overlay = true, canPop = true, nav = false, home = false))
        assertEquals(TvBackAction.PopPage, back(canPop = true, nav = false, home = false))
        assertEquals(TvBackAction.GoHomeFromNav, back(canPop = false, nav = true, home = false))
        assertEquals(TvBackAction.QuitPrompt, back(canPop = false, nav = true, home = true))
    }
}
