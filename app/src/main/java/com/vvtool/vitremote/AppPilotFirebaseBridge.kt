package com.vvtool.vitremote

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.google.firebase.FirebaseApp
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Firebase-only transport for AppPilot commands. No whitelist, no pre-execution round trip.
 * Latency work: flag caching (no per-heartbeat pref writes), throttled status writes, and a
 * stale-channel watchdog that forces a socket rebuild when delivery stalls.
 */
class AppPilotFirebaseBridge(
    private val context: Context,
    private val executeCommand: (String, String, (Boolean, String) -> Unit) -> Unit
) {
    companion object {
        const val DATABASE_URL = "https://waw24444-80291-default-rtdb.firebaseio.com/"
        private const val HEARTBEAT_MS = 4_000L
        private const val RETENTION = 2000
        private const val LONG_EXPIRY_MS = 24L * 60L * 60L * 1000L
        private const val SHORT_EXPIRY_MS = 10L * 60L * 1000L
        private const val STALE_MS = 40_000L
        private val SHORT_LIVED = setOf("TAP", "SWIPE", "LONG_PRESS", "A11Y_TAP", "A11Y_LONG_PRESS", "A11Y_SCROLL", "A11Y_TREE")
    }

    private val main = Handler(Looper.getMainLooper())
    private val databaseRoot: DatabaseReference by lazy { FirebaseDatabase.getInstance(DATABASE_URL).reference }
    private val root: DatabaseReference by lazy { databaseRoot.child("apppilot") }
    private val id: String by lazy {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() } ?: "android-id-unavailable"
        UUID.nameUUIDFromBytes((androidId + "|" + context.packageName).toByteArray(Charsets.UTF_8)).toString()
    }
    private val deviceRef by lazy { root.child("devices").child(id) }
    private val commandRef by lazy { root.child("commands").child(id) }
    private val resultRef by lazy { root.child("results").child(id) }

    private var started = false
    @Volatile private var firebaseConnected = false
    @Volatile private var presenceReady = false
    @Volatile private var lastActivity = System.currentTimeMillis()
    @Volatile private var reconnecting = false
    private var commandListener: ChildEventListener? = null
    private var targetListener: ValueEventListener? = null
    private var websiteListener: ValueEventListener? = null
    private var connectionListener: ValueEventListener? = null
    private var feature4Listener: ValueEventListener? = null
    private var featureFlagsListener: ValueEventListener? = null
    private var kioskListener: ValueEventListener? = null
    private var disclosureListener: ValueEventListener? = null
    private var feature1KeywordsListener: ValueEventListener? = null
    private var feature1KeywordToggleListener: ValueEventListener? = null
    private var configurationListener: ValueEventListener? = null
    private val appliedConfigPrefs by lazy { context.getSharedPreferences("apppilot_config_revisions", Context.MODE_PRIVATE) }
    private val commandPrefs by lazy { context.getSharedPreferences("apppilot_command_dedupe", Context.MODE_PRIVATE) }
    private val handled: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val flagCache = HashMap<String, Boolean>()
    private var lastStatus = ""
    private var lastStatusAt = 0L

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!started) return
            if (firebaseConnected && presenceReady) {
                deviceRef.updateChildren(mapOf(
                    "online" to true,
                    "status" to "ONLINE · Firebase heartbeat acknowledged",
                    "lastSeen" to ServerValue.TIMESTAMP,
                    "accessibilityEnabled" to (RemoteService.instance != null),
                    "appVersion" to (try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" } catch (_: Exception) { "" })
                )).addOnCompleteListener { task ->
                    if (task.isSuccessful) lastActivity = System.currentTimeMillis()
                }
            } else if (System.currentTimeMillis() - lastActivity > STALE_MS) {
                forceReconnect()
            }
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        try {
            FirebaseApp.initializeApp(context)
            publishDevice()
            listenTargets()
            listenWebsites()
            listenFeature4()
            listenFeatureFlags()
            listenKiosk()
            listenAccessibilityDisclosure()
            listenFeature1Keywords()
            listenFeature1KeywordToggle()
            listenVersionedConfiguration()
            listenCommands()
            listenConnection()
            main.removeCallbacks(heartbeat)
            main.post(heartbeat)
        } catch (e: Exception) {
            started = false
            throw e
        }
    }

    /** Rebuild the socket without touching listeners; dedupe absorbs the replay. */
    private fun forceReconnect() {
        if (!started || reconnecting) return
        reconnecting = true
        lastActivity = System.currentTimeMillis()
        try { FirebaseDatabase.getInstance(DATABASE_URL).goOffline() } catch (_: Exception) {}
        main.postDelayed({
            reconnecting = false
            if (!started) return@postDelayed
            try { FirebaseDatabase.getInstance(DATABASE_URL).goOnline() } catch (_: Exception) {}
            lastActivity = System.currentTimeMillis()
        }, 1200)
    }

    fun setPhysicalBlockEnabled(enabled: Boolean) {
        if (started && firebaseConnected) deviceRef.child("feature4Enabled").setValue(enabled)
    }

    fun reportPhysicalBlockStatus(status: String) {
        if (started && firebaseConnected) deviceRef.child("feature4Status").setValue(status)
    }

    fun reportFeature1KeywordProtection(status: String) {
        if (started && firebaseConnected) deviceRef.updateChildren(mapOf("feature1ProtectionStatus" to status, "feature1ProtectionUpdatedAt" to ServerValue.TIMESTAMP))
    }

    fun reportLauncherIconStatus(status: String) {
        if (started && firebaseConnected) deviceRef.updateChildren(mapOf("launcherIconStatus" to status, "launcherIconUpdatedAt" to ServerValue.TIMESTAMP))
    }

    fun reportKioskStatus(enabled: Boolean, status: String) {
        if (started && firebaseConnected) deviceRef.updateChildren(mapOf("kioskEnabled" to enabled, "kioskStatus" to status, "kioskUpdatedAt" to ServerValue.TIMESTAMP))
    }

    fun reportFeature8Snapshot(packageName: String, labels: List<String>) {
        if (!started || !firebaseConnected || labels.isEmpty()) return
        val ref = root.child("feature8Data").child(id)
        ref.push().setValue(mapOf(
            "packageName" to packageName,
            "labels" to labels.take(500),
            "capturedAt" to ServerValue.TIMESTAMP
        )).addOnSuccessListener { pruneHistory(ref, "capturedAt") }
    }

    fun reportFeature9Event(packageName: String, eventType: String, className: String, label: String = "") {
        if (!started || !firebaseConnected) return
        val ref = root.child("feature9Events").child(id)
        ref.push().setValue(mapOf(
            "packageName" to packageName,
            "eventType" to eventType,
            "className" to className.take(160),
            "label" to label.take(200),
            "occurredAt" to ServerValue.TIMESTAMP
        )).addOnSuccessListener { pruneHistory(ref, "occurredAt") }
    }

    private fun pruneHistory(ref: DatabaseReference, timestampKey: String) {
        ref.get().addOnSuccessListener { snapshot ->
            if (snapshot.childrenCount <= RETENTION) return@addOnSuccessListener
            ref.orderByChild(timestampKey).limitToLast(RETENTION).get().addOnSuccessListener { retained ->
                val keep = retained.children.mapNotNull { it.key }.toSet()
                snapshot.children.forEach { child ->
                    val key = child.key ?: return@forEach
                    if (key !in keep) ref.child(key).removeValue()
                }
            }
        }
    }

    fun syncTargetsFromPhone() {
        if (!started || !firebaseConnected) return
        deviceRef.child("targets").setValue(mapOf(
            "feature1" to AppPilotPrefs.detectionTarget(context),
            "feature2" to AppPilotPrefs.automationTarget(context),
            "feature3" to AppPilotPrefs.remoteTarget(context),
            "feature4" to AppPilotPrefs.physicalBlockTarget(context),
            "feature5" to AppPilotPrefs.formTarget(context),
            "kiosk" to AppPilotPrefs.kioskTarget(context),
            "feature6" to AppPilotPrefs.accessibilityTarget(context),
            "feature8" to AppPilotPrefs.feature8Target(context),
            "feature9" to AppPilotPrefs.feature9Target(context)
        ))
    }

    fun stop() {
        if (!started) return
        started = false
        main.removeCallbacks(heartbeat)
        commandListener?.let { commandRef.removeEventListener(it) }
        targetListener?.let { deviceRef.child("targets").removeEventListener(it) }
        websiteListener?.let { deviceRef.child("websites").removeEventListener(it) }
        feature4Listener?.let { deviceRef.child("feature4Enabled").removeEventListener(it) }
        featureFlagsListener?.let { deviceRef.removeEventListener(it) }
        kioskListener?.let { deviceRef.child("kioskEnabled").removeEventListener(it) }
        disclosureListener?.let { root.child("config/accessibilityDisclosure").removeEventListener(it) }
        feature1KeywordsListener?.let { deviceRef.child("feature1ProtectedKeywords").removeEventListener(it) }
        feature1KeywordToggleListener?.let { deviceRef.child("feature1KeywordProtection").removeEventListener(it) }
        configurationListener?.let { root.child("configurations").child(id).removeEventListener(it) }
        connectionListener?.let { databaseRoot.child(".info/connected").removeEventListener(it) }
        if (firebaseConnected) deviceRef.updateChildren(mapOf("online" to false, "lastSeen" to ServerValue.TIMESTAMP, "status" to "OFFLINE · App stopped"))
        commandListener = null; targetListener = null; websiteListener = null; feature4Listener = null
        featureFlagsListener = null; kioskListener = null; disclosureListener = null
        feature1KeywordsListener = null; feature1KeywordToggleListener = null
        configurationListener = null; connectionListener = null
    }

    private fun publishDevice() {
        val installed = queryInstalledApps()
        val targets = mapOf(
            "feature1" to AppPilotPrefs.detectionTarget(context),
            "feature2" to AppPilotPrefs.automationTarget(context),
            "feature3" to AppPilotPrefs.remoteTarget(context),
            "feature4" to AppPilotPrefs.physicalBlockTarget(context),
            "feature5" to AppPilotPrefs.formTarget(context),
            "kiosk" to AppPilotPrefs.kioskTarget(context),
            "feature6" to AppPilotPrefs.accessibilityTarget(context)
        )
        deviceRef.updateChildren(mapOf(
            "deviceId" to id,
            "hardwareId" to id,
            "deviceName" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "androidVersion" to Build.VERSION.RELEASE,
            "packageName" to context.packageName,
            "accessibilityEnabled" to (RemoteService.instance != null)
        ))
        deviceRef.child("targets").get().addOnSuccessListener { existing ->
            if (!existing.exists()) deviceRef.child("targets").setValue(targets)
            else {
                if (!existing.child("feature4").exists()) deviceRef.child("targets/feature4").setValue(targets["feature4"])
                if (!existing.child("feature5").exists()) deviceRef.child("targets/feature5").setValue(targets["feature5"])
                if (!existing.child("kiosk").exists()) deviceRef.child("targets/kiosk").setValue(targets["kiosk"])
            }
        }
        deviceRef.child("feature4Enabled").get().addOnSuccessListener { existing ->
            if (!existing.exists()) deviceRef.child("feature4Enabled").setValue(false)
        }
        val defaults = mapOf("feature1Enabled" to true, "feature2Enabled" to true, "feature3Enabled" to true, "feature5Enabled" to false)
        defaults.forEach { (key, value) -> deviceRef.child(key).get().addOnSuccessListener { if (!it.exists()) deviceRef.child(key).setValue(value) } }
        deviceRef.child("installedApps").setValue(installed)
    }

    @Suppress("DEPRECATION")
    private fun queryInstalledApps(): List<Map<String, String>> {
        return context.packageManager.getInstalledApplications(0)
            .mapNotNull { info ->
                val pkg = info.packageName
                val label = try { info.loadLabel(context.packageManager).toString() } catch (_: Exception) { pkg }
                val launchable = try { context.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }
                mapOf("packageName" to pkg, "label" to label, "launchable" to launchable.toString())
            }
            .distinctBy { it["packageName"] }
            .sortedBy { it["label"]?.lowercase().orEmpty() }
    }

    private fun listenTargets() {
        targetListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                snapshot.child("feature1").getValue(String::class.java)?.let { AppPilotPrefs.setDetectionTarget(context, it) }
                snapshot.child("feature2").getValue(String::class.java)?.let { AppPilotPrefs.setAutomationTarget(context, it) }
                snapshot.child("feature3").getValue(String::class.java)?.let { AppPilotPrefs.setRemoteTarget(context, it) }
                snapshot.child("feature4").getValue(String::class.java)?.let { AppPilotPrefs.setPhysicalBlockTarget(context, it); RemoteService.instance?.refreshPhysicalBlock() }
                snapshot.child("feature5").getValue(String::class.java)?.let { AppPilotPrefs.setFormTarget(context, it) }
                snapshot.child("kiosk").getValue(String::class.java)?.let { AppPilotPrefs.setKioskTarget(context, it); RemoteService.instance?.refreshKioskTarget() }
                snapshot.child("feature6").getValue(String::class.java)?.let { AppPilotPrefs.setAccessibilityTarget(context, it) }
                snapshot.child("feature8").getValue(String::class.java)?.let { AppPilotPrefs.setFeature8Target(context, it) }
                snapshot.child("feature9").getValue(String::class.java)?.let { AppPilotPrefs.setFeature9Target(context, it) }
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Target sync error: ${error.message}") }
        }
        deviceRef.child("targets").addValueEventListener(targetListener!!)
    }

    private fun listenWebsites() {
        websiteListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                for (entry in snapshot.children) {
                    val pkg = (entry.key ?: continue).replace(",", ".")
                    val url = entry.getValue(String::class.java)?.trim().orEmpty()
                    if (url.startsWith("https://") || url.startsWith("http://")) AppPilotPrefs.setWebsiteOverride(context, pkg, url)
                    else AppPilotPrefs.clearWebsiteOverride(context, pkg)
                }
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Website sync error: ${error.message}") }
        }
        deviceRef.child("websites").addValueEventListener(websiteListener!!)
    }

    /** Cached so the 4 s heartbeat no longer triggers seven pref writes per tick. */
    private fun applyFlag(key: String, value: Boolean) {
        if (flagCache[key] == value) return
        flagCache[key] = value
        val number = key.removePrefix("feature").removeSuffix("Enabled").toIntOrNull() ?: return
        AppPilotPrefs.setFeatureEnabled(context, number, value)
    }

    private fun listenFeatureFlags() {
        featureFlagsListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                applyFlag("feature1Enabled", snapshot.child("feature1Enabled").getValue(Boolean::class.java) ?: true)
                applyFlag("feature2Enabled", snapshot.child("feature2Enabled").getValue(Boolean::class.java) ?: true)
                applyFlag("feature3Enabled", snapshot.child("feature3Enabled").getValue(Boolean::class.java) ?: true)
                applyFlag("feature5Enabled", snapshot.child("feature5Enabled").getValue(Boolean::class.java) ?: false)
                applyFlag("feature6Enabled", snapshot.child("feature6Enabled").getValue(Boolean::class.java) ?: false)
                applyFlag("feature8Enabled", snapshot.child("feature8Enabled").getValue(Boolean::class.java) ?: false)
                applyFlag("feature9Enabled", snapshot.child("feature9Enabled").getValue(Boolean::class.java) ?: false)
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Feature switch sync error: ${error.message}") }
        }
        deviceRef.addValueEventListener(featureFlagsListener!!)
    }

    private fun listenAccessibilityDisclosure() {
        val disclosureRef = root.child("config/accessibilityDisclosure")
        disclosureListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val text = snapshot.getValue(String::class.java)?.trim().orEmpty()
                if (text.isNotBlank()) AppPilotPrefs.setAccessibilityDisclosure(context, text)
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Disclosure sync error: ${error.message}") }
        }
        disclosureRef.addValueEventListener(disclosureListener!!)
    }

    private fun listenFeature1Keywords() {
        feature1KeywordsListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val values = snapshot.children.mapNotNull { it.getValue(String::class.java) }
                    .ifEmpty { snapshot.getValue(String::class.java)?.split(',', '\n') ?: emptyList() }
                AppPilotPrefs.setFeature1ProtectedKeywords(context, values)
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Keyword sync error: ${error.message}") }
        }
        deviceRef.child("feature1ProtectedKeywords").addValueEventListener(feature1KeywordsListener!!)
    }

    private fun listenFeature1KeywordToggle() {
        feature1KeywordToggleListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                AppPilotPrefs.setFeature1KeywordProtectionEnabled(context, snapshot.getValue(Boolean::class.java) == true)
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Keyword switch error: ${error.message}") }
        }
        deviceRef.child("feature1KeywordProtection").addValueEventListener(feature1KeywordToggleListener!!)
    }

    private fun listenKiosk() {
        kioskListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val desired = snapshot.getValue(Boolean::class.java) ?: false
                AppPilotPrefs.setKioskProtectionEnabled(context, desired)
                RemoteService.instance?.applyKioskMode(desired)
                if (RemoteService.instance == null) reportKioskStatus(desired, if (desired) "Kiosk saved; waiting for Accessibility Service" else "Kiosk OFF")
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Kiosk switch error: ${error.message}") }
        }
        deviceRef.child("kioskEnabled").addValueEventListener(kioskListener!!)
    }

    private fun listenFeature4() {
        feature4Listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val enabled = snapshot.getValue(Boolean::class.java) == true
                if (enabled && AppPilotPrefs.physicalBlockRecoveryOverride(context)) return
                if (!enabled) AppPilotPrefs.clearPhysicalBlockRecoveryOverride(context)
                AppPilotPrefs.setPhysicalBlockEnabled(context, enabled)
                RemoteService.instance?.refreshPhysicalBlock()
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Feature 4 sync error: ${error.message}") }
        }
        deviceRef.child("feature4Enabled").addValueEventListener(feature4Listener!!)
    }

    private fun listenVersionedConfiguration() {
        val ref = root.child("configurations").child(id)
        configurationListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val revision = snapshot.child("revision").getValue(Long::class.java) ?: return
                val applied = appliedConfigPrefs.getLong("revision", 0L)
                if (revision <= applied) {
                    Feature7TaskEngine.update(context, snapshot.child("feature7Tasks"))
                    return
                }
                val targets = snapshot.child("targets")
                targets.child("feature1").getValue(String::class.java)?.let { AppPilotPrefs.setDetectionTarget(context, it) }
                targets.child("feature2").getValue(String::class.java)?.let { AppPilotPrefs.setAutomationTarget(context, it) }
                targets.child("feature3").getValue(String::class.java)?.let { AppPilotPrefs.setRemoteTarget(context, it) }
                targets.child("feature4").getValue(String::class.java)?.let { AppPilotPrefs.setPhysicalBlockTarget(context, it) }
                targets.child("feature5").getValue(String::class.java)?.let { AppPilotPrefs.setFormTarget(context, it) }
                targets.child("feature6").getValue(String::class.java)?.let { AppPilotPrefs.setAccessibilityTarget(context, it) }
                targets.child("feature8").getValue(String::class.java)?.let { AppPilotPrefs.setFeature8Target(context, it) }
                targets.child("feature9").getValue(String::class.java)?.let { AppPilotPrefs.setFeature9Target(context, it) }
                targets.child("kiosk").getValue(String::class.java)?.let { AppPilotPrefs.setKioskTarget(context, it) }
                snapshot.child("featureFlags").children.forEach { child ->
                    val key = child.key ?: return@forEach
                    child.getValue(Boolean::class.java)?.let { applyFlag(key, it) }
                }
                snapshot.child("websites").children.forEach { child ->
                    val pkg = (child.key ?: return@forEach).replace(",", ".")
                    val url = child.getValue(String::class.java)?.trim().orEmpty()
                    if (url.startsWith("https://") || url.startsWith("http://")) AppPilotPrefs.setWebsiteOverride(context, pkg, url) else AppPilotPrefs.clearWebsiteOverride(context, pkg)
                }
                Feature7TaskEngine.update(context, snapshot.child("feature7Tasks"))
                val persisted = appliedConfigPrefs.edit().putLong("revision", revision).commit()
                if (!persisted) {
                    ref.child("acknowledgements/device").updateChildren(mapOf("state" to "FAILED", "error" to "Could not persist revision", "updatedAt" to ServerValue.TIMESTAMP))
                    return
                }
                ref.child("acknowledgements/device").updateChildren(mapOf("appliedRevision" to revision, "state" to "APPLIED", "updatedAt" to ServerValue.TIMESTAMP, "deviceId" to id))
                RemoteService.instance?.refreshPhysicalBlock()
                RemoteService.instance?.refreshKioskTarget()
            }
            override fun onCancelled(error: DatabaseError) {
                ref.child("acknowledgements/device").updateChildren(mapOf("state" to "FAILED", "error" to error.message, "updatedAt" to ServerValue.TIMESTAMP))
            }
        }
        ref.addValueEventListener(configurationListener!!)
    }

    private fun listenCommands() {
        commandListener = object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) = receiveCommand(snapshot)
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) = Unit
            override fun onChildRemoved(snapshot: DataSnapshot) = Unit
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) = Unit
            override fun onCancelled(error: DatabaseError) { setStatus("Command listener error: ${error.message}") }
        }
        commandRef.addChildEventListener(commandListener!!)
    }

    private fun receiveCommand(snapshot: DataSnapshot) {
        lastActivity = System.currentTimeMillis()
        val commandId = snapshot.key ?: return
        val state = snapshot.child("state").getValue(String::class.java)?.uppercase().orEmpty()
        if (state in setOf("SUCCESS", "FAILED", "EXPIRED", "CANCELLED")) return
        if (handled.contains(commandId)) return
        if (commandPrefs.getBoolean(commandId, false)) { handled.add(commandId); replayResult(commandId); return }
        val command = snapshot.child("command").getValue(String::class.java)?.trim()?.uppercase().orEmpty()
        val argument = snapshot.child("argument").getValue(String::class.java).orEmpty()
        if (command.isBlank()) { handled.add(commandId); finishCommand(commandId, false, "Empty command"); return }
        commandRef.child(commandId).updateChildren(mapOf("state" to "RECEIVED", "receivedAt" to ServerValue.TIMESTAMP))
        val created = snapshot.child("createdAt").getValue(Long::class.java) ?: 0L
        val fallback = created.takeIf { it > 0 }?.plus(if (command in SHORT_LIVED) SHORT_EXPIRY_MS else LONG_EXPIRY_MS)
        val expiry = snapshot.child("expiresAt").getValue(Long::class.java) ?: fallback
        if (expiry != null && System.currentTimeMillis() > expiry) { handled.add(commandId); finishCommand(commandId, false, "Command expired before delivery"); return }
        if (command == "APP_LIST_REFRESH") {
            handled.add(commandId)
            deviceRef.child("installedApps").setValue(queryInstalledApps()).addOnCompleteListener { task ->
                finishCommand(commandId, task.isSuccessful, if (task.isSuccessful) "Installed app inventory refreshed" else "Inventory refresh failed: ${task.exception?.message}")
            }
            return
        }
        handled.add(commandId)
        commandPrefs.edit().putBoolean(commandId, true).apply()
        commandRef.child(commandId).updateChildren(mapOf("state" to "RUNNING", "startedAt" to ServerValue.TIMESTAMP))
        main.post {
            try { executeCommand(command, argument) { ok, message -> finishCommand(commandId, ok, message) } }
            catch (e: Exception) { finishCommand(commandId, false, "Executor crashed: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun replayResult(commandId: String) {
        resultRef.child(commandId).get().addOnSuccessListener { previous ->
            if (!previous.exists()) return@addOnSuccessListener
            val priorOk = previous.child("ok").getValue(Boolean::class.java) == true
            val priorMessage = previous.child("message").getValue(String::class.java).orEmpty()
            commandRef.child(commandId).updateChildren(mapOf("state" to if (priorOk) "SUCCESS" else "FAILED", "deduplicated" to true, "result" to priorMessage))
        }
    }

    private fun finishCommand(commandId: String, ok: Boolean, message: String) {
        val state = if (ok) "SUCCESS" else "FAILED"
        resultRef.child(commandId).setValue(mapOf("commandId" to commandId, "ok" to ok, "state" to state, "message" to message, "completedAt" to ServerValue.TIMESTAMP))
        commandRef.child(commandId).updateChildren(mapOf("state" to state, "result" to message, "completedAt" to ServerValue.TIMESTAMP))
        setStatus(if (ok) "Last command succeeded" else "Last command failed: $message")
    }

    private fun listenConnection() {
        connectionListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val connected = snapshot.getValue(Boolean::class.java) == true
                firebaseConnected = connected
                presenceReady = false
                if (!connected) return
                lastActivity = System.currentTimeMillis()
                deviceRef.onDisconnect().updateChildren(mapOf(
                    "online" to false,
                    "status" to "OFFLINE · Firebase connection lost",
                    "disconnectedAt" to ServerValue.TIMESTAMP
                )).addOnCompleteListener { task ->
                    if (task.isSuccessful && started && firebaseConnected) {
                        presenceReady = true
                        deviceRef.updateChildren(mapOf(
                            "online" to true,
                            "status" to "ONLINE · Firebase connected",
                            "lastSeen" to ServerValue.TIMESTAMP,
                            "connectedAt" to ServerValue.TIMESTAMP
                        )).addOnCompleteListener { write ->
                            if (write.isSuccessful) lastActivity = System.currentTimeMillis()
                        }
                    }
                }
            }
            override fun onCancelled(error: DatabaseError) { firebaseConnected = false; presenceReady = false }
        }
        databaseRoot.child(".info/connected").addValueEventListener(connectionListener!!)
    }

    /** Throttled: at most one status write per 2 s, and only when the text changes. */
    private fun setStatus(message: String) {
        if (!started || !firebaseConnected) return
        val now = System.currentTimeMillis()
        if (message == lastStatus && now - lastStatusAt < 5000) return
        if (now - lastStatusAt < 2000) return
        lastStatus = message
        lastStatusAt = now
        deviceRef.child("status").setValue(message)
    }
}

/**
 * Foreground anchor for the Firebase channel. Accessibility services keep the process
 * bound but Doze still suspends the socket; a foreground service plus the battery
 * whitelist keeps command delivery in the sub-second range.
 */
class AppPilotBridgeService : android.app.Service() {
    companion object {
        @Volatile private var running = false
        fun start(context: Context) {
            if (running) return
            val intent = Intent(context, AppPilotBridgeService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (_: Exception) {}
        }
        fun stop(context: Context) {
            try { context.stopService(Intent(context, AppPilotBridgeService::class.java)) } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel("bridge", "Command channel", android.app.NotificationManager.IMPORTANCE_MIN))
        val pi = android.app.PendingIntent.getActivity(
            this, 91, Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, "bridge") else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        val n = builder.setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Kita connected")
            .setContentText("Remote command channel active")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(91, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else if (Build.VERSION.SDK_INT >= 29) startForeground(91, n)
        else startForeground(91, n)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}