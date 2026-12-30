package com.lagradost.desktop.tv

/** Sizes of the TV layout: every screen is laid out as 960 x 540 units, which is what a sofa's distance needs (a 14 unit text is 28 px on a 1080p TV) */
object TvMetrics {
    const val WIDTH = 960
    const val HEIGHT = 540

    /** The edge a TV may cut off: 5 % of each side */
    const val EDGE_X = 48
    const val EDGE_Y = 27

    /** Pixels per unit so that the whole layout fits a [width] x [height] window; [uiScale] is the user's own scale (Settings > Appearance) */
    fun density(width: Int, height: Int, uiScale: Float = 1f): Float {
        if (width <= 0 || height <= 0) return 1f
        return (minOf(width / WIDTH.toFloat(), height / HEIGHT.toFloat()) * uiScale).coerceIn(0.5f, 8f)
    }
}
