package app.pocket.local

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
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
        if (BuildConfig.RELEASE_CHANNEL == ReleaseFeed.NIGHTLY) showNightlySettings(updates)
        else showStableSettings(updates)
    }

    /** Stable channel: daily checks for full releases, plus the way to the separate Nightly app. */
    private fun showStableSettings(updates: UpdateNotifications) {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        add(panel, body("You are on the Stable channel. RunLocal checks about once a day and downloads updates inside the app. Android may ask you to allow or confirm installation.", Palette.ink))
        add(panel, body("RunLocal Nightly is a separate experimental app with the newest features and models. It installs side by side; this app and its chats stay untouched.", Palette.muted, 12f), top = 12)
        add(panel, action("Get RunLocal Nightly  ↗", Palette.accent, Palette.pale) {
            open("https://github.com/${BuildConfig.RELEASE_REPOSITORY}/releases")
        }, top = 10)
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

    /** Nightly channel: frost panel over a snowfall backdrop, so the channel is unmistakable. */
    private fun showNightlySettings(updates: UpdateNotifications) {
        val sky = Color.rgb(13, 22, 36)
        val frost = Color.rgb(228, 237, 248)
        val frostMuted = Color.rgb(150, 169, 193)
        val frostAccent = Color.rgb(134, 183, 234)
        val night = Color.rgb(22, 36, 56)
        val dialog = android.app.Dialog(activity)
        val frame = FrameLayout(activity).apply { setBackgroundColor(sky) }
        frame.addView(SnowfallView(activity), FrameLayout.LayoutParams(-1, -1))
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(16)) }
        frame.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        add(panel, TextView(activity).apply {
            text = "RunLocal Nightly"; textSize = 20f; setTextColor(frost)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        add(panel, body("You are on the Nightly channel. Experimental builds arrive about once a day and download inside the app.", frost), top = 10)
        add(panel, body("Nightly carries the newest features and models with minimal testing. Stable RunLocal stays installed side by side.", frostMuted, 12f), top = 8)
        add(panel, action("Check for nightly updates", frostAccent, night) { dialog.dismiss(); check(true) }, top = 14)
        add(panel, action(if (updates.enabled) "Disable automatic checks" else "Enable automatic checks", frostAccent, night) {
            updates.enabled = !updates.enabled
            if (updates.enabled) {
                requestNotificationPermission()
                dialog.dismiss()
                check(true)
            }
        }, top = 8)
        add(panel, action("RunLocal Stable on GitHub  ↗", frostAccent, night) {
            dialog.dismiss()
            open("https://github.com/${BuildConfig.RELEASE_REPOSITORY}/releases")
        }, top = 8)
        add(panel, action("Close", frostAccent, night) { dialog.dismiss() }, top = 8)
        dialog.setContentView(frame)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * .88f).toInt().coerceAtMost(dp(360)), -2)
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

    private fun open(url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("Could not open the link.") }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun body(value: String, color: Int, size: Float = 14f) = TextView(activity).apply {
        text = value; textSize = size; setTextColor(color); setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun action(label: String, tint: Int, background: Int, run: () -> Unit) = TextView(activity).apply {
        text = label; textSize = 14f; setTextColor(tint)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER; minHeight = dp(50); setPadding(dp(14), dp(12), dp(14), dp(12))
        this.background = GradientDrawable().apply { setColor(background); cornerRadius = dp(15).toFloat() }
        isClickable = true; isFocusable = true
        setOnClickListener { run() }
    }

    private fun add(parent: LinearLayout, view: View, top: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }
}
