package moe.shizuku.manager.adb

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings

/** UI glue for the auto pairing entry points, permission prompt and result toast. */
object WirelessAutoPairUi {

    private const val KEY_PENDING = "auto_pair_pending"
    private const val KEY_RESULT = "auto_pair_result"

    fun saveResult(context: Context, message: String) {
        try {
            ShizukuSettings.getPreferences().edit().putString(KEY_RESULT, message).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * Called from HomeActivity.onResume: shows a pending result message and,
     * if the user just came back from accessibility settings, starts pairing.
     */
    fun onHomeResumed(activity: FragmentActivity) {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        } ?: return

        val result = prefs.getString(KEY_RESULT, null)
        if (result != null) {
            prefs.edit().remove(KEY_RESULT).apply()
            Toast.makeText(activity, result, Toast.LENGTH_LONG).show()
        }

        if (prefs.getBoolean(KEY_PENDING, false)) {
            prefs.edit().remove(KEY_PENDING).apply()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                (AdbPairingAccessibilityService.isEnabled(activity) ||
                        AdbPairingAccessibilityService.ensureEnabledIfPermitted(activity))
            ) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        startWhenReady(activity)
                    }
                }, 350L)
            }
        }
    }

    /**
     * Entry point for the auto pair button. Shows the accessibility permission
     * dialog when needed; [onManualFallback] preserves the existing manual flow.
     */
    fun requestAutoPair(activity: FragmentActivity, onManualFallback: (() -> Unit)? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Toast.makeText(activity, R.string.adb_auto_pair_requires_android_11, Toast.LENGTH_SHORT).show()
            return
        }
        if (WirelessAutoPair.isRunning()) {
            Toast.makeText(activity, R.string.adb_auto_pair_running, Toast.LENGTH_SHORT).show()
            return
        }
        if (!isWifiConnected(activity)) {
            Toast.makeText(activity, R.string.adb_auto_pair_wifi_required, Toast.LENGTH_LONG).show()
            return
        }

        val app = activity.applicationContext
        if (AdbPairingAccessibilityService.isEnabled(app) ||
            AdbPairingAccessibilityService.ensureEnabledIfPermitted(app)
        ) {
            startWhenReady(activity)
            return
        }

        if (activity.isFinishing || activity.isDestroyed) return
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.adb_auto_pair_a11y_required_title)
            .setMessage(R.string.adb_auto_pair_a11y_required_message)
            .setPositiveButton(R.string.adb_auto_pair_a11y_open_settings) { _, _ ->
                try {
                    ShizukuSettings.getPreferences()
                        .edit()
                        .putBoolean(KEY_PENDING, true)
                        .apply()
                    activity.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (t: Throwable) {
                    ShizukuSettings.getPreferences().edit().remove(KEY_PENDING).apply()
                    Toast.makeText(app, R.string.adb_auto_pair_open_settings_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (onManualFallback != null) {
            builder.setNeutralButton(R.string.adb_auto_pair_manual_action) { _, _ ->
                onManualFallback()
            }
        }
        builder.show()
    }

    private fun startWhenReady(activity: FragmentActivity) {
        val app = activity.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val deadline = SystemClock.uptimeMillis() + 2000L
        val runnable = object : Runnable {
            override fun run() {
                if (AdbPairingAccessibilityService.isReady()) {
                    if (!WirelessAutoPair.start(app)) {
                        Toast.makeText(app, R.string.adb_auto_pair_a11y_not_ready, Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                if (SystemClock.uptimeMillis() < deadline) {
                    handler.postDelayed(this, 100L)
                } else {
                    Toast.makeText(app, R.string.adb_auto_pair_a11y_not_ready, Toast.LENGTH_LONG).show()
                }
            }
        }
        runnable.run()
    }

    private fun isWifiConnected(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val networks = cm.allNetworks ?: return false
                for (network in networks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true
                }
                return false
            }
            true
        } catch (t: Throwable) {
            true
        }
    }
}
