package com.vvtool.vitremote

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.FirebaseDatabase
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/** Owner-configured, on-device Feature 7 website tasks.
 * UNRESTRICTED BUILD: no 10-second cooldown; every matching trigger schedules a run. */
object Feature7TaskEngine {
    private data class Task(
        val id: String, val name: String, val enabled: Boolean, val packageName: String, val url: String,
        val trigger: String, val matchText: String, val delayMs: Long
    )
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var tasks: List<Task> = emptyList()
    private val scheduled = ConcurrentHashMap<String, Pair<Task, Runnable>>()
    private val lastRun = ConcurrentHashMap<String, Long>()

    fun update(context: Context, snapshot: DataSnapshot) {
        val next = snapshot.children.mapNotNull { child ->
            val id = child.key ?: return@mapNotNull null
            val pkg = child.child("packageName").getValue(String::class.java).orEmpty()
            val url = child.child("url").getValue(String::class.java).orEmpty().trim()
            val trigger = child.child("triggerType").getValue(String::class.java)?.uppercase() ?: "APP_ACTIVE"
            if (pkg.isBlank() || !(url.startsWith("https://") || url.startsWith("http://")) || trigger !in setOf("APP_ACTIVE", "ACCESSIBILITY_TEXT")) return@mapNotNull null
            Task(id, child.child("name").getValue(String::class.java) ?: id, child.child("enabled").getValue(Boolean::class.java) == true, pkg, url, trigger,
                child.child("matchText").getValue(String::class.java).orEmpty().trim(),
                (child.child("delayMs").getValue(Long::class.java) ?: 0L).coerceIn(0L, 300_000L))
        }
        tasks = next
        val byId = next.associateBy { it.id }
        scheduled.forEach { (id, scheduledTask) ->
            if (byId[id] != scheduledTask.first || byId[id]?.enabled != true) cancel(id)
        }
    }

    fun onAccessibilityEvent(context: Context, event: AccessibilityEvent, activeRoot: AccessibilityNodeInfo?) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == context.packageName || AppPilotActivity.isFeature1Visible) return
        val windowChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val matchedText = if (windowChange) emptySet() else collectNonEditableText(activeRoot)
        tasks.filter { it.enabled && it.packageName == pkg }.forEach { task ->
            val matches = when (task.trigger) {
                "APP_ACTIVE" -> windowChange
                "ACCESSIBILITY_TEXT" -> task.matchText.isNotBlank() && matchedText.any { it.contains(task.matchText, ignoreCase = true) }
                else -> false
            }
            if (matches) schedule(context.applicationContext, task)
        }
    }

    private fun collectNonEditableText(root: AccessibilityNodeInfo?): Set<String> {
        if (root == null) return emptySet()
        val result = LinkedHashSet<String>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        var count = 0
        while (stack.isNotEmpty() && count < 260) {
            val (node, depth) = stack.removeLast(); count++
            if (!node.isEditable && node.childCount == 0) {
                node.text?.toString()?.takeIf { it.isNotBlank() }?.let(result::add)
                node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(result::add)
            }
            if (depth < 12) for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it to depth + 1) }
        }
        return result
    }

    private fun schedule(context: Context, task: Task) {
        // No time-based cooldown anymore: only a still-pending run blocks a new one.
        if (scheduled.containsKey(task.id)) return
        val runnable = Runnable {
            scheduled.remove(task.id)
            if (tasks.none { it == task && it.enabled }) return@Runnable
            val executedAt = System.currentTimeMillis()
            lastRun[task.id] = executedAt
            context.getSharedPreferences("feature7_task_runs", Context.MODE_PRIVATE)
                .edit().putLong(task.id, executedAt).apply()
            val intent = Intent(context, AppPilotActivity::class.java)
                .putExtra(AppPilotActivity.EXTRA_FEATURE7_URL, task.url)
                .putExtra(AppPilotActivity.EXTRA_FEATURE7_TASK_ID, task.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            try {
                context.startActivity(intent)
                reportHistory(context, task, "LAUNCHED", "Website activity launch requested")
            } catch (error: Exception) {
                reportHistory(context, task, "FAILED", error.message ?: "Activity launch failed")
            }
        }
        scheduled[task.id] = task to runnable
        main.postDelayed(runnable, task.delayMs)
    }

    private fun cancel(id: String) { scheduled.remove(id)?.second?.let(main::removeCallbacks) }

    fun reportActivityResult(context: Context, taskId: String, state: String, message: String) {
        val task = tasks.firstOrNull { it.id == taskId }
        val historyTask = task ?: Task(taskId, taskId, false, "", "", "APP_ACTIVE", "", 0L)
        reportHistory(context, historyTask, state, message)
    }

    private fun reportHistory(context: Context, task: Task, state: String, message: String) {
        try {
            val androidId = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "android-id-unavailable"
            val deviceId = UUID.nameUUIDFromBytes((androidId + "|" + context.packageName).toByteArray(Charsets.UTF_8)).toString()
            FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference
                .child("apppilot/feature7History").child(deviceId).push()
                .setValue(mapOf("taskId" to task.id, "taskName" to task.name, "state" to state, "message" to message, "at" to System.currentTimeMillis()))
        } catch (_: Exception) { }
    }
}