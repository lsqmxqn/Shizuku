package moe.shizuku.manager.adb

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/**
 * Accessibility service used only by [WirelessAutoPair] to read the pairing code
 * from the system Wireless debugging dialog and to click through the settings UI.
 *
 * When no auto pairing is running, the event subscription is turned off so the
 * service does not receive any accessibility events in the background.
 */
class AdbPairingAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ShizukuA11yPair"

        internal val SETTINGS_PACKAGES: Array<String> = arrayOf(
            "com.android.settings",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.lbe.security.miui"
        )

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        internal var instance: AdbPairingAccessibilityService? = null
            private set

        fun isReady(): Boolean = instance != null

        internal fun isSettingsPackage(pkg: CharSequence?): Boolean {
            if (pkg == null) return false
            val value = pkg.toString()
            return value == "com.android.settings" ||
                    value.contains("permissioncontroller") ||
                    value == "com.miui.securitycenter" ||
                    value == "com.lbe.security.miui"
        }

        /** Whether the service is listed as enabled in system settings. */
        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, AdbPairingAccessibilityService::class.java)

            try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                if (am != null && am.isEnabled) {
                    val list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    for (info in list) {
                        val serviceInfo = info.resolveInfo?.serviceInfo ?: continue
                        if (expected == ComponentName(serviceInfo.packageName, serviceInfo.name)) {
                            return true
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "query AccessibilityManager failed", t)
            }

            // Fallback for ROMs where AccessibilityManager does not expose all services.
            try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                if (!enabled.isNullOrEmpty()) {
                    for (item in enabled.split(':')) {
                        val component = ComponentName.unflattenFromString(item) ?: continue
                        if (component == expected) return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "read enabled accessibility services failed", t)
            }
            return false
        }

        /**
         * Enables this service through secure settings when the app was granted
         * WRITE_SECURE_SETTINGS (for example via `pm grant`). Never throws.
         */
        fun ensureEnabledIfPermitted(context: Context): Boolean {
            if (isEnabled(context)) return true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            return try {
                val resolver = context.contentResolver
                val component = ComponentName(context, AdbPairingAccessibilityService::class.java)
                val flat = component.flattenToString()
                val current = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                val services = LinkedHashSet<String>()
                if (!current.isNullOrBlank() && current != "null") {
                    current.split(':')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .forEach { services.add(it) }
                }
                services.add(flat)
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    services.joinToString(":")
                )
                Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "enable accessibility service via secure settings failed", t)
                false
            }
        }

        /**
         * Only subscribe to Settings windows while auto pairing is active;
         * otherwise clear the subscription to avoid background event delivery.
         */
        internal fun refreshEventFilter() {
            mainHandler.post {
                val svc = instance ?: return@post
                try {
                    val info = svc.serviceInfo ?: AccessibilityServiceInfo()
                    info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                    if (WirelessAutoPair.needsAccessibility()) {
                        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                        info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        info.packageNames = SETTINGS_PACKAGES
                        info.notificationTimeout = 200
                    } else {
                        info.eventTypes = 0
                        info.flags = 0
                        info.packageNames = null
                        info.notificationTimeout = 1000
                    }
                    svc.serviceInfo = info
                    Log.i(TAG, "event filter updated, active=${WirelessAutoPair.needsAccessibility()}")
                } catch (t: Throwable) {
                    Log.w(TAG, "update service info failed", t)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected")
        refreshEventFilter()
        if (WirelessAutoPair.needsAccessibility()) {
            WirelessAutoPair.onServiceAvailable(this)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!WirelessAutoPair.needsAccessibility()) return
        try {
            WirelessAutoPair.onEvent(this, rootInActiveWindow)
        } catch (t: Throwable) {
            Log.w(TAG, "handle accessibility event failed", t)
        }
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        WirelessAutoPair.onServiceLost()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        WirelessAutoPair.onServiceLost()
        super.onDestroy()
    }
}
