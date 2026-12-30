package com.lagradost.desktop.resume

import com.lagradost.cloudstream3.resume.*
import kotlin.test.*

/** When the account row is on Home, and what a refresh does to it */
class NativeResumeShelfTest {
    private val owner = ResumeSourceKey("plugin", "provider")
    private val context = ResumeContext("0", "account")
    private fun card(id: String, positionMs: Long = 60_000, context: ResumeContext = this.context) = RemoteResumeCard(RemoteResumeRequest(owner, context,
        RemoteResumeEntry(id, context.accountId, "Title $id", "https://example.invalid/$id", ResumeEpisode(id, "episode-$id", "1"),
            ResumeProgress(positionMs, 120_000), "token"), 1))
    private fun shelf(vararg ids: String, next: String? = null) =
        NativeResumeShelf(owner, context, ids.map { card(it) }, nextCursor = next, revision = 1)

    @Test fun rowExistsOnlyWhileASignedInAccountHasCards() {
        assertTrue(shelf("a").hasHomeRow())
        assertFalse(shelf().hasHomeRow())
        assertFalse(NativeResumeShelf(owner, state = ResumeListState.SIGNED_OUT).hasHomeRow())
        assertFalse(NativeResumeShelf(owner, state = ResumeListState.REAUTHENTICATION_REQUIRED).hasHomeRow())
        assertFalse(shelf("a").copy(state = ResumeListState.REAUTHENTICATION_REQUIRED).hasHomeRow())
        for (failure in ResumeFailure.entries) assertFalse(NativeResumeShelf(owner, context, error = failure).hasHomeRow())
    }

    @Test fun failedRefreshKeepsTheRowOnScreen() {
        val old = shelf("a", "b", next = "2")
        for (failed in listOf(NativeResumeShelf(owner, error = ResumeFailure.TIMEOUT, revision = 1),
            NativeResumeShelf(owner, context, error = ResumeFailure.PROVIDER_ERROR, revision = 1))) {
            val shown = refreshedShelf(old, failed)
            assertEquals(old.cards, shown.cards)
            assertEquals("2", shown.nextCursor)
            assertEquals(failed.error, shown.error)
            assertTrue(shown.hasHomeRow())
        }
    }

    @Test fun firstRequestThatFailsGivesNoRow() {
        assertFalse(refreshedShelf(null, NativeResumeShelf(owner, error = ResumeFailure.TIMEOUT, revision = 1)).hasHomeRow())
    }

    @Test fun signingOutOrAnotherAccountTakesTheOldRowAway() {
        val old = shelf("a")
        assertFalse(refreshedShelf(old, NativeResumeShelf(owner, state = ResumeListState.SIGNED_OUT, revision = 1)).hasHomeRow())
        assertFalse(refreshedShelf(old, NativeResumeShelf(owner, state = ResumeListState.REAUTHENTICATION_REQUIRED, revision = 1)).hasHomeRow())
        val other = ResumeContext("0", "someone-else")
        assertTrue(refreshedShelf(old, NativeResumeShelf(owner, other, error = ResumeFailure.TIMEOUT, revision = 1)).cards.isEmpty())
        val theirs = NativeResumeShelf(owner, other, listOf(card("a", context = other)), revision = 1)
        assertEquals(theirs, refreshedShelf(old, theirs))
        assertEquals(shelf(), refreshedShelf(old, shelf()))
    }

    @Test fun cardsOfAnEarlierRevisionAreNeverKept() {
        val failed = NativeResumeShelf(owner, context, error = ResumeFailure.TIMEOUT, revision = 2)
        assertEquals(failed, refreshedShelf(shelf("a"), failed))
    }

    @Test fun unchangedFirstPageKeepsThePagesLoadedSoFar() {
        val old = shelf("a", "b", "c", "d", next = "3").copy(error = ResumeFailure.TIMEOUT)
        val shown = refreshedShelf(old, shelf("a", "b", next = "2"))
        assertEquals(old.cards, shown.cards)
        assertEquals("3", shown.nextCursor)
        assertNull(shown.error)
    }

    @Test fun changedOrShortenedListReplacesTheOldOne() {
        val moved = shelf("b", "a", next = "2")
        assertEquals(moved, refreshedShelf(shelf("a", "b", "c", next = "3"), moved))
        val further = shelf("a").copy(cards = listOf(card("a", 90_000)))
        assertEquals(further, refreshedShelf(shelf("a"), further))
        // the last card was removed from the account: the new list is a prefix of the old one, and complete
        assertEquals(shelf("a", "b"), refreshedShelf(shelf("a", "b", "c"), shelf("a", "b")))
    }
}
