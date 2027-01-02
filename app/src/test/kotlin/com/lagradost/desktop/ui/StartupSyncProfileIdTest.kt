package com.lagradost.desktop.ui

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupSyncProfileIdTest {
    @Test
    fun shortIdIsTheFirstSixCharactersWhenThatIsUnique() {
        val group = listOf("p_one123", "p_two456")
        assertEquals("p_one1", shortProfileId("p_one123", group))
        assertEquals("p_two4", shortProfileId("p_two456", group))
    }

    @Test
    fun shortIdIsLengthenedOnlyAsFarAsNeededToDiffer() {
        // the first six characters are equal ("p_abc1"), so the short form grows until the two IDs part
        val group = listOf("p_abc123x", "p_abc123y")
        assertEquals("p_abc123x", shortProfileId("p_abc123x", group))
        assertEquals("p_abc123y", shortProfileId("p_abc123y", group))
    }

    @Test
    fun shortIdOfAnIdNoLongerThanSixIsTheIdItself() {
        assertEquals("p1", shortProfileId("p1", listOf("p1", "p2")))
    }

    @Test
    fun aLoneProfileStillShowsSixCharacters() {
        assertEquals("p_one1", shortProfileId("p_one123", listOf("p_one123")))
    }

    @Test
    fun everyShortIdOfAGroupIsDistinct() {
        val group = listOf("abcdef-1", "abcdef-2", "abcdef-3", "xyz")
        val shown = group.map { shortProfileId(it, group) }
        assertEquals(shown.size, shown.toSet().size, "the short IDs of the group differ: $shown")
    }

    @Test
    fun profilesNeedAnIdWhenTheirNameIsSharedOrIsDefault() {
        val duplicates = setOf("Mom")
        assertTrue(needsProfileId("Mom", duplicates))
        assertTrue(needsProfileId(" default ", duplicates))
        assertFalse(needsProfileId("Kids", duplicates))
    }
}
