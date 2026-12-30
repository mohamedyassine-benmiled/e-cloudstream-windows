package com.lagradost.desktop

import com.lagradost.cloudstream3.BuildConfig

/**
 * What the app says about itself and where its people are. New versions come from the GitHub releases of [REPO]; the updater
 * (update/UpdateCheck.kt) downloads and installs them from there.
 */
object AppInfo {
    const val REPO = "mohamedyassine-benmiled/e-cloudstream-windows"
    const val REPO_URL = "https://github.com/$REPO"
    const val RELEASES_URL = "$REPO_URL/releases"

    /** News, new versions, help and feedback */
    const val TELEGRAM_URL = "https://t.me/cs3d_official"

    /** The community server: chat, help, ideas */
    const val DISCORD_URL = "https://discord.gg/9XJQx8eYSG"

    /** The product name, the same on every system */
    val productName: String = "e-cloudstream"

    /** Donations from India (UPI and cards) */
    const val DONATE_URL = "https://razorpay.me/@lelouch11"

    /** Donations from anywhere else: Buy Me a Coffee takes international cards */
    const val DONATE_INTL_URL = "https://buymeacoffee.com/lelouchcodes11"

    val version: String = BuildConfig.DESKTOP_VERSION

    /** Fork packages remain experimental prereleases even without a version suffix. */
    val isPreRelease: Boolean get() = true
}
