package app.pocket.local

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/** GitHub release self-update coordinator. Excluded completely from Google Play builds. */
internal class SelfUpdater(
    private val activity: Activity,
    private val saveDraft: () -> Unit,
    private val toast: (String) -> Unit,
    private val notice: (String, String) -> Unit
) {
    private val ink = Color.rgb(34, 47, 39)
    private val muted = Color.rgb(111, 121, 112)
    private val worker = Executors.newSingleThreadExecutor()
    private val dialog by lazy { AppUpdateDialog(activity, saveDraft) }
    private var checking = false
    private var destroyed = false

    fun onCreate() {
        val prefs = activity.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
        if (UpdateNotifications(activity).enabled && !prefs.getBoolean("permissionAsked", false)) {
            prefs.edit().putBoolean("permissionAsked", true).apply()
            requestNotificationPermission()
        }
    }

    fun onResume(intent: Intent?) {
        dialog.resume()
        val openUpdates = intent?.action == UpdateNotifications.OPEN_UPDATES
        if (openUpdates) intent.action = null
        check(manual = openUpdates)
    }

    fun onPause() {
        dialog.pause()
    }

    fun onDestroy() {
        destroyed = true
        worker.shutdownNow()
        dialog.close()
    }

    fun showSettings() {
        if (dialog.showProgress()) return
        val updates = UpdateNotifications(activity)
        if (!updates.configured) {
            notice(
                "App updates",
                "Automatic updates will be available when the official GitHub release repository is configured. This build has no release server configured."
            )
            return
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        add(panel, label("Check for new versions about once a day. Updates download in RunLocal. Android may ask you to allow or confirm installation.", 14f, ink))
        add(panel, CheckBox(activity).apply {
            text = "Include release candidates (experimental)"
            setTextColor(ink)
            minHeight = dp(48)
            isChecked = updates.includePrereleases
            setOnCheckedChangeListener { _, checked -> updates.includePrereleases = checked }
        }, top = 12)
        add(panel, label("Off: stable releases only. On: stable releases and development candidates such as rc7.", 12f, muted), top = 4)
        AlertDialog.Builder(activity).setTitle("App updates")
            .setView(panel)
            .setPositiveButton("Check now") { _, _ -> check(true) }
            .setNeutralButton(if (updates.enabled) "Disable automatic checks" else "Enable automatic checks") { _, _ ->
                updates.enabled = !updates.enabled
                if (updates.enabled) {
                    requestNotificationPermission()
                    check(true)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 103)
        }
    }

    private fun check(manual: Boolean = false) {
        val updates = UpdateNotifications(activity)
        if (checking || dialog.active || !updates.configured) return
        updates.schedule()
        if (!manual && !updates.enabled) return
        checking = true
        worker.execute {
            val result = runCatching { updates.check(manual) }
            activity.runOnUiThread {
                checking = false
                if (destroyed) return@runOnUiThread
                result.onSuccess { update ->
                    if (update?.prerelease == true && !updates.includePrereleases) return@onSuccess
                    if (update == null) {
                        if (manual) toast("No newer release is available for your update channel.")
                    } else {
                        val prefs = activity.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
                        if (!manual && prefs.getInt("shownVersion", 0) >= update.versionCode) return@onSuccess
                        runCatching { updates.notify(update) }
                        if (dialog.show(update)) prefs.edit().putInt("shownVersion", update.versionCode).apply()
                    }
                }.onFailure { if (manual) notice("Could not check updates", it.message.orEmpty()) }
            }
        }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun add(parent: LinearLayout, view: View, top: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }
}
