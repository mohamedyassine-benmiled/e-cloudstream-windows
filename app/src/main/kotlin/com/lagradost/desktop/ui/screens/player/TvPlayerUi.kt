package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvPlayerBar
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.tv.TvPlayerCmd
import com.lagradost.desktop.tv.TvPlayerKeys
import com.lagradost.desktop.tv.TvPress
import com.lagradost.desktop.tv.TvSeek
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.rememberListRowKeeper
import com.lagradost.desktop.ui.tv.tvFocus
import com.lagradost.desktop.ui.tv.verticalLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One line of a player menu: subtitles, audio tracks, sources or episodes. [pick] does the choice when OK is pressed on it. */
internal class TvPlayerMenuOption(
    val id: String, val label: String, val hint: String? = null, val checked: Boolean = false, val enabled: Boolean = true, val pick: () -> Unit = {},
)

/** A menu of the player: its title, its lines, the line of what is playing or chosen now and a note under the title (loading, an error) */
internal class TvPlayerMenuData(val title: String, val options: List<TvPlayerMenuOption>, val currentIndex: Int, val note: String? = null)

/** What a remote does on a player menu: the lines are keyed by the options' own ids, and it starts on the playing/chosen line */
internal object TvPlayerMenus {
    fun lines(options: List<TvPlayerMenuOption>): List<TvLine> = verticalLines("pm", options.map { it.id })

    /** The line the cursor starts on: the chosen/playing option when there is one, else [currentIndex] kept inside the list */
    fun startIndex(options: List<TvPlayerMenuOption>, currentIndex: Int): Int =
        options.indexOfFirst { it.checked }.takeIf { it >= 0 } ?: currentIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))

    /** The option under the cursor (by its id; ids may repeat only if a provider makes them so: the first one is meant) */
    fun indexOf(options: List<TvPlayerMenuOption>, id: String?): Int = if (id == null) -1 else options.indexOfFirst { it.id == id }
}

/** What the TV player's controls need from a playing session: [SessionTvPlayerHost] wraps PlayerSession, tests hand in a fake */
internal interface TvPlayerHost {
    val title: String
    val episodeLabel: String?
    val subtitle: String?
    val loadingText: String?
    val failure: String?
    val live: Boolean
    val hasNext: Boolean
    val hasPrev: Boolean
    val activeStamp: Any?
    val stampLabel: String
    val positionMs: Long
    val durationMs: Long
    val showsPause: Boolean
    val playing: Boolean
    val buffering: Boolean
    val hud: Hud?
    val hasChannels: Boolean
    /** Changes when another episode or source plays: a seek preview of the old one is dropped */
    val mediaKey: Any?
    /** The subtitle the player is loading / has loaded / could not load (the subtitle menu shows it and refreshes as it changes) */
    val subtitleStatus: SubtitleStatus? get() = null
    fun clearHud(h: Hud)
    fun showHud(glyph: String, text: String, fraction: Float? = null)
    fun leave()
    fun togglePlay(): Boolean
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)
    fun nextEpisode()
    fun prevEpisode()
    fun skipStamp()
    fun stepVolume(dir: Int)
    fun toggleMute()
    fun restartPlayback()
    fun subtitlesMenu(): TvPlayerMenuData
    fun audioMenu(): TvPlayerMenuData
    fun sourcesMenu(): TvPlayerMenuData
    fun episodesMenu(): TvPlayerMenuData
}

/**
 * The state and keys of TV mode's player controls: the bar of buttons, the menus (subtitles, audio, quality, episodes), the seek preview and
 * the error screen. It does not draw anything ([TvPlayerOverlayUi] does) and talks to the session through [host].
 */
internal class TvPlayerUi(val host: TvPlayerHost, private val scope: CoroutineScope) {
    val cursor = TvCursor()
    val errorCursor = TvCursor()
    var controls by mutableStateOf(false)
        private set
    var menu by mutableStateOf<TvPlayerMenuData?>(null)
        private set
    var previewTarget by mutableStateOf<Long?>(null)
        private set
    var previewDelta by mutableStateOf(0L)
        private set
    /** Bumped by every key: the idle timer that hides the controls while playing starts again */
    var activity by mutableIntStateOf(0)
        private set
    private var menuButtonOf by mutableStateOf<TvPlayerButton?>(null)
    private val seek = TvSeek()
    private var seekBase by mutableLongStateOf(0L)
    private var commitJob by mutableStateOf<Job?>(null)
    private var errorPlaced = false
    private var lastMediaKey: Any? = UNSET
    private var lastStamp: Any? = null

    val buttons: List<TvPlayerButton>
        get() = TvPlayerBar.buttons(hasNext = host.hasNext, hasSkip = host.activeStamp != null, live = host.live)

    private fun barLine(): TvLine = TvLine("bar", buttons.map { it.id })

    /** Keeps the cursor on what is on screen: the bar, the open menu, or the buttons of a failure */
    fun sync() {
        if (host.failure != null) {
            errorCursor.sync(listOf(TvLine("error", listOf("retry", "back"))))
            if (!errorPlaced) {
                errorPlaced = true
                errorCursor.focus("error", "retry")
            }
            return
        }
        val m = menu
        if (m != null) cursor.sync(TvPlayerMenus.lines(m.options)) else cursor.sync(listOf(barLine()))
    }

    fun showBar(focus: String? = null) {
        controls = true
        menu = null
        menuButtonOf = null
        val ids = buttons.map { it.id }
        cursor.sync(listOf(TvLine("bar", ids)))
        cursor.focus("bar", focus ?: ids.firstOrNull() ?: return)
        activity++
    }

    fun hideControls() {
        controls = false
        menu = null
        menuButtonOf = null
    }

    /** Drops a seek preview that has not been carried out (Back, or the episode/source changed under it) */
    fun cancelSeek() {
        commitJob?.cancel()
        commitJob = null
        seek.reset()
        previewTarget = null
        previewDelta = 0L
    }

    fun commitSeek() {
        val target = previewTarget
        commitJob?.cancel()
        commitJob = null
        seek.reset()
        previewTarget = null
        previewDelta = 0L
        if (target != null) {
            host.seekTo(target)
            host.showHud(Icons.FastForward, if (host.durationMs > 0) "${fmt(target)} / ${fmt(host.durationMs)}" else fmt(target))
        }
    }

    private fun seekPreview(dir: Int) {
        if (previewTarget == null) seekBase = host.positionMs
        val signed = seek.press(dir)
        previewDelta = signed
        previewTarget = seek.target(seekBase, host.durationMs)
        commitJob?.cancel()
        val job = scope.launch {
            delay(TvSeek.RESET_MS)
            if (previewTarget != null) commitSeek()
        }
        commitJob = job
    }

    private fun runCmd(cmd: TvPlayerCmd, hasChannels: Boolean) {
        when (cmd) {
            TvPlayerCmd.TogglePlay -> {
                val resumes = host.togglePlay()
                host.showHud(if (resumes) Icons.Play else Icons.Pause, if (resumes) "Playing" else "Paused")
            }
            TvPlayerCmd.Play -> host.play()
            TvPlayerCmd.Pause -> host.pause()
            TvPlayerCmd.SeekBack10 -> host.seekBy(-10_000)
            TvPlayerCmd.SeekForward30 -> host.seekBy(30_000)
            TvPlayerCmd.NextEpisode -> { cancelSeek(); host.nextEpisode() }
            TvPlayerCmd.PrevEpisode -> { cancelSeek(); host.prevEpisode() }
            TvPlayerCmd.ChannelUp -> if (hasChannels) { cancelSeek(); host.nextEpisode() }
            TvPlayerCmd.ChannelDown -> if (hasChannels) { cancelSeek(); host.prevEpisode() }
            TvPlayerCmd.VolumeUp -> host.stepVolume(1)
            TvPlayerCmd.VolumeDown -> host.stepVolume(-1)
            TvPlayerCmd.Mute -> host.toggleMute()
            TvPlayerCmd.Leave -> { cancelSeek(); leave() }
            else -> {}
        }
    }

    fun leave() {
        // the player page is popped by the caller's host through the session's exit; the layer only reports the intent
        host.leave()
    }

    fun openMenu(b: TvPlayerButton) {
        if (previewTarget != null) commitSeek()
        val data = when (b) {
            TvPlayerButton.Subtitles -> host.subtitlesMenu()
            TvPlayerButton.Audio -> host.audioMenu()
            TvPlayerButton.Sources -> host.sourcesMenu()
            TvPlayerButton.Episodes -> host.episodesMenu()
            else -> return
        }
        val opts = data.options
        menu = data
        menuButtonOf = b
        controls = true
        cursor.sync(TvPlayerMenus.lines(opts))
        val start = TvPlayerMenus.startIndex(opts, data.currentIndex)
        cursor.focus("pm:$start", opts.getOrNull(start)?.id)
        activity++
    }

    fun closeMenu(keepControls: Boolean = true) {
        menu = null
        if (keepControls) {
            controls = true
            val ids = buttons.map { it.id }
            cursor.sync(listOf(TvLine("bar", ids)))
            cursor.focus("bar", menuButtonOf?.id?.takeIf { it in ids } ?: ids.firstOrNull())
        }
        menuButtonOf = null
        activity++
    }

    fun onBar(b: TvPlayerButton) {
        if (previewTarget != null) commitSeek()
        menuButtonOf = null
        when (b) {
            TvPlayerButton.PlayPause -> runCmd(TvPlayerCmd.TogglePlay, false)
            // after skipping, the Skip button is gone from the bar: the cursor goes to Play/Pause instead of being left on the button that
            // took its place (Back 10 s)
            TvPlayerButton.Skip -> if (host.activeStamp != null) { host.skipStamp(); showBar(TvPlayerButton.PlayPause.id) }
            TvPlayerButton.Rewind -> host.seekBy(-10_000)
            TvPlayerButton.Forward -> host.seekBy(10_000)
            TvPlayerButton.Next -> runCmd(TvPlayerCmd.NextEpisode, false)
            TvPlayerButton.Subtitles, TvPlayerButton.Audio, TvPlayerButton.Sources, TvPlayerButton.Episodes -> openMenu(b)
        }
    }

    /** Rebuilds the open subtitle menu (the player reported a subtitle loading, loaded or failed) keeping the cursor on the same line */
    fun refreshMenu() {
        if (menu == null || menuButtonOf != TvPlayerButton.Subtitles) return
        val data = host.subtitlesMenu()
        val keep = cursor.item
        menu = data
        cursor.sync(TvPlayerMenus.lines(data.options))
        val at = TvPlayerMenus.indexOf(data.options, keep)
        if (at >= 0) cursor.focus("pm:$at", keep)
        else {
            val start = TvPlayerMenus.startIndex(data.options, data.currentIndex)
            cursor.focus("pm:$start", data.options.getOrNull(start)?.id)
        }
    }

    fun pickMenu(index: Int) {
        val m = menu ?: return
        val item = m.options.getOrNull(index) ?: return
        if (!item.enabled) return
        val fromEpisodes = menuButtonOf == TvPlayerButton.Episodes
        // subtitles: the list stays open, the chosen line shows Loading…, then the tick (or the error the player reports)
        if (menuButtonOf == TvPlayerButton.Subtitles) {
            item.pick()
            refreshMenu()
            activity++
            return
        }
        // a chosen item closes the list and does its work; the bar keeps the focus unless it started another episode
        menu = null
        item.pick()
        if (fromEpisodes) {
            controls = false
            menuButtonOf = null
        } else {
            val back = menuButtonOf
            controls = true
            val ids = buttons.map { it.id }
            menuButtonOf = null
            cursor.sync(listOf(TvLine("bar", ids)))
            cursor.focus("bar", back?.id?.takeIf { it in ids } ?: ids.firstOrNull())
        }
        activity++
    }

    /** A skippable segment (intro, recap, credits) just started: bring up the bar with Skip focused, one OK skips it */
    fun onStampChanged(stamp: Any?) {
        val fresh = stamp != null && stamp !== lastStamp
        lastStamp = stamp
        if (!fresh) return
        if (host.failure != null || host.loadingText != null || menu != null || previewTarget != null) return
        // with auto-skip on and no countdown the session skips by itself; otherwise the viewer gets the Skip button under the cursor
        if (Appearance.autoSkipStamps && !Appearance.autoSkipDelay5s) return
        showBar(TvPlayerButton.Skip.id)
    }

    /** The episode or source changed (next episode, a fallback source, the viewer picked another one): a pending seek preview belongs to the old one */
    fun onMediaChanged() {
        val key = host.mediaKey
        if (lastMediaKey === UNSET) {
            lastMediaKey = key
            return
        }
        if (key != lastMediaKey) {
            lastMediaKey = key
            cancelSeek()
        }
    }

    fun key(press: TvPress) {
        activity++
        val hasChan = host.hasChannels
        if (host.failure != null) {
            when (press.key) {
                TvKey.Left -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Left); return }
                TvKey.Right -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Right); return }
                TvKey.Ok -> {
                    if (errorCursor.item == "retry") host.restartPlayback() else leave()
                    return
                }
                TvKey.Back -> { leave(); return }
                else -> {}
            }
            val media = TvPlayerKeys.media(press.key, host.hasNext, host.hasPrev, hasChan, host.live)
            if (media != null && media != TvPlayerCmd.None && press.key != TvKey.Stop) { runCmd(media, hasChan); return }
            return
        }
        if (host.loadingText != null) {
            when (press.key) {
                TvKey.Back, TvKey.Stop -> { cancelSeek(); leave() }
                TvKey.ChannelUp -> runCmd(TvPlayerCmd.ChannelUp, hasChan)
                TvKey.ChannelDown -> runCmd(TvPlayerCmd.ChannelDown, hasChan)
                else -> Unit
            }
            return
        }
        if (press.key == TvKey.Back) {
            if (previewTarget != null) cancelSeek()
            else if (menu != null) closeMenu()
            else if (controls) hideControls()
            else leave()
            return
        }
        // media keys always work, whatever is on screen
        val media = TvPlayerKeys.media(press.key, host.hasNext, host.hasPrev, hasChan, host.live)
        if (media != null && media != TvPlayerCmd.None) {
            if (previewTarget != null) {
                when (press.key) {
                    TvKey.Rewind, TvKey.FastForward -> commitSeek()
                    // another episode, channel or leaving: the preview belonged to what was playing before
                    else -> if (media == TvPlayerCmd.NextEpisode || media == TvPlayerCmd.PrevEpisode || media == TvPlayerCmd.ChannelUp || media == TvPlayerCmd.ChannelDown || media == TvPlayerCmd.Leave) cancelSeek()
                }
            }
            runCmd(media, hasChan)
            return
        }
        // a pending seek preview: OK carries it out
        if (previewTarget != null) {
            if (press.key == TvKey.Ok) commitSeek()
            return
        }
        val m = menu
        if (m != null) {
            when (press.key) {
                TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
                TvKey.Ok -> TvPlayerMenus.indexOf(m.options, cursor.item).takeIf { it >= 0 }?.let(::pickMenu)
                else -> {}
            }
            return
        }
        if (!controls) {
            when (TvPlayerKeys.hidden(press.key, host.live, hasChan)) {
                TvPlayerCmd.ShowControls -> showBar(null)
                TvPlayerCmd.SeekPreviewBack -> seekPreview(-1)
                TvPlayerCmd.SeekPreviewForward -> seekPreview(1)
                TvPlayerCmd.ChannelUp -> runCmd(TvPlayerCmd.ChannelUp, true)
                TvPlayerCmd.ChannelDown -> runCmd(TvPlayerCmd.ChannelDown, true)
                else -> {}
            }
            return
        }
        // controls are on screen: the cursor moves along the bar
        when (press.key) {
            TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
            TvKey.Ok -> cursor.item?.let { id -> buttons.firstOrNull { it.id == id }?.let(::onBar) }
            TvKey.Down -> hideControls()
            TvKey.Menu -> openMenu(TvPlayerButton.Episodes)
            else -> {}
        }
    }

    companion object {
        private val UNSET = Any()
    }
}

/** How long the controls stay up while a video plays without a key being pressed */
internal const val TV_CONTROLS_IDLE_MS = 5_000L

/** How long a HUD (volume, pause, seek) stays on the picture */
internal const val TV_HUD_MS = 1_000L
