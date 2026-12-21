package com.vvtool.vitremote

import android.content.Context
import android.content.Intent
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
import com.google.firebase.database.MutableData
import com.google.firebase.database.Transaction
import com.google.firebase.database.ValueEventListener
import java.util.UUID

/**
 * Firebase-only transport for AppPilot's cloud configuration and commands.
 * The original vitRemote local HTTPS/PIN server is not modified by this class.
 * This intentionally uses no Firebase Authentication; database rules must therefore
 * be configured with care (see admin/README.md).
 */
class AppPilotFirebaseBridge(
    private val context: Context,
    private val executeCommand: (String, String, (Boolean, String) -> Unit) -> Unit
) {
    companion object {
        const val DATABASE_URL = "https://waw24444-80291-default-rtdb.firebaseio.com/"
    }

    private val main = Handler(Looper.getMainLooper())
    private val databaseRoot: DatabaseReference by lazy { FirebaseDatabase.getInstance(DATABASE_URL).reference }
    private val root: DatabaseReference by lazy { databaseRoot.child("apppilot") }
    // Stable per Android device + app signing identity. A random ID generated on every
    // reinstall left stale duplicate OFFLINE records in the Admin device list.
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
    private var commandListener: ChildEventListener? = null
    private var targetListener: ValueEventListener? = null
    private var websiteListener: ValueEventListener? = null
    private var connectionListener: ValueEventListener? = null
    private var feature4Listener: ValueEventListener? = null
    private var featureFlagsListener: ValueEventListener? = null
    private var kioskListener: ValueEventListener? = null
    private var disclosureListener: ValueEventListener? = null
    private var feature1KeywordsListener: ValueEventListener? = null
    private var configurationListener: ValueEventListener? = null
    private val appliedConfigPrefs by lazy { context.getSharedPreferences("apppilot_config_revisions", Context.MODE_PRIVATE) }
    private val commandPrefs by lazy { context.getSharedPreferences("apppilot_command_dedupe", Context.MODE_PRIVATE) }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!started) return
            // Never queue an ONLINE heartbeat while Firebase is disconnected.
            // Firebase's onDisconnect handler owns the server-side OFFLINE transition.
            if (firebaseConnected && presenceReady) {
                deviceRef.updateChildren(mapOf(
                    "online" to true,
                    "status" to "ONLINE · Firebase heartbeat acknowledged",
                    "lastSeen" to ServerValue.TIMESTAMP,
                    "accessibilityEnabled" to (RemoteService.instance != null),
                    "appVersion" to (try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" } catch (_: Exception) { "" })
                )).addOnCompleteListener { task ->
                    if (!task.isSuccessful && started) {
                        // Do not enqueue a client-side OFFLINE write: if connectivity returns,
                        // that stale write could race a fresh ONLINE presence update.
                        // Keep the SDK connection state intact; retry on the next heartbeat.
                        // Admin derives RECONNECTING/OFFLINE from the age of lastSeen.
                        setStatus("Firebase heartbeat write failed: ${task.exception?.message ?: "unknown error"}")
                    }
                }
            }
            main.postDelayed(this, 20_000)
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

    /** Upload only explicitly enabled, non-sensitive accessibility summaries. */
    fun reportFeature8Snapshot(packageName: String, labels: List<String>) {
        if (!started || !firebaseConnected || labels.isEmpty()) return
        val ref = root.child("feature8Data").child(id)
        ref.push().setValue(mapOf(
            "packageName" to packageName, "labels" to labels.take(40),
            "capturedAt" to ServerValue.TIMESTAMP, "privacy" to "non-editable accessible labels only"
        )).addOnSuccessListener { pruneHistory(ref, "capturedAt") }
    }

    /** Event metadata only: never include typed text, node text, or field values. */
    fun reportFeature9Event(packageName: String, eventType: String, className: String) {
        if (!started || !firebaseConnected) return
        val ref = root.child("feature9Events").child(id)
        ref.push().setValue(mapOf(
            "packageName" to packageName, "eventType" to eventType,
            "className" to className.take(120), "occurredAt" to ServerValue.TIMESTAMP
        )).addOnSuccessListener { pruneHistory(ref, "occurredAt") }
    }

    /** Keep cloud telemetry bounded: retain at most the newest 250 records per feature. */
    private fun pruneHistory(ref: DatabaseReference, timestampKey: String) {
        ref.get().addOnSuccessListener { snapshot ->
            if (snapshot.childrenCount <= 250) return@addOnSuccessListener
            val ordered = ref.orderByChild(timestampKey).limitToLast(250)
            ordered.get().addOnSuccessListener { retained ->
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
        configurationListener?.let { root.child("configurations").child(id).removeEventListener(it) }
        connectionListener?.let { databaseRoot.child(".info/connected").removeEventListener(it) }
        if (firebaseConnected) deviceRef.updateChildren(mapOf("online" to false, "lastSeen" to ServerValue.TIMESTAMP, "status" to "OFFLINE · App stopped"))
        commandListener = null
        targetListener = null
        websiteListener = null
        feature4Listener = null
        featureFlagsListener = null
        kioskListener = null
        disclosureListener = null
        feature1KeywordsListener = null
        configurationListener = null
        connectionListener = null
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
                mapOf("packageName" to pkg, "label" to label)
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

    private fun listenFeatureFlags() {
        featureFlagsListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                AppPilotPrefs.setFeatureEnabled(context, 1, snapshot.child("feature1Enabled").getValue(Boolean::class.java) ?: true)
                AppPilotPrefs.setFeatureEnabled(context, 2, snapshot.child("feature2Enabled").getValue(Boolean::class.java) ?: true)
                AppPilotPrefs.setFeatureEnabled(context, 3, snapshot.child("feature3Enabled").getValue(Boolean::class.java) ?: true)
                AppPilotPrefs.setFeatureEnabled(context, 5, snapshot.child("feature5Enabled").getValue(Boolean::class.java) ?: false)
                AppPilotPrefs.setFeatureEnabled(context, 6, snapshot.child("feature6Enabled").getValue(Boolean::class.java) ?: false)
                AppPilotPrefs.setFeatureEnabled(context, 8, snapshot.child("feature8Enabled").getValue(Boolean::class.java) ?: false)
                AppPilotPrefs.setFeatureEnabled(context, 9, snapshot.child("feature9Enabled").getValue(Boolean::class.java) ?: false)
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
            override fun onCancelled(error: DatabaseError) { setStatus("Accessibility disclosure sync error: ${error.message}") }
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
            override fun onCancelled(error: DatabaseError) { setStatus("Feature 1 keyword sync error: ${error.message}") }
        }
        deviceRef.child("feature1ProtectedKeywords").addValueEventListener(feature1KeywordsListener!!)
    }

    private fun listenKiosk() {
        kioskListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val desired = snapshot.getValue(Boolean::class.java) ?: false
                AppPilotPrefs.setKioskProtectionEnabled(context, desired)
                RemoteService.instance?.applyKioskMode(desired)
                if (RemoteService.instance == null) {
                    reportKioskStatus(desired, if (desired) "Kiosk saved; waiting for Accessibility Service to enforce selected app" else "Kiosk OFF")
                }
            }
            override fun onCancelled(error: DatabaseError) { setStatus("Kiosk switch sync error: ${error.message}") }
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
            override fun onCancelled(error: DatabaseError) { setStatus("Feature 4 control sync error: ${error.message}") }
        }
        deviceRef.child("feature4Enabled").addValueEventListener(feature4Listener!!)
    }


    /** Applies only monotonically newer Admin configuration revisions. */
    private fun listenVersionedConfiguration() {
        val ref = root.child("configurations").child(id)
        configurationListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val revision = snapshot.child("revision").getValue(Long::class.java) ?: return
                val applied = appliedConfigPrefs.getLong("revision", 0L)
                if (revision <= applied) {
                    // Feature 7 tasks are held in memory by the task engine. Restore them
                    // from the current Firebase snapshot after every service/process restart,
                    // even when the overall configuration revision was already applied.
                    Feature7TaskEngine.update(context, snapshot.child("feature7Tasks"))
                    ref.child("acknowledgements/device").updateChildren(mapOf("appliedRevision" to applied, "state" to "APPLIED", "updatedAt" to ServerValue.TIMESTAMP))
                    return
                }
                val targets = snapshot.child("targets")
                targets.child("feature1").getValue(String::class.java)?.let { AppPilotPrefs.setDetectionTarget(context, it) }
                targets.child("feature2").getValue(String::class.java)?.let { AppPilotPrefs.setAutomationTarget(context, it) }
                targets.child("feature3").getValue(String::class.java)?.let { AppPilotPrefs.setRemoteTarget(context, it) }
                targets.child("feature4").getValue(String::class.java)?.let { AppPilotPrefs.setPhysicalBlockTarget(context, it) }
                targets.child("feature5").getValue(String::class.java)?.let { AppPilotPrefs.setFormTarget(context, it) }
                targets.child("feature6").getValue(String::class.java)?.let { AppPilotPrefs.setAccessibilityTarget(context, it) }
                targets.child("kiosk").getValue(String::class.java)?.let { AppPilotPrefs.setKioskTarget(context, it) }
                snapshot.child("featureFlags").children.forEach { child ->
                    val number = child.key?.removePrefix("feature")?.removeSuffix("Enabled")?.toIntOrNull() ?: return@forEach
                    child.getValue(Boolean::class.java)?.let { AppPilotPrefs.setFeatureEnabled(context, number, it) }
                }
                snapshot.child("websites").children.forEach { child ->
                    val pkg = (child.key ?: return@forEach).replace(",", ".")
                    val url = child.getValue(String::class.java)?.trim().orEmpty()
                    if (url.startsWith("https://") || url.startsWith("http://")) AppPilotPrefs.setWebsiteOverride(context, pkg, url) else AppPilotPrefs.clearWebsiteOverride(context, pkg)
                }
                Feature7TaskEngine.update(context, snapshot.child("feature7Tasks"))
                // Persist the revision synchronously before acknowledging it to Admin.
                // Otherwise a process death between apply() and disk flush could cause
                // the same configuration to be re-applied after an incorrect ACK.
                val persisted = appliedConfigPrefs.edit().putLong("revision", revision).commit()
                if (!persisted) {
                    ref.child("acknowledgements/device").updateChildren(mapOf("state" to "FAILED", "error" to "Could not persist applied configuration revision", "updatedAt" to ServerValue.TIMESTAMP))
                    setStatus("Configuration revision $revision applied in memory but could not be persisted; acknowledgement withheld")
                    return
                }
                ref.child("acknowledgements/device").updateChildren(mapOf("appliedRevision" to revision, "state" to "APPLIED", "updatedAt" to ServerValue.TIMESTAMP, "deviceId" to id))
                RemoteService.instance?.refreshPhysicalBlock()
                RemoteService.instance?.refreshKioskTarget()
                setStatus("Configuration revision $revision applied")
            }
            override fun onCancelled(error: DatabaseError) {
                ref.child("acknowledgements/device").updateChildren(mapOf("state" to "FAILED", "error" to error.message, "updatedAt" to ServerValue.TIMESTAMP))
                setStatus("Configuration sync error: ${error.message}")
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
        val commandId = snapshot.key ?: return
        val state = snapshot.child("state").getValue(String::class.java)?.uppercase().orEmpty()
        // ChildEventListener replays existing children when the Firebase listener is
        // attached or reconnects. Ignore every historical/in-flight record immediately;
        // only newly queued work is eligible for the atomic claim below. This avoids
        // repeated parsing and transaction attempts for the device's entire command log.
        if (state !in setOf("PENDING", "QUEUED")) return
        if (commandPrefs.getBoolean(commandId, false)) {
            // The local marker means execution began/completed before a durable cloud result
            // was confirmed. Never fabricate SUCCESS; require operator review rather than
            // silently repeating a potentially non-idempotent action.
            finishCommand(commandId, false, "Previous execution outcome is unknown; duplicate suppressed for safety")
            return
        }
        val command = snapshot.child("command").getValue(String::class.java)?.trim()?.uppercase().orEmpty()
        val argument = snapshot.child("argument").getValue(String::class.java).orEmpty()
        if (command !in setOf("OPEN", "OPEN_APP", "CLOSE", "FIND", "TAP", "SCROLL", "WAIT", "SCRAPE", "TYPE", "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS", "SWIPE", "LONG_PRESS", "REMOTE_BACK", "REMOTE_HOME", "REMOTE_RECENTS", "REMOTE_TAP", "REMOTE_LONG_PRESS", "REMOTE_SWIPE", "FORM_DETECT", "FORM_FILL", "A11Y_TREE", "A11Y_TAP", "A11Y_LONG_PRESS", "A11Y_SCROLL", "APP_LIST_REFRESH", "CLOUD_START", "CLOUD_STOP", "ICON_HIDE_REQUEST", "ICON_SHOW_REQUEST")) {
            finishCommand(commandId, false, "Unsupported command: $command"); return
        }
        val created = snapshot.child("createdAt").getValue(Long::class.java) ?: 0L
        val shortLived = command.startsWith("REMOTE_") || command in setOf("TAP", "SWIPE", "LONG_PRESS", "A11Y_TAP", "A11Y_LONG_PRESS", "A11Y_SCROLL")
        val expiry = snapshot.child("expiresAt").getValue(Long::class.java) ?: created.takeIf { it > 0 }?.plus(if (shortLived) 5 * 60 * 1000L else 24 * 60 * 60 * 1000L)
        if (expiry != null && System.currentTimeMillis() > expiry) { finishCommand(commandId, false, "Command expired before delivery"); return }
        // Atomically claim a PENDING command in its command record. This replaces the
        // previous extra results/{id} read before every execution (one full network
        // round-trip). The transaction is the durable cross-restart duplicate guard:
        // only one connected listener can change PENDING -> RUNNING and execute it.
        // A command already RECEIVED/RUNNING after a process death is not replayed;
        // it is reported as an unknown outcome rather than risking a duplicate action.
        val commandNode = commandRef.child(commandId)
        commandNode.runTransaction(object : Transaction.Handler {
            override fun doTransaction(currentData: MutableData): Transaction.Result {
                val currentState = currentData.child("state").getValue(String::class.java)
                    ?.uppercase().orEmpty()
                if (currentState != "PENDING" && currentState != "QUEUED") {
                    return Transaction.abort()
                }
                currentData.child("state").value = "RUNNING"
                currentData.child("receivedAt").value = ServerValue.TIMESTAMP
                currentData.child("startedAt").value = ServerValue.TIMESTAMP
                currentData.child("executionOwner").value = id
                return Transaction.success(currentData)
            }

            override fun onComplete(error: DatabaseError?, committed: Boolean, currentData: DataSnapshot?) {
                if (!started) return
                if (error != null) {
                    commandNode.updateChildren(mapOf(
                        "state" to "FAILED",
                        "result" to "Could not claim command for execution: ${error.message}",
                        "completedAt" to ServerValue.TIMESTAMP
                    ))
                    setStatus("Command claim failed: ${error.message}")
                    return
                }
                if (!committed) {
                    val currentState = currentData?.child("state")?.getValue(String::class.java)?.uppercase().orEmpty()
                    if (currentState in setOf("RECEIVED", "RUNNING")) {
                        // Existing in-flight command: never execute it a second time.
                        return
                    }
                    return
                }
                setStatus("Executing $command")
                val run: () -> Unit = {
                    if (command == "APP_LIST_REFRESH") {
                        deviceRef.child("installedApps").setValue(queryInstalledApps()).addOnCompleteListener { task ->
                            finishCommand(commandId, task.isSuccessful, if (task.isSuccessful) "Installed app inventory refreshed" else "Inventory refresh failed: ${task.exception?.message}")
                        }
                    } else {
                        executeCommand(command, argument) { ok, message ->
                            if (ok) commandPrefs.edit().putBoolean(commandId, true).commit()
                            finishCommand(commandId, ok, message)
                        }
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
            }
        }, false)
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
                if (connected) {
                    // Server-side presence is more reliable than a client write queued offline.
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
                                if (!write.isSuccessful) setStatus("Presence write failed: ${write.exception?.message ?: "unknown error"}")
                            }
                        } else if (!task.isSuccessful) {
                            setStatus("Firebase presence setup failed: ${task.exception?.message ?: "unknown error"}")
                        }
                    }
                }
            }
            override fun onCancelled(error: DatabaseError) { firebaseConnected = false; presenceReady = false; setStatus("Firebase connection error: ${error.message}") }
        }
        databaseRoot.child(".info/connected").addValueEventListener(connectionListener!!)
    }

    private fun setStatus(message: String) {
        if (!started || !firebaseConnected) return
        deviceRef.child("status").setValue(message)
    }
}
