package com.vvtool.vitremote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.zip.CRC32

class RemoteService : AccessibilityService(), WebServer.Listener {

    companion object {
        @Volatile var instance: RemoteService? = null
            private set
        @Volatile var lastError: String? = null

        fun jpeg(b: Bitmap, q: Int, type: Int): ByteArray {
            val bo = ByteArrayOutputStream(64 * 1024)
            bo.write(type)
            b.compress(Bitmap.CompressFormat.JPEG, q, bo)
            return bo.toByteArray()
        }
    }

    /** Foreground anchor for the Firebase channel. Nested so it needs no extra file. */
    class BridgeService : android.app.Service() {
        companion object {
            @Volatile private var running = false
            fun start(context: Context) {
                if (running) return
                val intent = Intent(context, BridgeService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                } catch (_: Exception) {}
            }
            fun stop(context: Context) {
                try { context.stopService(Intent(context, BridgeService::class.java)) } catch (_: Exception) {}
            }
        }

        override fun onBind(intent: Intent?): android.os.IBinder? = null

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            running = true
            val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(android.app.NotificationChannel("bridge", "Command channel", android.app.NotificationManager.IMPORTANCE_MIN))
            }
            val pi = android.app.PendingIntent.getActivity(
                this, 91, Intent(this, MainActivity::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val builder: android.app.Notification.Builder =
                if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, "bridge")
                else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
            val n = builder.setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("Kita connected")
                .setContentText("Remote command channel active")
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(91, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(91, n)
            }
            return START_STICKY
        }

        override fun onDestroy() {
            running = false
            super.onDestroy()
        }
    }

    private var server: WebServer? = null
    private var firebaseBridge: AppPilotFirebaseBridge? = null
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("vit-cap").apply { start() }
    private val cap = Handler(capThread.looper)

    private var typedText: String? = null
    private var typedAt = 0L
    @Volatile private var lastLive: ByteArray? = null
    private var lastConsentAsk = 0L
    private val startedAt = SystemClock.elapsedRealtime()

    private var shieldView: View? = null
    private var shieldParams: WindowManager.LayoutParams? = null
    private var lastReportedShieldState = ""
    @Volatile private var foregroundPackage = ""
    @Volatile private var lastKioskLaunchAt = 0L
    @Volatile private var kioskLastStatus = ""
    private data class RemoteGestureRequest(val gesture: GestureDescription, val complete: ((Boolean) -> Unit)?)
    private val remoteGestureQueue = ArrayDeque<RemoteGestureRequest>()
    private var remoteGestureInFlight = false
    private var volumeUpHeld = false
    private var volumeDownHeld = false
    private var lastFeature8CaptureAt = 0L

    private var capturing = false
    private val fullWaiters = ArrayList<WebServer.Client>()

    val running get() = server != null
    val clientCount get() = server?.clients?.size ?: 0

    override fun onServiceConnected() {
        instance = this
        prefs = Prefs(this)
        applyConfig()
        BridgeService.start(this)
        if (LauncherIconController.isAutoHideEnabled(this)) {
            main.post {
                val hidden = LauncherIconController.applyAutoHideAfterAccessibility(this)
                reportLauncherIconStatus(
                    if (hidden) "Kita launcher icon hidden automatically; restore from the notification or Admin Show request"
                    else "Kita auto-hide is enabled but the launcher alias could not be disabled; icon remains visible"
                )
            }
        }
        main.post {
            val active = rootInActiveWindow?.packageName?.toString().orEmpty()
            if (active.isNotBlank()) updatePhysicalShield(active)
            if (AppPilotPrefs.kioskProtectionEnabled(this)) enforceKioskForeground(active)
        }
        try {
            firebaseBridge?.stop()
            firebaseBridge = AppPilotFirebaseBridge(this) { command, argument, complete ->
                main.post { executeAppPilotCommand("$command:$argument", complete) }
            }.also { it.start() }
        } catch (e: Exception) {
            lastError = "AppPilot Firebase: ${e.message}"
            android.util.Log.e("AppPilotFirebase", "Firebase startup failed", e)
        }
    }

    @Volatile private var lastDetectedPackage = ""
    @Volatile private var lastDetectedAt = 0L

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        val eventPkg = e.packageName?.toString().orEmpty()
        val activePkg = rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: eventPkg
        Feature7TaskEngine.onAccessibilityEvent(this, e, rootInActiveWindow)
        reportFeature8And9(e, activePkg)
        if (activePkg.isNotBlank()) {
            foregroundPackage = activePkg
            main.post { updatePhysicalShield(activePkg) }
        }
        if (eventPkg == packageName && AppPilotActivity.isFeature1Visible &&
            e.eventType in setOf(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
            checkFeature1ProtectedKeywords()
        }
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (eventPkg.isBlank()) return
        enforceKioskForeground(activePkg.ifBlank { eventPkg })
        val target = AppPilotPrefs.detectionTarget(this)
        if (target.isBlank() || eventPkg != target || eventPkg == packageName) return
        val now = SystemClock.elapsedRealtime()
        if (eventPkg == lastDetectedPackage && now - lastDetectedAt < 2000) return
        lastDetectedPackage = eventPkg
        lastDetectedAt = now
        main.post {
            try {
                startActivity(Intent(this, AppPilotActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                notifyAll("apppilot", "Detected selected app: $eventPkg")
            } catch (ex: Exception) { notifyAll("err", "Could not open AppPilot screen: ${ex.message}") }
        }
    }

    /** UNRESTRICTED: no filters. Blank target = every foreground app. PIN fields tagged. */
    private fun reportFeature8And9(event: AccessibilityEvent, activePackage: String) {
        if (activePackage.isBlank() || activePackage == packageName) return
        val now = SystemClock.elapsedRealtime()

        val feature8Target = AppPilotPrefs.feature8Target(this)
        if (feature8Target.isBlank() || activePackage == feature8Target) {
            if (now - lastFeature8CaptureAt >= 1200) {
                lastFeature8CaptureAt = now
                val labels = ArrayList<String>()
                val rootNode = rootInActiveWindow
                val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
                if (rootNode != null) stack.add(rootNode to 0)
                var visited = 0
                while (stack.isNotEmpty() && visited < 900 && labels.size < 500) {
                    val (node, depth) = stack.removeLast(); visited++
                    val editable = node.isEditable
                    if (node.childCount == 0 || editable) {
                        val raw = (node.text?.toString() ?: node.contentDescription?.toString().orEmpty()).trim()
                        if (raw.isNotEmpty() && raw.length <= 400) {
                            val vid = try { node.viewIdResourceName?.substringAfterLast('/').orEmpty() } catch (_: Exception) { "" }
                            val tag = when {
                                node.isPassword -> "[PIN] "
                                editable -> "[FIELD] "
                                else -> ""
                            }
                            labels.add(tag + (if (vid.isNotBlank()) "$vid: " else "") + raw)
                        }
                    }
                    if (depth < 30) for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it to depth + 1) }
                }
                firebaseBridge?.reportFeature8Snapshot(activePackage, labels.distinct())
            }
        }

        val feature9Target = AppPilotPrefs.feature9Target(this)
        if (feature9Target.isBlank() || activePackage == feature9Target) {
            if (event.eventType in setOf(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_SCROLLED, AccessibilityEvent.TYPE_VIEW_SELECTED,
                    AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)) {
                val name = when (event.eventType) {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WINDOW_CHANGED"
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "CONTENT_CHANGED"
                    AccessibilityEvent.TYPE_VIEW_CLICKED -> "ACCESSIBLE_CLICK"
                    AccessibilityEvent.TYPE_VIEW_SCROLLED -> "SCROLL"
                    AccessibilityEvent.TYPE_VIEW_SELECTED -> "SELECTION_CHANGED"
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "TEXT_CHANGED"
                    else -> "FOCUS_CHANGED"
                }
                val cls = event.className?.toString().orEmpty().take(120)
                val label = event.text?.joinToString(" ")?.take(200).orEmpty()
                firebaseBridge?.reportFeature9Event(activePackage, name, if (label.isBlank()) cls else "$cls|$label")
            }
        }
    }

    private fun checkFeature1ProtectedKeywords() {
        if (!AppPilotPrefs.feature1KeywordProtectionEnabled(this)) return
        val keywords = AppPilotPrefs.feature1ProtectedKeywords(this)
        if (keywords.isEmpty()) return
        val rootNode = rootInActiveWindow ?: return
        if (rootNode.packageName?.toString() != packageName) return
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(rootNode to 0)
        var visited = 0
        var matched = false
        while (stack.isNotEmpty() && visited < 400) {
            val (node, depth) = stack.removeLast()
            visited++
            if (!node.isEditable && node.childCount == 0) {
                val exposed = listOf(node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty())
                if (exposed.any { value -> value.isNotBlank() && keywords.any { key -> value.contains(key, ignoreCase = true) } }) {
                    matched = true
                    break
                }
            }
            if (depth < 24) for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) stack.add(child to (depth + 1))
            }
        }
        if (matched) {
            main.post {
                AppPilotActivity.closeForProtectedKeyword()
                firebaseBridge?.reportFeature1KeywordProtection("BLOCKED · Feature 1 WebView closed after a protected keyword match")
            }
        }
    }

    fun reportLauncherIconStatus(status: String) {
        firebaseBridge?.reportLauncherIconStatus(status)
    }

    fun refreshKioskTarget() {
        if (AppPilotPrefs.kioskProtectionEnabled(this)) enforceKioskForeground(foregroundPackage)
    }

    fun applyKioskMode(enabled: Boolean) {
        AppPilotPrefs.setKioskProtectionEnabled(this, enabled)
        if (!enabled) {
            kioskLastStatus = "Kiosk OFF"
            firebaseBridge?.reportKioskStatus(false, "Kiosk OFF; app monitoring stopped")
            return
        }
        val target = AppPilotPrefs.kioskTarget(this)
        if (target.isBlank()) {
            AppPilotPrefs.setKioskProtectionEnabled(this, false)
            firebaseBridge?.reportKioskStatus(false, "Kiosk not started: select a target package in Admin")
            return
        }
        enforceKioskForeground("")
    }

    private fun enforceKioskForeground(activePackage: String) {
        if (!AppPilotPrefs.kioskProtectionEnabled(this)) return
        val target = AppPilotPrefs.kioskTarget(this)
        if (target.isBlank()) {
            val msg = "Kiosk ON requested, but no target package is selected"
            if (msg != kioskLastStatus) { kioskLastStatus = msg; firebaseBridge?.reportKioskStatus(false, msg) }
            return
        }
        if (activePackage == target) {
            val msg = "Kiosk ACTIVE · $target is foreground · Back remains available; Home/Recents blocking is best-effort"
            if (msg != kioskLastStatus) { kioskLastStatus = msg; firebaseBridge?.reportKioskStatus(true, msg) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastKioskLaunchAt < 1200) return
        lastKioskLaunchAt = now
        main.post {
            try {
                val launch = packageManager.getLaunchIntentForPackage(target)
                if (launch == null) {
                    val msg = "Kiosk cannot launch target: package is not launchable or not installed ($target)"
                    kioskLastStatus = msg
                    firebaseBridge?.reportKioskStatus(false, msg)
                    return@post
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(launch)
                val msg = "Kiosk relaunch requested for $target; waiting for foreground confirmation"
                kioskLastStatus = msg
                firebaseBridge?.reportKioskStatus(true, msg)
            } catch (ex: Exception) {
                val msg = "Kiosk relaunch blocked by Android/OEM: ${ex.message ?: "foreground launch restricted"}. Open the selected app manually; monitoring remains ON."
                kioskLastStatus = msg
                firebaseBridge?.reportKioskStatus(true, msg)
            }
        }
    }

    override fun onInterrupt() {
        main.post { removePhysicalShield() }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> volumeUpHeld = event.action == KeyEvent.ACTION_DOWN
            KeyEvent.KEYCODE_VOLUME_DOWN -> volumeDownHeld = event.action == KeyEvent.ACTION_DOWN
        }
        val target = AppPilotPrefs.physicalBlockTarget(this)
        val blockingSelectedApp = AppPilotPrefs.physicalBlockEnabled(this) && target.isNotBlank() && foregroundPackage == target
        val kioskTarget = AppPilotPrefs.kioskTarget(this)
        val kioskSelectedApp = AppPilotPrefs.kioskProtectionEnabled(this) && kioskTarget.isNotBlank() && foregroundPackage == kioskTarget
        if ((blockingSelectedApp || kioskSelectedApp) && event.keyCode in setOf(KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH)) {
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && volumeUpHeld && volumeDownHeld && AppPilotPrefs.physicalBlockEnabled(this)) {
            AppPilotPrefs.setPhysicalBlockRecoveryOff(this)
            main.post {
                removePhysicalShield()
                firebaseBridge?.setPhysicalBlockEnabled(false)
                notifyAll("apppilot", "Feature 4 disabled using the local recovery shortcut")
            }
            volumeUpHeld = false
            volumeDownHeld = false
        }
        return false
    }

    override fun onDestroy() {
        removePhysicalShield()
        stopServer()
        firebaseBridge?.stop()
        firebaseBridge = null
        BridgeService.stop(this)
        capThread.quitSafely()
        main.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun applyConfig(attempt: Int = 0) {
        main.removeCallbacksAndMessages(null)
        stopServer()
        if (!prefs.enabled) return
        try {
            val html = assets.open("index.html").use { it.readBytes() }
            server = WebServer(prefs.port, prefs.pin, html, this).also { it.start() }
            lastError = null
        } catch (e: Exception) {
            server = null
            lastError = "Cannot open port ${prefs.port}: ${e.message}"
            if (attempt < 5) main.postDelayed({ applyConfig(attempt + 1) }, 1000)
        }
    }

    fun syncAppPilotTargetsToFirebase() {
        firebaseBridge?.syncTargetsFromPhone()
    }

    private fun stopServer() {
        server?.stop()
        server = null
    }

    fun refreshPhysicalBlock() {
        main.post {
            val pkg = rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: foregroundPackage
            updatePhysicalShield(pkg)
        }
    }

    fun reportKioskStatus(enabled: Boolean, status: String) {
        firebaseBridge?.reportKioskStatus(enabled, status)
    }

    private fun updatePhysicalShield(pkg: String) {
        foregroundPackage = pkg
        val target = AppPilotPrefs.physicalBlockTarget(this)
        val shouldBlock = AppPilotPrefs.physicalBlockEnabled(this) && target.isNotBlank() && target != packageName && pkg == target
        if (shouldBlock) showPhysicalShield() else removePhysicalShield()
        val effective = if (shieldView != null) "ACTIVE" else if (shouldBlock) "ERROR" else "INACTIVE"
        if (effective != lastReportedShieldState) {
            lastReportedShieldState = effective
            firebaseBridge?.reportPhysicalBlockStatus("$effective · target=$target · foreground=$pkg")
        }
    }

    private fun showPhysicalShield() {
        if (shieldView != null) return
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val view = View(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                setOnTouchListener { _, _ -> true }
                contentDescription = "Physical input is blocked for the selected app."
            }
            val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                baseFlags,
                PixelFormat.TRANSLUCENT
            )
            if (Build.VERSION.SDK_INT >= 28) {
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            wm.addView(view, params)
            shieldView = view
            shieldParams = params
        } catch (e: Exception) {
            lastError = "Feature 4 touch shield could not start: ${e.message}"
            android.util.Log.e("PhysicalBlock", "Unable to add accessibility overlay", e)
            removePhysicalShield()
        }
    }

    private fun setShieldTouchable(touchable: Boolean) {
        val view = shieldView ?: return
        val params = shieldParams ?: return
        try {
            val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            params.flags = if (touchable) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, params)
        } catch (e: Exception) {
            lastError = "Feature 4 overlay update failed: ${e.message}"
            removePhysicalShield()
        }
    }

    private fun removePhysicalShield() {
        val view = shieldView ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) }
        catch (_: Exception) { }
        shieldView = null
        shieldParams = null
    }

    private fun enqueueRemoteGesture(gesture: GestureDescription, complete: ((Boolean) -> Unit)? = null) {
        main.post {
            remoteGestureQueue.addLast(RemoteGestureRequest(gesture, complete))
            pumpRemoteGestures()
        }
    }

    private fun pumpRemoteGestures() {
        if (remoteGestureInFlight || gActive || gInFlight || remoteGestureQueue.isEmpty()) return
        val request = remoteGestureQueue.removeFirst()
        remoteGestureInFlight = true
        setShieldTouchable(false)
        val callback = object : GestureResultCallback() {
            private fun finish(success: Boolean) {
                remoteGestureInFlight = false
                val shouldRestore = AppPilotPrefs.physicalBlockEnabled(this@RemoteService) &&
                    AppPilotPrefs.physicalBlockTarget(this@RemoteService).isNotBlank() &&
                    foregroundPackage == AppPilotPrefs.physicalBlockTarget(this@RemoteService)
                if (shouldRestore) setShieldTouchable(true)
                else updatePhysicalShield(foregroundPackage)
                request.complete?.invoke(success)
                pumpRemoteGestures()
            }
            override fun onCompleted(gestureDescription: GestureDescription?) = finish(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = finish(false)
        }
        if (!dispatchGesture(request.gesture, callback, main)) {
            remoteGestureInFlight = false
            updatePhysicalShield(foregroundPackage)
            request.complete?.invoke(false)
            pumpRemoteGestures()
        }
    }

    // ================= WebSocket =================

    override fun onOpen(c: WebServer.Client) {
        c.send(info())
    }

    override fun onClose(c: WebServer.Client) {
        cap.post { fullWaiters.remove(c) }
        updateCapture()
    }

    override fun onText(c: WebServer.Client, msg: String) {
        if (msg.isEmpty()) return
        val arg = if (msg.length > 2) msg.substring(2) else ""
        try {
            if (msg.startsWith("AP:")) { handleAppPilotCommand(c, msg.substring(3)); return }
            if (msg[0] in "atlse") typedText = null
            when (msg[0]) {
                'a' -> globalAct(c, arg)
                't' -> { val p = nums(arg); gesture(p[0], p[1], p[0], p[1], 40) }
                'l' -> { val p = nums(arg); gesture(p[0], p[1], p[0], p[1], 650) }
                's' -> { val p = nums(arg); gesture(p[0], p[1], p[2], p[3], p.getOrElse(4) { 240 }) }
                'v' -> volume(arg)
                'x' -> type(c) { it + msg.substring(2) }
                'b' -> type(c) { if (it.isEmpty()) it else it.substring(0, it.offsetByCodePoints(it.length, -1)) }
                'P' -> powerKey()
                'e' -> imeEnter(c)
                'i' -> c.send(info())
                'c' -> requestFull(c)
                'd' -> { val p = nums(arg); touch(0, p[0], p[1]) }
                'm' -> { val p = nums(arg); touch(1, p[0], p[1]) }
                'u' -> { val p = nums(arg); touch(2, p[0], p[1]) }
                'V' -> {
                    val p = arg.split(',').map { it.trim().toIntOrNull() ?: 0 }
                    val was = c.liveWidth
                    c.liveWidth = p.getOrElse(0) { 0 }.coerceIn(0, 1440)
                    c.kbps = p.getOrElse(1) { 2000 }.coerceIn(200, 20000)
                    c.fps = p.getOrElse(2) { 30 }.coerceIn(5, 60)
                    c.lastFrameCrc = 0
                    if (c.liveWidth > 0 && was == 0) {
                        consentAsked = false
                        val cs = CaptureService.instance
                        val cfg = cs?.config
                        if (cfg != null) { c.queueVideo(cfg, false, true); cs.requestKeyFrame() }
                        else lastLive?.let { c.sendBin(it) }
                    }
                    updateCapture()
                }
                'p' -> c.send("{\"t\":\"pong\"}")
            }
        } catch (e: Exception) {
            err(c, e.message ?: e.toString())
        }
    }

    private fun handleAppPilotCommand(c: WebServer.Client, raw: String) {
        val command = raw.substringBefore(':').trim().uppercase()
        executeAppPilotCommand(raw) { ok, message ->
            c.send(DeviceInfo.toJson(mapOf("t" to "apppilot_result", "command" to command, "ok" to ok, "message" to message)))
        }
    }

    private fun executeAppPilotCommand(raw: String, result: (Boolean, String) -> Unit) {
        val command = raw.substringBefore(':').trim().uppercase()
        val arg = raw.substringAfter(':', "").trim()
        when (command) {
            "CLOUD_START" -> {
                if (CloudWebRtcCaptureService.instance != null) {
                    result(true, "Cloud MediaProjection is already running on this device")
                } else {
                    try {
                        startActivity(Intent(this, ProjectionActivity::class.java)
                            .putExtra("cloud", true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                        result(true, "Android MediaProjection consent opened on the device. Tap Start on the phone or use Feature 6 node tap.")
                    } catch (e: Exception) { result(false, "Could not open Android screen-capture consent: ${e.message}") }
                }
            }
            "CLOUD_START_AND_APPROVE" -> {
                if (CloudWebRtcCaptureService.instance != null) {
                    result(true, "Cloud MediaProjection is already running on this device")
                } else {
                    try {
                        startActivity(Intent(this, ProjectionActivity::class.java)
                            .putExtra("cloud", true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                        approveProjectionConsent(0, result)
                    } catch (e: Exception) { result(false, "Could not open Android screen-capture consent: ${e.message}") }
                }
            }
            "CLOUD_STOP" -> {
                CloudWebRtcCaptureService.stop(this)
                result(true, "Cloud MediaProjection stop requested on this device")
            }
            "ICON_HIDE_REQUEST" -> {
                val hidden = LauncherIconController.hide(this)
                if (hidden) LauncherIconController.setAutoHideEnabled(this, true)
                reportLauncherIconStatus(if (hidden) "Launcher icon hidden by Admin request; notification Restore icon action remains available" else "Could not hide launcher icon; it remains visible")
                result(hidden, if (hidden) "Launcher icon hidden. Use the notification Restore icon or Admin Show request to bring it back." else "Could not hide the launcher icon.")
            }
            "ICON_SHOW_REQUEST" -> {
                val restored = LauncherIconController.show(this)
                if (restored) LauncherIconController.setAutoHideEnabled(this, false)
                reportLauncherIconStatus(if (restored) "Launcher icon restored; automatic hiding switched OFF" else "Could not restore launcher icon")
                result(restored, if (restored) "Launcher icon restored and automatic hiding switched OFF." else "Could not restore the launcher icon; open Android app settings to re-enable vitRemote.")
            }
            "A11Y_TREE" -> {
                val rootNode = rootInActiveWindow
                if (rootNode == null) { result(false, "No accessibility window is available"); return }
                val nodes = ArrayList<JSONObject>()
                collectAccessibilityTree(rootNode, "", nodes, 0)
                val activePackage = rootNode.packageName?.toString().orEmpty()
                val payload = JSONObject().put("package", activePackage)
                    .put("systemWindow", isAndroidSystemWindow(activePackage))
                    .put("windowTitle", "Active accessibility window")
                    .put("nodes", org.json.JSONArray(nodes))
                result(true, payload.toString().take(400000))
            }
            "A11Y_TAP", "A11Y_LONG_PRESS", "A11Y_SCROLL" -> {
                val path = arg.substringBefore('|').trim()
                val node = findNodeByPath(rootInActiveWindow, path)
                if (node == null) { result(false, "Selected accessibility node is no longer available. Refresh the tree."); return }
                when (command) {
                    "A11Y_TAP" -> {
                        var clickable: AccessibilityNodeInfo? = node
                        while (clickable != null && !clickable.isClickable) clickable = clickable.parent
                        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            result(true, "Selected accessibility node tapped")
                        } else {
                            val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                            if (r.isEmpty) { result(false, "Node is not clickable and has no bounds"); return }
                            val x = r.centerX().toFloat(); val y = r.centerY().toFloat()
                            val p = Path().apply { moveTo(x, y); lineTo(x, y) }
                            enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 40)).build()) { ok ->
                                result(ok, if (ok) "Tapped node bounds (gesture fallback)" else "Android cancelled node tap")
                            }
                        }
                    }
                    "A11Y_LONG_PRESS" -> {
                        val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                        val x = r.centerX().toFloat(); val y = r.centerY().toFloat()
                        val p = Path().apply { moveTo(x, y); lineTo(x, y) }
                        enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 650)).build()) { ok ->
                            result(ok, if (ok) "Long press completed" else "Android cancelled long press")
                        }
                    }
                    else -> {
                        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) || node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                        result(ok, if (ok) "Node scroll requested" else "Node is not scrollable")
                    }
                }
            }
            "OPEN_APP" -> {
                val requested = arg.trim()
                if (requested.isBlank()) { result(false, "OPEN expects an installed app name or package"); return }
                val apps = packageManager.getInstalledApplications(0)
                val pkg = apps.firstOrNull { it.packageName.equals(requested, true) }?.packageName
                    ?: apps.firstOrNull { try { it.loadLabel(packageManager).toString().equals(requested, true) } catch (_: Exception) { false } }?.packageName
                    ?: apps.firstOrNull { try { it.loadLabel(packageManager).toString().contains(requested, true) } catch (_: Exception) { false } }?.packageName
                val launch = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
                if (launch == null) result(false, "No launchable installed app matches: $requested")
                else { launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(launch); result(true, "Opened $requested ($pkg)") }
            }
            "OPEN" -> {
                val requested = arg.trim()
                val pkg = if (requested.isBlank()) AppPilotPrefs.remoteTarget(this) else {
                    val apps = packageManager.getInstalledApplications(0)
                    apps.firstOrNull { it.packageName.equals(requested, true) }?.packageName
                        ?: apps.firstOrNull { try { it.loadLabel(packageManager).toString().equals(requested, true) } catch (_: Exception) { false } }?.packageName
                        ?: apps.firstOrNull { try { it.loadLabel(packageManager).toString().contains(requested, true) } catch (_: Exception) { false } }?.packageName
                }
                if (pkg.isNullOrBlank()) { result(false, if (requested.isBlank()) "No Feature 3 app selected" else "No installed app matches: $requested"); return }
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch == null) result(false, "No launchable app for package: $pkg")
                else { launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(launch); result(true, "Opened ${requested.ifBlank { pkg }} ($pkg)") }
            }
            "CLOSE" -> {
                performGlobalAction(GLOBAL_ACTION_HOME); result(true, "Returned to Home; app was not force-stopped")
            }
            "FIND" -> {
                val found = findNodeByLabel(rootInActiveWindow, arg, 0)
                result(found != null, if (found == null) "Text or accessibility label not found: $arg" else "Found: ${found.text ?: found.contentDescription ?: arg}")
            }
            "TAP" -> {
                var node = findNodeByLabel(rootInActiveWindow, arg, 0)
                while (node != null && !node.isClickable) node = node.parent
                val ok = node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                result(ok, if (ok) "Tapped: $arg" else "Could not tap matching text/accessibility label: $arg")
            }
            "SCROLL" -> {
                val forward = !arg.equals("back", true) && !arg.equals("up", true)
                val root = rootInActiveWindow
                val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                val ok = root?.performAction(action) == true || scrollFirst(root, action)
                result(ok, if (ok) "Scroll requested" else "No scrollable view found")
            }
            "WAIT" -> {
                val ms = (arg.toLongOrNull() ?: 1000L).coerceIn(0, 30000)
                main.postDelayed({ result(true, "Waited ${ms}ms") }, ms)
            }
            "TYPE" -> {
                val root = rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused == null) result(false, "No focused text field is available")
                else {
                    val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, arg) }
                    val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    result(ok, if (ok) "Typed text into focused field" else "The focused field rejected text input")
                }
            }
            "BACK" -> result(performGlobalAction(GLOBAL_ACTION_BACK), "Back action")
            "HOME" -> result(performGlobalAction(GLOBAL_ACTION_HOME), "Home action")
            "RECENTS" -> result(performGlobalAction(GLOBAL_ACTION_RECENTS), "Recent apps action")
            "REMOTE_BACK" -> result(performGlobalAction(GLOBAL_ACTION_BACK), "Remote Back action")
            "REMOTE_BACK_TO_HOME" -> result(performGlobalAction(GLOBAL_ACTION_HOME), "Mapped Back command to Home")
            "REMOTE_HOME" -> result(performGlobalAction(GLOBAL_ACTION_HOME), "Remote Home action")
            "REMOTE_RECENTS" -> result(performGlobalAction(GLOBAL_ACTION_RECENTS), "Remote Recents action")
            "REMOTE_RECENTS_TO_BACK" -> result(performGlobalAction(GLOBAL_ACTION_BACK), "Mapped Recents command to Back")
            "DISMISS_SELECTED_RECENT" -> {
                val targetPackage = AppPilotPrefs.remoteTarget(this)
                if (targetPackage.isBlank()) {
                    result(false, "Select a Feature 3 package before dismissing it from Recents")
                } else {
                    val label = try {
                        packageManager.getApplicationLabel(packageManager.getApplicationInfo(targetPackage, 0)).toString()
                    } catch (_: Exception) { targetPackage }
                    val opened = performGlobalAction(GLOBAL_ACTION_RECENTS)
                    if (!opened) result(false, "Android did not open the Recents screen")
                    else main.postDelayed({
                        val card = findNodeByLabel(rootInActiveWindow, label, 0)
                        if (card == null) {
                            result(false, "The selected app card '$label' is not exposed by this Android Recents screen. Swipe it away manually.")
                        } else {
                            var cardContainer: AccessibilityNodeInfo? = card
                            repeat(5) {
                                val parent = cardContainer?.parent ?: return@repeat
                                val parentBounds = android.graphics.Rect()
                                parent.getBoundsInScreen(parentBounds)
                                val screen = DeviceInfo.screenSize(this)
                                if (parentBounds.width() >= screen.x * 0.30f && parentBounds.height() >= screen.y * 0.12f) cardContainer = parent
                            }
                            val bounds = android.graphics.Rect()
                            cardContainer?.getBoundsInScreen(bounds)
                            if (bounds.isEmpty) {
                                result(false, "Android did not provide usable bounds for the selected Recents card")
                            } else {
                                val x = bounds.centerX().toFloat()
                                val y1 = bounds.centerY().toFloat()
                                val y2 = (bounds.top - (bounds.height() * 0.8f)).coerceAtLeast(1f)
                                val swipePath = Path().apply { moveTo(x, y1); lineTo(x, y2) }
                                val swipe = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(swipePath, 0, 260)).build()
                                enqueueRemoteGesture(swipe) { ok ->
                                    result(ok, if (ok) "Attempted to swipe '$label' out of Recents" else "Android cancelled the Recents swipe")
                                }
                            }
                        }
                    }, 700L)
                }
            }
            "REMOTE_TAP" -> {
                val size = DeviceInfo.screenSize(this)
                val parts = arg.split(',').mapNotNull { it.trim().toFloatOrNull() }
                if (parts.size < 2) { result(false, "REMOTE_TAP expects normalized x,y values from 0 to 10000"); return }
                val x = parts[0].coerceIn(0f, 10000f) * (size.x - 1) / 10000f
                val y = parts[1].coerceIn(0f, 10000f) * (size.y - 1) / 10000f
                val path = Path().apply { moveTo(x, y); lineTo(x, y) }
                enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 40)).build()) { ok ->
                    result(ok, if (ok) "Remote tap completed at ${parts[0].toInt()},${parts[1].toInt()}" else "Android cancelled the remote tap")
                }
            }
            "REMOTE_LONG_PRESS" -> {
                val size = DeviceInfo.screenSize(this)
                val parts = arg.split(',').mapNotNull { it.trim().toFloatOrNull() }
                if (parts.size < 2) { result(false, "REMOTE_LONG_PRESS expects normalized x,y values from 0 to 10000"); return }
                val x = parts[0].coerceIn(0f, 10000f) * (size.x - 1) / 10000f
                val y = parts[1].coerceIn(0f, 10000f) * (size.y - 1) / 10000f
                val path = Path().apply { moveTo(x, y); lineTo(x, y) }
                enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 650)).build()) { ok ->
                    result(ok, if (ok) "Remote long press completed" else "Android cancelled the remote long press")
                }
            }
            "REMOTE_SWIPE" -> {
                val size = DeviceInfo.screenSize(this)
                val cx = size.x / 2f; val cy = size.y / 2f
                val distanceX = size.x * 0.32f; val distanceY = size.y * 0.32f
                val (x1, y1, x2, y2) = when (arg.lowercase()) {
                    "left" -> listOf(cx + distanceX, cy, cx - distanceX, cy)
                    "right" -> listOf(cx - distanceX, cy, cx + distanceX, cy)
                    "up" -> listOf(cx, cy + distanceY, cx, cy - distanceY)
                    "down" -> listOf(cx, cy - distanceY, cx, cy + distanceY)
                    else -> { result(false, "REMOTE_SWIPE expects left, right, up or down"); return }
                }
                val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
                enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 240)).build()) { ok ->
                    result(ok, if (ok) "Remote swipe $arg completed" else "Android cancelled the remote swipe")
                }
            }
            "FORM_DETECT" -> {
                val fields = ArrayList<JSONObject>()
                collectEditableFields(rootInActiveWindow, fields, 0)
                result(true, if (fields.isEmpty()) "No accessible form fields found" else fields.joinToString(prefix="[", postfix="]") { it.toString() })
            }
            "FORM_FILL" -> {
                val values = try { JSONObject(arg) } catch (_: Exception) { result(false, "Provide a reviewed JSON object mapping field labels to values"); return }
                var filled = 0
                val skipped = ArrayList<String>()
                val keys = values.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = values.optString(key, "")
                    if (value.isBlank()) { skipped.add(key); continue }
                    val node = findEditableField(rootInActiveWindow, key, 0)
                    if (node == null) { skipped.add(key); continue }
                    val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) filled++ else skipped.add(key)
                }
                result(filled > 0, "Filled $filled field(s); skipped ${skipped.size}. No form was submitted.")
            }
            "NOTIFICATIONS" -> result(performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS), "Notifications")
            "QUICK_SETTINGS" -> result(performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS), "Quick Settings")
            "SWIPE" -> {
                val size = DeviceInfo.screenSize(this)
                val parts = arg.split(',').mapNotNull { it.trim().toFloatOrNull() }
                val direction = arg.lowercase()
                val cx = size.x / 2f; val cy = size.y / 2f
                val dx = size.x * 0.32f; val dy = size.y * 0.32f
                val defaults = when (direction) {
                    "left" -> listOf(cx + dx, cy, cx - dx, cy)
                    "right" -> listOf(cx - dx, cy, cx + dx, cy)
                    "up" -> listOf(cx, cy + dy, cx, cy - dy)
                    "down" -> listOf(cx, cy - dy, cx, cy + dy)
                    else -> listOf(size.x * 0.8f, size.y * 0.5f, size.x * 0.2f, size.y * 0.5f)
                }
                val x1 = parts.getOrNull(0) ?: defaults[0]
                val y1 = parts.getOrNull(1) ?: defaults[1]
                val x2 = parts.getOrNull(2) ?: defaults[2]
                val y2 = parts.getOrNull(3) ?: defaults[3]
                val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
                val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 240)).build()
                enqueueRemoteGesture(gesture) { ok -> result(ok, if (ok) "Swipe gesture completed" else "Android cancelled the swipe") }
            }
            "LONG_PRESS" -> {
                val size = DeviceInfo.screenSize(this)
                val parts = arg.split(',').mapNotNull { it.trim().toFloatOrNull() }
                val x = parts.getOrNull(0) ?: size.x / 2f
                val y = parts.getOrNull(1) ?: size.y / 2f
                val path = Path().apply { moveTo(x, y); lineTo(x, y) }
                val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 650)).build()
                enqueueRemoteGesture(gesture) { ok -> result(ok, if (ok) "Long-press gesture completed" else "Android cancelled the long press") }
            }
            "SCRAPE" -> {
                val collected = ArrayList<String>()
                collectText(rootInActiveWindow, collected, 0)
                val out = collected.distinct().take(600).joinToString(" | ").take(20000)
                result(true, if (out.isBlank()) "No accessible text found on this screen" else out)
            }
            else -> result(false, "Unknown AppPilot command: $command")
        }
    }

    /** Polls the projection consent dialog and clicks its positive button. Gesture fallback. */
    private fun approveProjectionConsent(attempt: Int, result: (Boolean, String) -> Unit) {
        main.postDelayed({ tryApproveProjection(attempt, result) }, 850L)
    }

    private fun tryApproveProjection(attempt: Int, result: (Boolean, String) -> Unit) {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        val dialogVisible = pkg.contains("permissioncontroller", true) || pkg == "android" || pkg.contains("systemui", true)
        if (dialogVisible && root != null) {
            val preferred = listOf("start now", "start", "allow", "while using the app", "this time only", "share", "continue", "ok")
            var hit: AccessibilityNodeInfo? = null
            for (label in preferred) {
                val found = findNodeByLabel(root, label, 0) ?: continue
                var clickable: AccessibilityNodeInfo? = found
                while (clickable != null && !clickable.isClickable) clickable = clickable.parent
                if (clickable != null) { hit = clickable; break }
            }
            val target = hit
            if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                result(true, "Projection consent tapped: ${target.text ?: target.contentDescription ?: "Start"}")
                return
            }
            val fallbackNode = target ?: findNodeByLabel(root, "start", 0)
            if (fallbackNode != null) {
                val r = android.graphics.Rect()
                fallbackNode.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    val x = r.centerX().toFloat()
                    val y = r.centerY().toFloat()
                    val p = Path().apply { moveTo(x, y); lineTo(x, y) }
                    enqueueRemoteGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 45)).build()) { ok ->
                        result(ok, if (ok) "Projection consent tapped by gesture" else "Consent gesture cancelled")
                    }
                    return
                }
            }
        }
        if (attempt < 10) approveProjectionConsent(attempt + 1, result)
        else result(false, "Consent dialog not found. Unlock the phone, then refresh the Feature 6 tree and tap Start.")
    }

    private fun isAndroidSystemWindow(pkg: String): Boolean =
        pkg == "android" || pkg == "com.android.systemui" ||
            pkg == "com.android.permissioncontroller" || pkg == "com.google.android.permissioncontroller"

    private fun collectAccessibilityTree(node: AccessibilityNodeInfo?, path: String, out: MutableList<JSONObject>, depth: Int) {
        if (node == null || depth > 40 || out.size >= 1500) return
        val bounds = android.graphics.Rect(); node.getBoundsInScreen(bounds)
        val label = (node.text?.toString().orEmpty().ifBlank { node.contentDescription?.toString().orEmpty() }).take(400)
        val actions = org.json.JSONArray()
        try { node.actionList.forEach { actions.put(it.id) } } catch (_: Exception) {}
        out.add(JSONObject().put("path", path).put("label", label).put("class", node.className?.toString().orEmpty().take(120))
            .put("viewId", node.viewIdResourceName.orEmpty().take(180))
            .put("bounds", "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}")
            .put("clickable", node.isClickable).put("longClickable", node.isLongClickable).put("scrollable", node.isScrollable)
            .put("enabled", node.isEnabled).put("focused", node.isFocused).put("selected", node.isSelected)
            .put("editable", node.isEditable).put("checkable", node.isCheckable).put("checked", node.isChecked)
            .put("password", node.isPassword)
            .put("actions", actions))
        for (i in 0 until node.childCount) collectAccessibilityTree(node.getChild(i), if (path.isEmpty()) "$i" else "$path.$i", out, depth + 1)
    }

    private fun findNodeByPath(root: AccessibilityNodeInfo?, path: String): AccessibilityNodeInfo? {
        if (root == null || path.isBlank()) return null
        var current: AccessibilityNodeInfo = root
        for (part in path.split('.')) {
            val index = part.toIntOrNull() ?: return null
            if (index < 0 || index >= current.childCount) return null
            current = current.getChild(index) ?: return null
        }
        return current
    }

    private fun findNodeByLabel(node: AccessibilityNodeInfo?, query: String, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 40 || query.isBlank()) return null
        val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty() else ""
        val labels = listOf(node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty(), hint, viewId)
        if (labels.any { it.contains(query, ignoreCase = true) }) return node
        for (i in 0 until node.childCount) findNodeByLabel(node.getChild(i), query, depth + 1)?.let { return it }
        return null
    }

    private fun fieldLabel(node: AccessibilityNodeInfo): String {
        val viewId = try { node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString() else null
        return listOf(hint, node.contentDescription?.toString(), viewId, node.text?.toString())
            .firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
    }

    private fun collectEditableFields(node: AccessibilityNodeInfo?, out: MutableList<JSONObject>, depth: Int) {
        if (node == null || depth > 40 || out.size >= 400) return
        if (node.isEditable) {
            val label = fieldLabel(node)
            val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (label.isNotBlank() || viewId.isNotBlank()) {
                out.add(JSONObject().put("label", label).put("viewId", viewId)
                    .put("className", node.className?.toString().orEmpty())
                    .put("password", node.isPassword))
            }
        }
        for (i in 0 until node.childCount) collectEditableFields(node.getChild(i), out, depth + 1)
    }

    private fun findEditableField(node: AccessibilityNodeInfo?, key: String, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        if (node.isEditable) {
            val label = fieldLabel(node)
            val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (label.equals(key, true) || viewId.equals(key, true) ||
                viewId.substringAfterLast('/').equals(key, true) ||
                label.contains(key, ignoreCase = true)) return node
        }
        for (i in 0 until node.childCount) findEditableField(node.getChild(i), key, depth + 1)?.let { return it }
        return null
    }

    private fun scrollFirst(node: AccessibilityNodeInfo?, action: Int): Boolean {
        if (node == null) return false
        if (node.isScrollable && node.performAction(action)) return true
        for (i in 0 until node.childCount) if (scrollFirst(node.getChild(i), action)) return true
        return false
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 40 || out.size >= 600) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) collectText(node.getChild(i), out, depth + 1)
    }

    private fun nums(s: String) = s.split(',').map { it.trim().toInt() }

    private fun err(c: WebServer.Client, m: String) = c.send(DeviceInfo.toJson(mapOf("t" to "err", "m" to m)))

    fun notifyAll(type: String, m: String) {
        val s = DeviceInfo.toJson(mapOf("t" to type, "m" to m))
        server?.clients?.forEach { it.send(s) }
    }

    private fun captureMode() = when {
        CaptureService.instance != null -> "H.264 video"
        Build.VERSION.SDK_INT >= 30 -> "JPEG (enable Screen capture for video)"
        else -> "Needs Screen capture permission"
    }

    private fun info(): String {
        val sz = DeviceInfo.screenSize(this)
        return DeviceInfo.json(
            this, mapOf(
                "clients" to clientCount,
                "svcUptime" to (SystemClock.elapsedRealtime() - startedAt) / 1000,
                "capture" to captureMode(),
                "video" to (CaptureService.instance != null),
                "encMs" to (CaptureService.instance?.encMs?.toInt() ?: 0),
                "touch" to (Build.VERSION.SDK_INT >= 26),
                "w" to sz.x, "h" to sz.y,
                "ver" to (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "" })
            )
        )
    }

    // ================= Actions =================

    private fun globalAct(c: WebServer.Client, a: String) {
        val id = when (a) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notif" -> GLOBAL_ACTION_NOTIFICATIONS
            "qs" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else -1
            "shot" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else -1
            else -> -1
        }
        if (id < 0 || !performGlobalAction(id)) err(c, "Not supported on this device: $a")
    }

    private fun gesture(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) {
        val sz = DeviceInfo.screenSize(this)
        fun fx(v: Int) = (v.coerceIn(0, 10000) * (sz.x - 1) / 10000f)
        fun fy(v: Int) = (v.coerceIn(0, 10000) * (sz.y - 1) / 10000f)
        val path = Path().apply { moveTo(fx(x1), fy(y1)); lineTo(fx(x2), fy(y2)) }
        val stroke = GestureDescription.StrokeDescription(path, 0, ms.coerceIn(1, 5000).toLong())
        enqueueRemoteGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    private fun volume(a: String) {
        val dir = when (a) {
            "up" -> AudioManager.ADJUST_RAISE
            "down" -> AudioManager.ADJUST_LOWER
            "mute" -> AudioManager.ADJUST_TOGGLE_MUTE
            else -> return
        }
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun type(c: WebServer.Client, edit: (String) -> String) {
        val n = focusedInput()
        if (n == null || !n.isEditable) return err(c, "Tap a text field on the phone first")
        val hint = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
        val now = SystemClock.uptimeMillis()
        val cur = typedText?.takeIf { now - typedAt < 1500 } ?: if (hint) "" else n.text?.toString() ?: ""
        val next = edit(cur)
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) {
            typedText = next; typedAt = now
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length)
            })
        } else err(c, "Could not type into this field")
    }

    @Suppress("DEPRECATION")
    private fun powerKey() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive) {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            when {
                Build.VERSION.SDK_INT >= 28 -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                dpm.isAdminActive(android.content.ComponentName(this, AdminReceiver::class.java)) -> dpm.lockNow()
                else -> {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                    notifyAll("err", "Enable \"Screen lock\" in the vitRemote app to turn the screen off")
                }
            }
        } else {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "vit:wake").acquire(1000)
        }
    }

    private fun imeEnter(c: WebServer.Client) {
        val n = focusedInput() ?: return err(c, "Tap a text field on the phone first")
        if (Build.VERSION.SDK_INT >= 30) n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        else err(c, "Enter key requires Android 11+")
    }

    // ================= Screen capture =================

    private fun jpegLive() = CaptureService.instance == null && liveClients().isNotEmpty()

    private fun liveClients() = server?.clients?.filter { it.liveWidth > 0 } ?: emptyList()

    fun onCaptureChanged() {
        lastLive = null
        updateCapture()
        server?.clients?.forEach { it.send(info()) }
    }

    private fun updateCapture() {
        val best = liveClients().maxByOrNull { it.liveWidth }
        val cs = CaptureService.instance
        when {
            cs != null -> cs.setStream(best?.liveWidth ?: 0, best?.kbps ?: 2000, best?.fps ?: 30)
            best == null -> {}
            else -> {
                if (!consentAsked) { consentAsked = true; askConsent() }
                if (Build.VERSION.SDK_INT >= 30) cap.post { capture() }
            }
        }
    }

    @Volatile private var consentAsked = false
    @Volatile private var lastKeyReq = 0L

    fun broadcastConfig(msg: ByteArray) {
        liveClients().forEach { it.queueVideo(msg, false, true) }
    }

    fun broadcastVideo(msg: ByteArray, key: Boolean) {
        var need = false
        liveClients().forEach { if (!it.queueVideo(msg, key, false)) need = true }
        val now = SystemClock.uptimeMillis()
        if (need && now - lastKeyReq > 500) { lastKeyReq = now; CaptureService.instance?.requestKeyFrame() }
    }

    private fun askConsent() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastConsentAsk < 15000) return
        lastConsentAsk = now
        notifyAll("ok", "Tap \"Start now\" on the phone to enable video streaming")
        main.post { startActivity(Intent(this, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    // ================= Real-time touch (Android 8+) =================

    private var gActive = false
    private var gInFlight = false
    private var gUp = false
    private var gLastX = 0f
    private var gLastY = 0f
    private var gSegAt = 0L
    private val gPending = ArrayList<Float>()
    private var gStroke: GestureDescription.StrokeDescription? = null

    private val gCallback = object : GestureResultCallback() {
        override fun onCompleted(d: GestureDescription?) {
            gInFlight = false
            if (gActive) pump() else { updatePhysicalShield(foregroundPackage); pumpRemoteGestures() }
        }
        override fun onCancelled(d: GestureDescription?) {
            gInFlight = false; gActive = false
            updatePhysicalShield(foregroundPackage)
            pumpRemoteGestures()
        }
    }

    private fun touch(kind: Int, x: Int, y: Int) = main.post {
        if (Build.VERSION.SDK_INT < 26) return@post
        val sz = DeviceInfo.screenSize(this)
        val px = x.coerceIn(0, 10000) * (sz.x - 1) / 10000f
        val py = y.coerceIn(0, 10000) * (sz.y - 1) / 10000f
        if (kind == 0) {
            gActive = true; gUp = false; gPending.clear()
            setShieldTouchable(false)
            gLastX = px; gLastY = py
            val path = Path().apply { moveTo(px, py); lineTo(px, py) }
            dispatchStroke(GestureDescription.StrokeDescription(path, 0, 1, true))
        } else {
            if (!gActive) return@post
            gPending.add(px); gPending.add(py)
            if (kind == 2) gUp = true
            if (!gInFlight) pump()
        }
    }

    private fun pump() {
        if (Build.VERSION.SDK_INT < 26 || !gActive || (gPending.isEmpty() && !gUp)) return
        val path = Path().apply { moveTo(gLastX, gLastY) }
        if (gPending.isEmpty()) path.lineTo(gLastX, gLastY)
        var i = 0
        while (i < gPending.size) { path.lineTo(gPending[i], gPending[i + 1]); i += 2 }
        if (gPending.isNotEmpty()) { gLastX = gPending[gPending.size - 2]; gLastY = gPending[gPending.size - 1] }
        gPending.clear()
        val dur = (SystemClock.uptimeMillis() - gSegAt).coerceIn(8, 200)
        val s = gStroke!!.continueStroke(path, 0, dur, !gUp)
        if (gUp) gActive = false
        dispatchStroke(s)
    }

    private fun dispatchStroke(s: GestureDescription.StrokeDescription) {
        gStroke = s
        gInFlight = true
        gSegAt = SystemClock.uptimeMillis()
        if (!dispatchGesture(GestureDescription.Builder().addStroke(s).build(), gCallback, main)) {
            gInFlight = false; gActive = false
            updatePhysicalShield(foregroundPackage)
            pumpRemoteGestures()
        }
    }

    fun broadcastLive(data: ByteArray) {
        lastLive = data
        val crc = CRC32().apply { update(data) }.value
        liveClients().forEach { if (it.lastFrameCrc != crc) { it.lastFrameCrc = crc; it.sendBin(data) } }
    }

    private fun requestFull(c: WebServer.Client) {
        if (Build.VERSION.SDK_INT >= 30) cap.post { if (c !in fullWaiters) fullWaiters.add(c); capture() }
        else err(c, "Full screenshots require Android 11+")
    }

    private fun capture() {
        if (capturing || Build.VERSION.SDK_INT < 30) return
        if (fullWaiters.isEmpty() && !jpegLive()) return
        capturing = true
        takeScreenshot(Display.DEFAULT_DISPLAY, { cap.post(it) }, object : TakeScreenshotCallback {
            override fun onSuccess(res: ScreenshotResult) {
                try { processShot(res) } catch (_: Throwable) {}
                capturing = false
                if (jpegLive() || fullWaiters.isNotEmpty()) cap.postDelayed({ capture() }, 340)
            }
            override fun onFailure(code: Int) {
                capturing = false
                if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    cap.postDelayed({ capture() }, 150)
                } else {
                    fullWaiters.forEach { err(it, "Screenshot failed (code $code), the app may block capture") }
                    fullWaiters.clear()
                    if (jpegLive()) cap.postDelayed({ capture() }, 1000)
                }
            }
        })
    }

    private fun processShot(res: ScreenshotResult) {
        val hb = res.hardwareBuffer
        val hw = Bitmap.wrapHardwareBuffer(hb, res.colorSpace)
        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
        hb.close(); hw?.recycle()
        if (bmp == null) return
        if (fullWaiters.isNotEmpty()) {
            val data = jpeg(bmp, 88, 2)
            fullWaiters.forEach { it.sendBin(data) }
            fullWaiters.clear()
        }
        val w = if (jpegLive()) liveClients().maxOf { it.liveWidth } else 0
        if (w > 0) {
            val tw = minOf(w, bmp.width)
            val scaled = if (tw == bmp.width) bmp else Bitmap.createScaledBitmap(bmp, tw, bmp.height * tw / bmp.width, true)
            broadcastLive(jpeg(scaled, 55, 1))
            if (scaled !== bmp) scaled.recycle()
        }
        bmp.recycle()
    }
}
