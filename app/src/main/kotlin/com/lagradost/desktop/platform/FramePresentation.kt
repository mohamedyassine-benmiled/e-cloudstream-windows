package com.lagradost.desktop.platform

import android.util.Log
import java.awt.Component
import java.awt.Container
import kotlinx.coroutines.delay
import org.jetbrains.skiko.SkiaLayer

/**
 * The strongest evidence there is that the window really draws.
 *
 * Compose's frame callbacks ([androidx.compose.runtime.withFrameNanos]) run before anything is drawn, so they also "succeed" with a
 * broken graphics driver. Skiko has no public "frame presented" event. What can be read is whether the redrawer in use has run a
 * draw pass on its device: a pass that fails makes Skiko dispose that redrawer and build the next one, so the same redrawer still
 * having drawn a moment later means the renderer initialised and a pass did not fail.
 *
 * Limit: this is not proof of pixels on the screen. A driver that accepts every call and shows a blank window cannot be detected
 * from inside the app; `--safe-graphics` remains the way out of that.
 */
internal object FramePresentation {
    private const val TAG = "FramePresentation"
    private const val POLL_MS = 250L
    private const val CONFIRM_MS = 1_000L

    sealed interface Evidence {
        /** This Compose/Skiko build can not be asked */
        data object Unavailable : Evidence
        data object Pending : Evidence
        class Drawn(val renderer: Any) : Evidence
    }

    /**
     * Suspends until [probe] shows the same renderer has drawn twice, [CONFIRM_MS] apart (call on the UI thread). Where it can
     * not be asked it returns at once, which leaves the frame callbacks as the evidence: never marking a start healthy would
     * move a working PC to a slower renderer.
     */
    suspend fun awaitDrawnFrame(probe: () -> Evidence, wait: suspend (Long) -> Unit = { delay(it) }) {
        while (true) {
            when (val first = probe()) {
                Evidence.Unavailable -> {
                    Log.w(TAG, "the renderer can not be asked whether it drew: relying on the frame clock")
                    return
                }
                Evidence.Pending -> wait(POLL_MS)
                is Evidence.Drawn -> {
                    wait(CONFIRM_MS)
                    val second = probe()
                    if (second is Evidence.Drawn && second.renderer === first.renderer) return
                }
            }
        }
    }

    /** The members of Skiko read by [probe]; internal there, so a test checks that the bundled version still has them */
    internal fun redrawerGetter() = SkiaLayer::class.java.getMethod("getRedrawer\$skiko")

    internal fun firstFrameField() = Class.forName("org.jetbrains.skiko.redrawer.AWTRedrawer", false, SkiaLayer::class.java.classLoader)
        .getDeclaredField("isFirstFrameRendered").apply { isAccessible = true }

    fun probe(window: Component): Evidence = runCatching {
        val layer = findLayer(window) ?: return Evidence.Unavailable
        val redrawer = redrawerGetter().invoke(layer) ?: return Evidence.Pending
        if (firstFrameField().getBoolean(redrawer)) Evidence.Drawn(redrawer) else Evidence.Pending
    }.getOrElse { Evidence.Unavailable }

    private fun findLayer(component: Component): SkiaLayer? {
        if (component is SkiaLayer) return component
        if (component is Container) for (child in component.components) findLayer(child)?.let { return it }
        return null
    }
}
