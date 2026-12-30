package com.lagradost.desktop.ui.tv

import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The watch types that have at least one title saved in the library: the chips of TV Library. [stateOf] is the saved watch state of an id
 * ([com.lagradost.cloudstream3.utils.DataStoreHelper.getResultWatchState] in the app).
 */
internal fun tvBookmarkedTypes(ids: List<Int>?, stateOf: (Int) -> WatchType): Set<WatchType> =
    ids.orEmpty().map(stateOf).filter { it != WatchType.NONE }.toCollection(linkedSetOf())

/** A chip of TV Library switches its watch type on or off; the last chosen one stays on (the library never shows nothing because of a chip) */
internal fun tvToggleWatchType(selected: Set<WatchType>, type: WatchType): Set<WatchType> {
    if (type == WatchType.NONE) return selected
    val next = if (type in selected) selected - type else selected + type
    return next.ifEmpty { setOf(type) }
}

/** A watch type chip of TV Library: its key in the cursor line ('WATCHING' ...), its type, its caption and whether it is on */
internal class TvLibraryChip(val id: String, val type: WatchType, val label: String, val selected: Boolean)

/** The chips of TV Library: every type with saved titles, in a stable order, each lit when it is part of the chosen watch types */
internal fun tvWatchTypeChips(types: Set<WatchType>, selected: Set<WatchType>, label: (WatchType) -> String): List<TvLibraryChip> =
    types.filter { it != WatchType.NONE }.sortedBy { it.internalId }.map { TvLibraryChip(it.name, it, label(it), it in selected) }

/** The watch types of the titles saved in the library now (read from the store) */
internal suspend fun tvSavedWatchTypes(): Set<WatchType> = withContext(Dispatchers.IO) {
    tvBookmarkedTypes(DataStoreHelper.getAllWatchStateIds(), DataStoreHelper::getResultWatchState)
}

/** Which types TV Home/Library load: [preferred] when given (a chip was pressed), else the saved choice, else all types with saved titles */
internal fun tvChosenWatchTypes(types: Set<WatchType>, saved: IntArray, preferred: Set<WatchType>? = null): Set<WatchType> {
    preferred?.let { return it }
    val kept = saved.map { WatchType.fromInternalId(it) }.filter { it != WatchType.NONE }.toSet()
    return kept.ifEmpty { types }
}

/**
 * Loads the saved titles for TV Home ("My list") and TV Library: all of them when nothing was chosen yet (an untouched install has no saved
 * choice, and Home's My list would stay empty), else the chosen types (kept by the chips of Library and by desktop Home).
 */
internal suspend fun tvLoadSaved(vm: HomeViewModel, preferred: Set<WatchType>? = null) {
    val types = tvSavedWatchTypes()
    val chosen = tvChosenWatchTypes(types, DataStoreHelper.homeBookmarkedList, preferred)
    if (preferred == null) vm.loadResumeWatching()
    vm.loadStoredData(chosen)
}
