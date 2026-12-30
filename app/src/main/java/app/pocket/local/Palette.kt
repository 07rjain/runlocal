package app.pocket.local

import android.graphics.Color

/**
 * Shared channel palette. Stable keeps the forest-paper theme; the Nightly app uses a cool
 * frost theme so the two side-by-side installs are visually distinct everywhere.
 */
internal object Palette {
    val nightly = BuildConfig.RELEASE_CHANNEL == "nightly"
    val ink = if (nightly) Color.rgb(24, 35, 51) else Color.rgb(34, 47, 39)
    val accent = if (nightly) Color.rgb(43, 87, 133) else Color.rgb(51, 89, 66)
    val muted = if (nightly) Color.rgb(102, 117, 136) else Color.rgb(111, 121, 112)
    val paper = if (nightly) Color.rgb(241, 245, 250) else Color.rgb(247, 248, 242)
    val line = if (nightly) Color.rgb(206, 217, 231) else Color.rgb(225, 229, 218)
    val pale = if (nightly) Color.rgb(219, 230, 242) else Color.rgb(233, 238, 224)
    val ripple = if (nightly) 0x142B5785.toInt() else 0x18345942
    val appName get() = if (nightly) "RunLocal Nightly" else "RunLocal"
}
