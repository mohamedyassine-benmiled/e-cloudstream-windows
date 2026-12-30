package com.lagradost.desktop.tv

import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.desktop.ui.tv.tvBookmarkedTypes
import com.lagradost.desktop.ui.tv.tvChosenWatchTypes
import com.lagradost.desktop.ui.tv.tvToggleWatchType
import com.lagradost.desktop.ui.tv.tvWatchTypeChips
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TV Library and Home's My list: the watch types that have saved titles become the chips of Library, a chip switches its type on or off, and
 * Home loads all of them when no choice was ever saved (an untouched install has an empty saved list: the My list row used to stay away).
 */
class TvLibraryTest {
    private val states = mapOf(1 to WatchType.WATCHING, 2 to WatchType.COMPLETED, 3 to WatchType.WATCHING, 4 to WatchType.PLANTOWATCH, 5 to WatchType.NONE)

    @Test
    fun theTypesWithSavedTitlesBecomeTheChips() {
        val types = tvBookmarkedTypes(listOf(1, 2, 3, 4, 5, 99), { states[it] ?: WatchType.NONE })
        assertEquals(setOf(WatchType.WATCHING, WatchType.COMPLETED, WatchType.PLANTOWATCH), types, "every type with a saved title, once, and nothing for titles without a state")
        assertEquals(emptySet(), tvBookmarkedTypes(null, { WatchType.WATCHING }))
        assertEquals(emptySet(), tvBookmarkedTypes(listOf(5), { WatchType.NONE }))
        val chips = tvWatchTypeChips(types, setOf(WatchType.COMPLETED, WatchType.PLANTOWATCH)) { it.name.lowercase() }
        assertEquals(listOf("WATCHING", "COMPLETED", "PLANTOWATCH"), chips.map { it.id }, "the chips are sorted by the watch type's own order")
        assertEquals(listOf(false, true, true), chips.map { it.selected })
        assertEquals("completed", chips[1].label)
    }

    @Test
    fun aChipSwitchesItsTypeAndTheLastOneStaysOn() {
        val all = setOf(WatchType.WATCHING, WatchType.COMPLETED)
        assertEquals(setOf(WatchType.COMPLETED), tvToggleWatchType(all, WatchType.WATCHING), "OK on a chosen type takes it out")
        assertEquals(all + WatchType.ONHOLD, tvToggleWatchType(all, WatchType.ONHOLD), "OK on a type that is off adds it")
        assertEquals(setOf(WatchType.COMPLETED), tvToggleWatchType(setOf(WatchType.COMPLETED), WatchType.COMPLETED), "the last chosen type cannot be switched off")
        assertEquals(all, tvToggleWatchType(all, WatchType.NONE), "NONE is no chip")
    }

    @Test
    fun withoutASavedChoiceHomeAndLibraryLoadEverySavedType() {
        val types = setOf(WatchType.WATCHING, WatchType.COMPLETED, WatchType.PLANTOWATCH)
        // a fresh install: the saved list is empty, so Home's My list used to load with an empty selection and never appeared
        assertEquals(types, tvChosenWatchTypes(types, intArrayOf()), "no saved choice: all types with saved titles are loaded")
        // a saved choice is kept (the chips of Library write it)
        assertEquals(setOf(WatchType.PLANTOWATCH), tvChosenWatchTypes(types, intArrayOf(WatchType.PLANTOWATCH.internalId)))
        // an explicit choice (a chip just pressed) always wins
        assertEquals(setOf(WatchType.COMPLETED), tvChosenWatchTypes(types, intArrayOf(WatchType.PLANTOWATCH.internalId), setOf(WatchType.COMPLETED)))
        // nothing saved at all: an empty selection, never NONE
        assertEquals(emptySet(), tvChosenWatchTypes(emptySet(), intArrayOf()))
        assertTrue(tvChosenWatchTypes(emptySet(), intArrayOf(WatchType.NONE.internalId)).isEmpty())
        assertFalse(tvChosenWatchTypes(types, intArrayOf()).contains(WatchType.NONE))
    }
}
