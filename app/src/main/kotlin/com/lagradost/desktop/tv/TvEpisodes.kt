package com.lagradost.desktop.tv

/**
 * Episodes of a long series in pages ("ranges"): the title page shows a row of chips for 100+ episodes, and only the episodes of the chosen
 * range are ever put in the list, so 1000 episodes cost what 100 cost.
 */
object TvEpisodes {
    /** Episodes in one range in TV mode (the desktop shows ranges of 20 once a series has more than 30) */
    const val RANGE = 100

    /** Up to this many episodes are listed as one range without chips (ResultViewModel2.EPISODE_RANGE_SIZE + 10) */
    const val SLACK = 10

    fun pageCount(count: Int, size: Int = RANGE): Int = if (count <= 0) 0 else (count + size - 1) / size

    /** The range chips, or none when everything fits one list */
    fun chips(count: Int, size: Int = RANGE): List<String>? {
        if (count <= size + SLACK) return null
        return (0 until pageCount(count, size)).map { p ->
            val from = p * size + 1
            val to = minOf(count, (p + 1) * size)
            "$from–$to"
        }
    }

    /** Which chip holds the episode at [index] (from 0) */
    fun pageOf(index: Int, size: Int = RANGE): Int = (index.coerceAtLeast(0)) / size

    /** The chip to show for a series of [count] episodes where the episode at [index] plays (none when there are no chips) */
    fun chipFor(index: Int, count: Int, size: Int = RANGE): Int? = if (chips(count, size) == null) null else pageOf(index, size)

    /** The first episode of a range (from 0) */
    fun startOf(page: Int, size: Int = RANGE): Int = page * size
}
