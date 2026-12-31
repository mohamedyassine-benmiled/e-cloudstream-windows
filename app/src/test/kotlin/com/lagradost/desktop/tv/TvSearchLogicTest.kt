package com.lagradost.desktop.tv

import com.lagradost.desktop.ui.tv.tvSearchNeeded
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TV Search asks the view model to search only for a new query: coming Back to the search page (the query's results are still there) must
 * not clear them and search all over again, which also cancelled a search that was still running.
 */
class TvSearchLogicTest {
    @Test
    fun theSameQueryWithItsResultsStillThereIsNotSearchedAgain() {
        assertTrue(tvSearchNeeded("dune", null, hasResponse = false), "the first search of a page starts")
        assertTrue(tvSearchNeeded("dune", "other", hasResponse = true), "a different query searches")
        assertFalse(tvSearchNeeded("dune", "dune", hasResponse = true), "Back from a title: the results of dune are still in the view model")
        assertFalse(tvSearchNeeded("  dune ", "dune", hasResponse = true), "spaces around the box do not make a new query")
        assertTrue(tvSearchNeeded("dune", "dune", hasResponse = false), "no results held (a fresh view model): search")
        assertTrue(tvSearchNeeded("dune 2", "dune", hasResponse = true))
        assertFalse(tvSearchNeeded("   ", "dune", hasResponse = true), "a blank box only clears the results")
        assertFalse(tvSearchNeeded("", null, hasResponse = false))
    }

    @Test
    fun aFailedSearchIsNotTakenForResultsSoTheSameWordsSearchAgain() {
        // only Success is a result the page holds; Failure (and Loading) are not, so the same words are asked again
        assertTrue(com.lagradost.desktop.ui.tv.tvSearchHasResults(com.lagradost.cloudstream3.mvvm.Resource.Success(emptyList<Any>())))
        assertFalse(com.lagradost.desktop.ui.tv.tvSearchHasResults(com.lagradost.cloudstream3.mvvm.Resource.Failure(false, "boom")))
        assertFalse(com.lagradost.desktop.ui.tv.tvSearchHasResults(com.lagradost.cloudstream3.mvvm.Resource.Loading()))
        assertFalse(com.lagradost.desktop.ui.tv.tvSearchHasResults(null))
        assertTrue(tvSearchNeeded("dune", "dune", hasResponse = com.lagradost.desktop.ui.tv.tvSearchHasResults(com.lagradost.cloudstream3.mvvm.Resource.Failure(false, "boom"))), "the same words after a failed search must search again")
        assertFalse(tvSearchNeeded("dune", "dune", hasResponse = com.lagradost.desktop.ui.tv.tvSearchHasResults(com.lagradost.cloudstream3.mvvm.Resource.Success(emptyList<Any>()))), "results still held are not searched again (Back from a title)")
    }
}
