package moe.shizuku.manager.adb

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import java.net.ConnectException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Accessibility-driven Wireless debugging pairing, adapted from MineApp's AutoPair.
 *
 * Flow: Developer options -> Wireless debugging -> enable switch / handle network
 * consent -> "Pair device with pairing code" -> read the six-digit code and port
 * from the dialog -> pair with [AdbPairingClient] automatically -> find the TLS
 * connect port via mDNS -> start Shizuku service, then pop Settings to return.
 *
 * If automatic navigation fails, it switches to MANUAL mode: clicking stops, but
 * the pairing code is still read automatically once the user opens the pairing
 * dialog manually. All network work runs on a worker thread; state transitions
 * stay on the main thread.
 */
@RequiresApi(Build.VERSION_CODES.R)
object WirelessAutoPair {

    private const val TAG = "ShizukuAutoPair"
    private const val DEADLINE_MS = 120_000L
    private const val ACTION_DEBOUNCE_MS = 800L
    private const val CODE_WAIT_MS = 4000L
    private const val MANUAL_AFTER_MS = 30_000L
    private const val POLL_INTERVAL_MS = 700L

    private val CODE = Regex("(?<!\\d)(\\d{6})(?!\\d)")
    private val ADDR = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{1,5})")

    private val WIRELESS_ROW_LABELS = arrayOf(
        "无线调试", "無線偵錯", "Wireless debugging", "Wireless Debugging"
    )
    private val WIRELESS_SWITCH_LABELS = arrayOf(
        "启用无线调试", "使用无线调试", "啟用無線偵錯", "使用無線偵錯",
        "Use wireless debugging", "无线调试", "無線偵錯",
        "Wireless debugging", "Wireless Debugging"
    )
    private val PAIR_ENTRY_LABELS = arrayOf(
        "使用配对码配对设备", "输入配对码配对设备",
        "使用配對碼配對裝置", "輸入配對碼配對裝置",
        "Pair device with pairing code"
    )
    private val WIRELESS_SUBPAGE_HINTS = arrayOf(
        "启用无线调试", "使用无线调试", "Use wireless debugging",
        "扫描二维码配对设备", "使用二维码配对设备", "Pair device with QR code",
        "已配对的设备", "已配對的裝置", "Paired devices",
        "IP 地址和端口", "IP 位址和連接埠", "IP address & Port"
    )
    private val DEV_OPTIONS_HINTS = arrayOf(
        "开发者选项", "开启开发者选项", "Developer options",
        "Use developer options", "启用开发者选项"
    )
    private val PAIR_DIALOG_HINTS = arrayOf(
        "WLAN 配对码", "WLAN 配對碼", "Wi-Fi 配对码", "Wi-Fi 配對碼",
        "Wi-Fi pairing code"
    )

    private enum class State {
        IDLE, OPEN_DEV, DEV_SCAN, WIRELESS_CLICKED, PAIRING, MANUAL, PAIRING_NET, DONE
    }

    private data class PairPayload(val code: String, val host: String?, val port: Int)
    private data class Endpoint(val host: String, val port: Int)

    @Volatile
    private var state = State.IDLE
    private val main = Handler(Looper.getMainLooper())

    // Only accessed on the main thread.
    private var appContext: Context? = null
    private var lastActionAt = 0L
    private var deadline = 0L
    private var scrollTries = 0
    private var lastScrollSig = ""
    private var forceGestureScroll = false
    private var pairingAt = 0L
    private var pairRetries = 0
    private var openDevTries = 0
    private var lastOpenDevAt = 0L
    private var startedAt = 0L
    private var manualNotified = false
    private var pollRunnable: Runnable? = null

    fun isRunning(): Boolean = state != State.IDLE && state != State.DONE

    internal fun needsAccessibility(): Boolean =
        state != State.IDLE && state != State.DONE && state != State.PAIRING_NET

    /**
     * Starts auto pairing. Must be called on the main thread after the
     * accessibility service is connected.
     */
    fun start(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (isRunning()) return false
        if (AdbPairingAccessibilityService.instance == null) return false

        val app = context.applicationContext
        appContext = app
        val now = System.currentTimeMillis()
        startedAt = now
        lastActionAt = 0L
        deadline = now + DEADLINE_MS
        scrollTries = 0
        lastScrollSig = ""
        forceGestureScroll = false
        pairingAt = 0L
        pairRetries = 0
        openDevTries = 0
        lastOpenDevAt = now
        manualNotified = false
        state = State.OPEN_DEV

        AdbPairingAccessibilityService.refreshEventFilter()
        startPolling()
        toast(app, R.string.adb_auto_pair_running)
        main.postDelayed({
            if (state == State.OPEN_DEV) openDevSettings(app)
        }, 600L)
        Log.i(TAG, "auto pairing started")
        return true
    }

    internal fun onServiceAvailable(svc: AccessibilityService) {
        main.post {
            if (!needsAccessibility()) return@post
            try {
                onEvent(svc, svc.rootInActiveWindow)
            } catch (t: Throwable) {
                Log.w(TAG, "handle service available failed", t)
            }
        }
    }

    internal fun onServiceLost() {
        main.post {
            if (!needsAccessibility()) return@post
            Log.w(TAG, "accessibility service lost during auto pairing")
            state = State.DONE
            stopPolling()
            appContext?.let { app ->
                val message = app.getString(
                    R.string.adb_auto_pair_failed,
                    app.getString(R.string.adb_auto_pair_a11y_lost)
                )
                WirelessAutoPairUi.saveResult(app, message)
            }
        }
    }

    private fun startPolling() {
        if (pollRunnable != null) return
        val runnable = object : Runnable {
            override fun run() {
                if (!needsAccessibility()) {
                    pollRunnable = null
                    return
                }
                val svc = AdbPairingAccessibilityService.instance
                if (svc != null) {
                    try {
                        onEvent(svc, null)
                    } catch (t: Throwable) {
                        Log.w(TAG, "poll failed", t)
                    }
                }
                if (needsAccessibility() && pollRunnable === this) {
                    main.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
        pollRunnable = runnable
        main.postDelayed(runnable, 400L)
    }

    private fun stopPolling() {
        pollRunnable?.let { main.removeCallbacks(it) }
        pollRunnable = null
    }

    private fun openDevSettings(ctx: Context) {
        lastOpenDevAt = System.currentTimeMillis()
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            Log.i(TAG, "requested developer options")
        } catch (t: Throwable) {
            Log.w(TAG, "open developer options failed", t)
        }
    }

    internal fun onEvent(svc: AccessibilityService, eventRoot: AccessibilityNodeInfo?) {
        if (!needsAccessibility()) return
        val now = System.currentTimeMillis()
        val app = svc.applicationContext
        if (now > deadline) {
            finishError(app, app.getString(R.string.adb_auto_pair_timeout))
            return
        }

        val root = resolveRoot(svc, eventRoot)
        if (root == null) {
            if (state == State.PAIRING && pairingAt > 0L && now - pairingAt > CODE_WAIT_MS) {
                if (pairRetries >= 3) {
                    enterManual(svc, "pairing code is empty")
                } else {
                    pairRetries++
                    pairingAt = 0L
                    lastActionAt = now
                    try {
                        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    } catch (_: Throwable) {
                    }
                    state = State.OPEN_DEV
                }
                return
            }
            if (state == State.OPEN_DEV && now - lastOpenDevAt > 3000L) {
                if (openDevTries >= 3) {
                    enterManual(svc, "unable to open developer options")
                } else {
                    openDevTries++
                    openDevSettings(app)
                }
            } else if (state != State.MANUAL && state != State.PAIRING &&
                now - startedAt > MANUAL_AFTER_MS && !manualNotified
            ) {
                enterManual(svc, "no settings window available")
            }
            return
        }

        // Read the pairing dialog even in MANUAL state: the user may open the
        // dialog by hand and Shizuku still completes the pairing automatically.
        val payload = readPairInfo(root)
        if (payload != null) {
            startPairing(svc, payload)
            return
        }
        if (state == State.MANUAL) return

        if (state != State.PAIRING && now - startedAt > MANUAL_AFTER_MS && !manualNotified) {
            enterManual(svc, "automatic navigation timed out")
            return
        }
        if (now - lastActionAt < ACTION_DEBOUNCE_MS) return

        try {
            when (state) {
                State.OPEN_DEV -> {
                    if (findAny(root, *PAIR_ENTRY_LABELS) != null ||
                        hasAny(root, *WIRELESS_SUBPAGE_HINTS)
                    ) {
                        state = State.WIRELESS_CLICKED
                        Log.i(TAG, "already on wireless debugging page")
                        return
                    }
                    if (hasAny(root, *DEV_OPTIONS_HINTS)) {
                        state = State.DEV_SCAN
                        scrollTries = 0
                        lastScrollSig = ""
                        forceGestureScroll = false
                        Log.i(TAG, "developer options opened, scanning for wireless debugging")
                        return
                    }
                    if (now - lastOpenDevAt > 3000L) {
                        if (openDevTries >= 3) {
                            enterManual(svc, "not in developer options")
                            return
                        }
                        openDevTries++
                        Log.i(TAG, "retry opening developer options #$openDevTries")
                        openDevSettings(app)
                    }
                }

                State.DEV_SCAN -> {
                    if (findAny(root, *PAIR_ENTRY_LABELS) != null ||
                        hasAny(root, *WIRELESS_SUBPAGE_HINTS)
                    ) {
                        state = State.WIRELESS_CLICKED
                        Log.i(TAG, "already on wireless debugging page")
                        return
                    }
                    val row = findClickableRow(root, WIRELESS_ROW_LABELS)
                    if (row != null) {
                        lastActionAt = now
                        Log.i(TAG, "click wireless debugging row")
                        if (click(svc, row)) {
                            state = State.WIRELESS_CLICKED
                        } else {
                            enterManual(svc, "wireless debugging row not clickable")
                        }
                    } else if (scrollTries < 10) {
                        val signature = screenSignature(root)
                        if (scrollTries > 0 && signature.isNotEmpty() && signature == lastScrollSig) {
                            forceGestureScroll = true
                            Log.i(TAG, "semantic scroll had no effect, use gesture scroll")
                        }
                        lastScrollSig = signature
                        if (scroll(svc, root, forceGestureScroll)) {
                            scrollTries++
                            lastActionAt = now
                            Log.i(TAG, "scroll down #$scrollTries")
                        } else {
                            enterManual(svc, "wireless debugging entry not found after scrolling")
                        }
                    } else {
                        enterManual(svc, "wireless debugging entry not found")
                    }
                }

                State.WIRELESS_CLICKED -> {
                    if (handleWifiDebuggingConsent(svc, root)) {
                        lastActionAt = now
                        return
                    }
                    if (hasAny(root, *PAIR_DIALOG_HINTS)) {
                        lastActionAt = now
                        state = State.PAIRING
                        pairingAt = now
                        Log.i(TAG, "pairing dialog detected, waiting for code")
                        return
                    }
                    val switch = findSwitchNearLabel(root, WIRELESS_SWITCH_LABELS)
                    if (switch != null && !switch.isChecked) {
                        lastActionAt = now
                        Log.i(TAG, "turn on wireless debugging switch")
                        if (!click(svc, switch)) {
                            enterManual(svc, "wireless debugging switch not clickable")
                        }
                        return
                    }
                    val entry = findAny(root, *PAIR_ENTRY_LABELS)
                    if (entry != null) {
                        lastActionAt = now
                        Log.i(TAG, "click pair with pairing code #${pairRetries + 1}")
                        if (click(svc, entry)) {
                            state = State.PAIRING
                            pairingAt = now
                        } else {
                            enterManual(svc, "pair entry not clickable")
                        }
                        return
                    }
                    if (hasAny(root, *WIRELESS_SUBPAGE_HINTS)) {
                        lastActionAt = now
                        scroll(svc, root, true)
                        return
                    }
                    val row = findClickableRow(root, WIRELESS_ROW_LABELS)
                    if (row != null) {
                        lastActionAt = now
                        Log.i(TAG, "not on wireless debugging page, re-enter")
                        state = State.DEV_SCAN
                    }
                }

                State.PAIRING -> {
                    if (pairingAt > 0L && now - pairingAt > CODE_WAIT_MS) {
                        if (pairRetries >= 3) {
                            enterManual(svc, "pairing code is empty")
                            return
                        }
                        pairRetries++
                        pairingAt = 0L
                        lastActionAt = now
                        Log.w(TAG, "pairing code empty, reopen dialog #$pairRetries")
                        dismissPairDialog(svc, root)
                        state = State.OPEN_DEV
                    }
                }

                else -> Unit
            }
        } catch (t: Throwable) {
            Log.w(TAG, "state action failed", t)
            enterManual(svc, "exception: ${t.javaClass.simpleName}")
        }
    }

    private fun readPairInfo(root: AccessibilityNodeInfo): PairPayload? {
        if (!AdbPairingAccessibilityService.isSettingsPackage(root.packageName)) return null
        val sb = StringBuilder()
        dumpTexts(root, sb, 0)
        val text = sb.toString()
        val codeMatch = CODE.find(text) ?: return null
        val code = codeMatch.groupValues[1]
        val hasDialogHint = PAIR_DIALOG_HINTS.any { text.contains(it, ignoreCase = true) }

        var host: String? = null
        var port = 0
        val addrMatch = ADDR.find(text)
        if (addrMatch != null) {
            val parsed = addrMatch.groupValues[2].toIntOrNull() ?: 0
            if (parsed in 1..65535) {
                host = addrMatch.groupValues[1]
                port = parsed
            }
        }
        // Without an address, require an explicit pairing dialog label so random
        // six-digit numbers on other settings pages cannot trigger pairing.
        if (port == 0 && !hasDialogHint) return null
        return PairPayload(code, host, port)
    }

    private fun startPairing(svc: AccessibilityService, payload: PairPayload) {
        val app = svc.applicationContext
        state = State.PAIRING_NET
        stopPolling()
        AdbPairingAccessibilityService.refreshEventFilter()
        Log.i(TAG, "pairing code read, host=${payload.host}, port=${payload.port}")
        Thread({ pairAndStart(app, payload) }, "shizuku-auto-pair").start()
    }

    private fun pairAndStart(app: Context, payload: PairPayload) {
        val key = try {
            AdbKey(
                PreferenceAdbKeyStore(ShizukuSettings.getPreferences()),
                "shizuku"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "create AdbKey failed", t)
            finishError(app, app.getString(R.string.adb_error_key_store))
            return
        }

        val endpoints = ArrayList<Endpoint>()
        if (payload.port in 1..65535) {
            val host = payload.host
            if (!host.isNullOrEmpty()) {
                endpoints.add(Endpoint(host, payload.port))
                if (host != "127.0.0.1") endpoints.add(Endpoint("127.0.0.1", payload.port))
            } else {
                endpoints.add(Endpoint("127.0.0.1", payload.port))
            }
        } else {
            val discovered = discoverPort(app, AdbMdns.TLS_PAIRING, 5000L)
            if (discovered > 0) endpoints.add(Endpoint("127.0.0.1", discovered))
        }
        if (endpoints.isEmpty()) {
            finishError(app, app.getString(R.string.adb_auto_pair_no_pairing_port))
            return
        }

        var paired = false
        var lastError: Throwable? = null
        for (endpoint in endpoints) {
            if (!isRunning()) return
            try {
                val ok = AdbPairingClient(
                    endpoint.host,
                    endpoint.port,
                    payload.code,
                    key
                ).use { it.start() }
                if (ok) {
                    paired = true
                    break
                }
                lastError = AdbException("pairing returned false")
            } catch (t: Throwable) {
                Log.w(TAG, "pair with ${endpoint.host}:${endpoint.port} failed", t)
                lastError = t
                // Wrong pairing code will fail on every endpoint; no need to retry.
                if (t is AdbInvalidPairingCodeException) break
            }
        }
        if (!paired) {
            val detail = when (lastError) {
                is AdbInvalidPairingCodeException -> app.getString(R.string.paring_code_is_wrong)
                is AdbKeyException -> app.getString(R.string.adb_error_key_store)
                is ConnectException -> app.getString(R.string.cannot_connect_port)
                else -> lastError?.message ?: app.getString(R.string.adb_auto_pair_failed_generic)
            }
            finishError(app, detail)
            return
        }

        Log.i(TAG, "paired successfully, discovering connect port")
        val connectPort = discoverPort(app, AdbMdns.TLS_CONNECT, 8000L)
        if (connectPort <= 0) {
            finishError(app, app.getString(R.string.adb_auto_pair_no_connect_port))
            return
        }

        var startError: String? = null
        try {
            val output = StringBuilder()
            AdbClient("127.0.0.1", connectPort, key).use { client ->
                client.connect()
                client.shellCommand(Starter.internalCommand) { data ->
                    output.append(String(data, Charsets.UTF_8))
                }
            }
            if (!output.contains("info: shizuku_starter exit with 0")) {
                startError = output.toString().trim()
                    .ifEmpty { app.getString(R.string.adb_auto_pair_failed_generic) }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "start Shizuku service failed", t)
            startError = t.message ?: t.javaClass.simpleName
        }
        if (startError != null) {
            finishError(app, app.getString(R.string.adb_auto_pair_start_failed, startError))
            return
        }
        finishSuccess(app)
    }

    private fun discoverPort(context: Context, serviceType: String, timeoutMs: Long): Int {
        val latch = CountDownLatch(1)
        val result = AtomicInteger(0)
        val observer = Observer<Int> { port ->
            if (port > 0 && result.compareAndSet(0, port)) {
                latch.countDown()
            }
        }
        val mdns = AdbMdns(context.applicationContext, serviceType, observer)
        return try {
            mdns.start()
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            result.get()
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS discovery $serviceType failed", t)
            result.get()
        } finally {
            try {
                mdns.stop()
            } catch (_: Throwable) {
            }
        }
    }

    private fun finishSuccess(app: Context) {
        val action = Runnable {
            stopInternal()
            WirelessAutoPairUi.saveResult(app, app.getString(R.string.adb_auto_pair_success))
            bringAppBack(app)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
    }

    private fun finishError(app: Context, detail: String) {
        val action = Runnable {
            stopInternal()
            val message = app.getString(R.string.adb_auto_pair_failed, detail)
            WirelessAutoPairUi.saveResult(app, message)
            bringAppBack(app)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
    }

    private fun stopInternal() {
        state = State.DONE
        stopPolling()
        AdbPairingAccessibilityService.refreshEventFilter()
    }

    private fun enterManual(svc: Context, reason: String) {
        if (state == State.MANUAL || state == State.DONE) return
        state = State.MANUAL
        manualNotified = true
        Log.w(TAG, "switch to manual fallback: $reason")
        toast(svc.applicationContext, R.string.adb_auto_pair_manual_fallback)
    }

    private fun bringAppBack(app: Context) {
        val svc = AdbPairingAccessibilityService.instance
        if (svc == null) {
            launchMain(app)
            return
        }
        popSettings(svc, app, 0)
    }

    private fun popSettings(svc: AccessibilityService, app: Context, attempt: Int) {
        if (attempt >= 5) {
            launchMain(app)
            return
        }
        val current = currentPackage(svc)
        if (current == null) {
            // Window transition in progress: wait a bit instead of giving up.
            main.postDelayed({ popSettings(svc, app, attempt + 1) }, 400L)
            return
        }
        if (current == app.packageName) return
        if (AdbPairingAccessibilityService.isSettingsPackage(current)) {
            try {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            } catch (t: Throwable) {
                launchMain(app)
                return
            }
            main.postDelayed({ popSettings(svc, app, attempt + 1) }, 650L)
            return
        }
        launchMain(app)
    }

    private fun currentPackage(svc: AccessibilityService): String? {
        return try {
            val active = svc.rootInActiveWindow?.packageName?.toString()
            if (!active.isNullOrEmpty()) return active
            val wins = svc.windows
            if (wins != null) {
                for (w in wins) {
                    if (w != null && (w.isFocused || w.isActive)) {
                        val pkg = try {
                            w.root?.packageName?.toString()
                        } catch (_: Throwable) {
                            null
                        }
                        if (!pkg.isNullOrEmpty()) return pkg
                    }
                }
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    private fun launchMain(app: Context) {
        try {
            val intent = Intent().apply {
                setClassName(app.packageName, "moe.shizuku.manager.MainActivity")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            app.startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "launch Shizuku failed", t)
        }
    }

    private fun toast(ctx: Context, resId: Int) {
        try {
            Toast.makeText(ctx.applicationContext, ctx.getString(resId), Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    // ---- node helpers ----

    private fun resolveRoot(
        svc: AccessibilityService,
        fallback: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        if (fallback != null &&
            AdbPairingAccessibilityService.isSettingsPackage(fallback.packageName)
        ) {
            return fallback
        }
        val active = try {
            svc.rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (active != null &&
            AdbPairingAccessibilityService.isSettingsPackage(active.packageName)
        ) {
            return active
        }
        try {
            val wins: List<AccessibilityWindowInfo>? = svc.windows
            if (wins != null) {
                var best: AccessibilityNodeInfo? = null
                var bestFocused = false
                var bestLayer = Int.MIN_VALUE
                for (w in wins) {
                    if (w == null) continue
                    val root = try {
                        w.root
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    if (!AdbPairingAccessibilityService.isSettingsPackage(root.packageName)) continue
                    val focused = w.isFocused || w.isActive
                    val layer = w.layer
                    if (best == null ||
                        (focused && !bestFocused) ||
                        (focused == bestFocused && layer > bestLayer)
                    ) {
                        best = root
                        bestFocused = focused
                        bestLayer = layer
                    }
                }
                if (best != null) return best
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun dumpTexts(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (node == null || depth > 25) return
        val text = node.text
        if (!text.isNullOrEmpty()) sb.append(text).append('\n')
        val desc = node.contentDescription
        if (!desc.isNullOrEmpty()) sb.append(desc).append('\n')
        for (i in 0 until node.childCount) {
            dumpTexts(node.getChild(i), sb, depth + 1)
        }
    }

    private fun has(root: AccessibilityNodeInfo?, text: String): Boolean = find(root, text) != null

    private fun hasAny(root: AccessibilityNodeInfo?, vararg texts: String): Boolean =
        findAny(root, *texts) != null

    private fun findAny(root: AccessibilityNodeInfo?, vararg texts: String): AccessibilityNodeInfo? {
        if (root == null) return null
        for (text in texts) {
            val node = find(root, text)
            if (node != null) return node
        }
        return null
    }

    private fun find(root: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        val heading = arrayOfNulls<AccessibilityNodeInfo>(1)
        return findNode(root, text, heading) ?: heading[0]
    }

    private fun findNode(
        node: AccessibilityNodeInfo?,
        text: String,
        heading: Array<AccessibilityNodeInfo?>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (isOnScreen(node) && node.isEnabled && matchesLabels(node, text)) {
            if (isActionBarHeading(node)) {
                if (heading[0] == null) heading[0] = node
            } else {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val result = findNode(node.getChild(i), text, heading)
            if (result != null) return result
        }
        return null
    }

    private fun isActionBarHeading(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.viewIdResourceName?.contains("action_bar_title") == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun matchesLabels(node: AccessibilityNodeInfo?, vararg labels: String): Boolean {
        if (node == null) return false
        val text = node.text
        val desc = node.contentDescription
        for (label in labels) {
            val needle = label.lowercase(Locale.ROOT)
            if (!text.isNullOrEmpty() &&
                text.toString().lowercase(Locale.ROOT).contains(needle)
            ) {
                return true
            }
            if (!desc.isNullOrEmpty() &&
                desc.toString().lowercase(Locale.ROOT).contains(needle)
            ) {
                return true
            }
        }
        return false
    }

    private fun isOnScreen(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        return try {
            if (!node.isVisibleToUser) return false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.width() > 0 && rect.height() > 0 && rect.right > 0 && rect.bottom > 0
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Tries ACTION_CLICK on the node and its ancestors first; falls back to a
     * real gesture tap because some OEM settings rows ignore performAction.
     */
    private fun click(svc: AccessibilityService?, node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (depth < 6 && current != null) {
            if (isOnScreen(current) && current.isEnabled && current.isClickable &&
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        if (!isOnScreen(node) || !node.isEnabled) return false
        return tap(svc, node)
    }

    private fun tap(svc: AccessibilityService?, node: AccessibilityNodeInfo): Boolean {
        if (svc == null) return false
        return try {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return false
            val path = Path()
            path.moveTo(rect.exactCenterX(), rect.exactCenterY())
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            svc.dispatchGesture(gesture, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "gesture tap failed", t)
            false
        }
    }

    private fun handleWifiDebuggingConsent(
        svc: AccessibilityService,
        root: AccessibilityNodeInfo
    ): Boolean {
        val looksLikeConsent = hasAny(
            root,
            "Allow wireless debugging on this network?",
            "允许在此网络上进行无线调试吗？",
            "是否允许在此网络上进行无线调试？",
            "要在此网络上允许无线调试吗？",
            "是否允许在此 WLAN 网络上进行无线调试？"
        ) || (has(root, "无线调试") && has(root, "网络") && findButton(root, "允许") != null)
        if (!looksLikeConsent) return false

        val always = findAny(
            root,
            "Always allow on this network",
            "始终允许在此网络上",
            "始终允许连接此网络"
        )
        if (always != null) {
            val checkable = findCheckable(always)
            if (checkable != null && !checkable.isChecked) {
                click(svc, checkable)
            } else if (checkable == null) {
                click(svc, always)
            }
        }
        val allow = findButton(root, "Allow", "允许") ?: return false
        return click(svc, allow)
    }

    private fun findCheckable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        var depth = 0
        while (depth < 5 && current != null) {
            if (current.isCheckable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun findButton(
        node: AccessibilityNodeInfo?,
        vararg labels: String
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val cls = node.className?.toString() ?: ""
        if (isOnScreen(node) && node.isEnabled &&
            (node.isClickable || cls.contains("Button")) &&
            matchesLabels(node, *labels)
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val result = findButton(node.getChild(i), *labels)
            if (result != null) return result
        }
        return null
    }

    private fun findSwitch(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val cls = node.className?.toString() ?: ""
        if (cls.contains("Switch") && node.isCheckable && isOnScreen(node)) return node
        for (i in 0 until node.childCount) {
            val result = findSwitch(node.getChild(i))
            if (result != null) return result
        }
        return null
    }

    /** Finds the switch in the same row as the "Wireless debugging" label. */
    private fun findSwitchNearLabel(
        root: AccessibilityNodeInfo?,
        labels: Array<String>
    ): AccessibilityNodeInfo? {
        val label = findAny(root, *labels) ?: return null
        val labelRect = Rect()
        label.getBoundsInScreen(labelRect)
        var current: AccessibilityNodeInfo? = label
        var depth = 0
        while (depth < 7 && current != null) {
            val sw = findSwitch(current)
            if (sw != null) {
                val switchRect = Rect()
                sw.getBoundsInScreen(switchRect)
                val top = maxOf(labelRect.top, switchRect.top)
                val bottom = minOf(labelRect.bottom, switchRect.bottom)
                if (bottom > top) return sw
            }
            current = current.parent
            depth++
        }
        return null
    }

    private fun findClickableRow(
        root: AccessibilityNodeInfo?,
        labels: Array<String>
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        for (label in labels) {
            val hit = findClickableNode(root, label, true)
            if (hit != null) return hit
        }
        for (label in labels) {
            val hit = findClickableNode(root, label, false)
            if (hit != null) return hit
        }
        return null
    }

    private fun findClickableNode(
        node: AccessibilityNodeInfo?,
        text: String,
        requireClickable: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (isOnScreen(node) && node.isEnabled && !isActionBarHeading(node) &&
            matchesLabels(node, text) &&
            (if (requireClickable) hasClickableAncestor(node) else hasListAncestor(node))
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val result = findClickableNode(node.getChild(i), text, requireClickable)
            if (result != null) return result
        }
        return null
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (depth < 6 && current != null) {
            if (isOnScreen(current) && current.isEnabled && current.isClickable) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun hasListAncestor(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (depth < 8 && current != null) {
            val cls = current.className?.toString()
            if (cls != null) {
                if (cls.contains("RecyclerView") || cls.contains("ListView")) return true
                if (cls.contains("Toolbar") || cls.contains("ActionBar")) return false
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun screenSignature(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        collectTexts(root, sb, 0, 12)
        return sb.toString()
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        sb: StringBuilder,
        depth: Int,
        limit: Int
    ): Int {
        if (node == null || depth > 20 || limit <= 0) return limit
        var remaining = limit
        if (isOnScreen(node)) {
            val text = node.text
            if (!text.isNullOrEmpty()) {
                sb.append(text).append('|')
                remaining--
            }
        }
        var i = 0
        while (i < node.childCount && remaining > 0) {
            remaining = collectTexts(node.getChild(i), sb, depth + 1, remaining)
            i++
        }
        return remaining
    }

    private fun scroll(
        svc: AccessibilityService?,
        root: AccessibilityNodeInfo,
        preferGesture: Boolean
    ): Boolean {
        if (!preferGesture) {
            val scrollable = findBestScrollable(root)
            if (scrollable != null &&
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            ) {
                return true
            }
        }
        if (svc == null) return false
        return try {
            val dm = svc.resources.displayMetrics
            val x = dm.widthPixels * 0.5f
            val y1 = dm.heightPixels * 0.78f
            val y2 = dm.heightPixels * 0.28f
            val path = Path()
            path.moveTo(x, y1)
            path.lineTo(x, y2)
            val stroke = GestureDescription.StrokeDescription(path, 0L, 450L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            svc.dispatchGesture(gesture, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "gesture scroll failed", t)
            false
        }
    }

    private fun findBestScrollable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val all = ArrayList<AccessibilityNodeInfo>()
        collectScrollablesPostOrder(root, all, 0)
        for (node in all) {
            val cls = node.className?.toString()
            if (cls != null && (cls.contains("RecyclerView") || cls.contains("ListView"))) {
                return node
            }
        }
        return all.firstOrNull()
    }

    private fun collectScrollablesPostOrder(
        node: AccessibilityNodeInfo?,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (node == null || depth > 25) return
        for (i in 0 until node.childCount) {
            collectScrollablesPostOrder(node.getChild(i), out, depth + 1)
        }
        if (node.isScrollable && isOnScreen(node)) {
            out.add(node)
        }
    }

    private fun dismissPairDialog(svc: AccessibilityService, root: AccessibilityNodeInfo) {
        val cancel = findAny(root, "取消", "Cancel")
        if (cancel != null && click(svc, cancel)) {
            Log.i(TAG, "pairing dialog dismissed by cancel")
            return
        }
        try {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            Log.i(TAG, "pairing dialog dismissed by back")
        } catch (t: Throwable) {
            Log.w(TAG, "dismiss pairing dialog failed", t)
        }
    }
}
