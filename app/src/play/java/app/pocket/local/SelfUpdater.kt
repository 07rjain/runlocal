package app.pocket.local

import android.app.Activity
import android.content.Intent

/** Google Play builds receive updates exclusively through Play; no self-installer code is compiled in. */
internal class SelfUpdater(
    private val activity: Activity,
    private val saveDraft: () -> Unit,
    private val toast: (String) -> Unit,
    private val notice: (String, String) -> Unit
) {
    fun onCreate() = Unit
    fun onResume(intent: Intent?) = Unit
    fun onPause() = Unit
    fun onDestroy() = Unit
    fun showSettings() {
        notice("App updates", "Updates for this build are delivered through Google Play.")
    }
}
