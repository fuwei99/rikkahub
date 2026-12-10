package me.rerere.rikkahub.focus

import android.accessibilityservice.AccessibilityEvent
import android.content.Context
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.files.AppPaths
import java.io.File

/**
 * 操作录制器（2026-12-10）：把无障碍服务看到的用户操作逐条落盘成 JSONL，
 * 让 AI 能「看完我的操作，自己写 py 脚本调 API 模拟点击」。
 *
 * ## 数据落哪
 * `/rikkahub-data/agent-record/`（Android 侧 = `<pkg>/files/agent-record`，
 * workspace 里挂成 `/rikkahub-data/agent-record`）。当前会话一个文件：
 * `session-<epoch>.jsonl`，每行一条 JSON，append 写，崩溃不丢已落盘的行。
 * 另写一个 `current.json` 指到当前 session 文件，AI 不用猜文件名。
 *
 * ## 记什么
 * 无障碍服务能拿到的一切操作信号：
 * - TYPE_VIEW_CLICKED / LONG_CLICKED —— 点按（含 view 文本 / id / bounds）
 * - TYPE_VIEW_TEXT_CHANGED / TYPE_VIEW_SELECTED —— 输入 / 选择
 * - TYPE_VIEW_SCROLLED —— 滑动
 * - TYPE_WINDOW_STATE_CHANGED —— 窗口 / 页面切换
 * - TYPE_NOTIFICATION_STATE_CHANGED —— 通知（可选）
 * - agent 自己发起的 dispatchGesture 点击 —— 由 [AgentPhoneController] 主动记一笔，
 *   标 `source=agent`，跟真人操作区分开。
 *
 * ## 权限口径
 * 个人设备，无二次确认。开关只有悬浮窗按钮与 API（phone_control action）两处。
 * 状态（开/关、session 文件名、计数）落 SharedPreferences，进程重启不丢。
 */
object ActionRecorder {
    private const val TAG = "ActionRecorder"
    private const val PREFS = "action_recorder"
    private const val KEY_ACTIVE = "active"
    private const val KEY_SESSION = "session_file"
    private const val KEY_COUNT = "event_count"
    private const val KEY_STARTED_AT = "started_at"
    private const val DIR_NAME = "agent-record"
    private const val CURRENT_POINTER = "current.json"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var sessionFile: File? = null

    @Volatile
    private var eventCount: Int = 0

    @Volatile
    private var startedAt: Long = 0L

    /** 同一 view 连续点击去抖（避免一次点击连发多条）。 */
    private var lastSignature: String = ""
    private var lastEventAt: Long = 0L
    private const val DEBOUNCE_MS = 120L

    /** App 启动时调用：恢复上次状态（如果上次没停止，继续往同一文件写）。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
        val prefs = prefs() ?: return
        active = prefs.getBoolean(KEY_ACTIVE, false)
        eventCount = prefs.getInt(KEY_COUNT, 0)
        startedAt = prefs.getLong(KEY_STARTED_AT, 0L)
        val name = prefs.getString(KEY_SESSION, null)
        if (!name.isNullOrBlank()) {
            sessionFile = File(recordDir(), name)
        }
        if (active && sessionFile == null) start()
        Log.i(TAG, "attach: active=$active session=${sessionFile?.name} count=$eventCount")
    }

    fun isActive(): Boolean = active

    fun start(): Map<String, Any?> {
        val dir = recordDir()
        dir.mkdirs()
        val file = File(dir, "session-${System.currentTimeMillis()}.jsonl")
        sessionFile = file
        active = true
        eventCount = 0
        startedAt = System.currentTimeMillis()
        saveState()
        writePointer()
        appendRaw("session_start", buildJsonObject {
            put("session", file.name)
            put("started_at", startedAt)
        })
        Log.i(TAG, "started: ${file.name}")
        return status()
    }

    fun stop(): Map<String, Any?> {
        if (active) {
            appendRaw("session_end", buildJsonObject {
                put("session", sessionFile?.name.orEmpty())
                put("event_count", eventCount)
                put("ended_at", System.currentTimeMillis())
            })
        }
        active = false
        saveState()
        Log.i(TAG, "stopped: count=$eventCount")
        return status()
    }

    fun clearHistory() {
        recordDir().listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".jsonl") || f.name == CURRENT_POINTER)) {
                runCatching { f.delete() }
            }
        }
        sessionFile = null
        eventCount = 0
        startedAt = 0L
        saveState()
    }

    fun status(): Map<String, Any?> = mapOf(
        "active" to active,
        "session_file" to sessionFile?.name,
        "session_path" to sessionFile?.absolutePath,
        "workspace_path" to (sessionFile?.let { "/rikkahub-data/$DIR_NAME/${it.name}" }),
        "event_count" to eventCount,
        "started_at" to startedAt,
        "dir" to recordDir().absolutePath,
    )

    /**
     * 读最近 N 条记录（AI 看完自己写脚本）。返回 JSON 数组字符串。
     * @param lastN 0 = 全读。
     */
    fun readRecords(lastN: Int = 200): String {
        val file = sessionFile ?: resolveCurrentFromPointer() ?: return "[]"
        if (!file.exists()) return "[]"
        val lines = file.readLines().filter { it.isNotBlank() }
        val picked = if (lastN > 0 && lines.size > lastN) lines.takeLast(lastN) else lines
        return picked.joinToString(",", "[", "]")
    }

    /** 给 AgentPhoneController 记 agent 自己发起的点击。 */
    fun recordAgentAction(action: String, detail: String) {
        if (!active) return
        appendRaw("agent_$action", buildJsonObject {
            put("detail", detail)
            put("source", "agent")
        })
    }

    /**
     * 从无障碍事件里记一条。只记有信息量的事件，高频无意义的去重。
     * 由 FocusAccessibilityService.onAccessibilityEvent 调用。
     */
    fun onEvent(event: AccessibilityEvent) {
        if (!active) return
        val now = System.currentTimeMillis()
        val type = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "text_changed"
            AccessibilityEvent.TYPE_VIEW_SELECTED -> "selected"
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> "focus"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window"
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "notification"
            else -> return
        }

        val pkg = event.packageName?.toString().orEmpty()
        val cls = event.className?.toString().orEmpty()
        val text = event.text?.joinToString("").orEmpty().take(200)
        val source = event.source
        val (viewId, bounds, desc, clickable) = extractNodeInfo(source)
        val sig = "$type|$pkg|$cls|$viewId|$text|$bounds"
        if (sig == lastSignature && now - lastEventAt < DEBOUNCE_MS) return
        lastSignature = sig
        lastEventAt = now

        appendRaw(type, buildJsonObject {
            put("t", now)
            put("pkg", pkg)
            put("cls", cls)
            put("view_id", viewId)
            put("text", text)
            put("desc", desc)
            put("bounds", bounds)
            put("clickable", clickable)
            put("item_count", event.itemCount)
            put("source", "user")
        })
    }

    private fun extractNodeInfo(node: AccessibilityNodeInfo?): Quint<String, String, String, Boolean> {
        if (node == null) return Quint("", "", "", false)
        return try {
            val id = node.viewIdResourceName.orEmpty()
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            val bounds = "${r.left},${r.top},${r.right},${r.bottom}"
            val desc = node.contentDescription?.toString().orEmpty().take(200)
            Quint(id, bounds, desc, node.isClickable)
        } catch (_: Throwable) {
            Quint("", "", "", false)
        }
    }

    private data class Quint<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun appendRaw(kind: String, extra: kotlinx.serialization.json.JsonObject) {
        val file = sessionFile ?: return
        val line = buildJsonObject {
            put("kind", kind)
            extra.forEach { (k, v) -> put(k, v) }
        }.toString()
        runCatching {
            file.appendText(line + "\n", Charsets.UTF_8)
            eventCount++
            // 计数每次写盘，状态文件和指针保持新鲜（低频写，无性能问题）
            saveState()
        }.onFailure { Log.w(TAG, "append failed", it) }
    }

    private fun writePointer() {
        val file = sessionFile ?: return
        runCatching {
            File(recordDir(), CURRENT_POINTER).writeText(
                buildJsonObject {
                    put("session", file.name)
                    put("workspace_path", "/rikkahub-data/$DIR_NAME/${file.name}")
                    put("active", active)
                }.toString(), Charsets.UTF_8
            )
        }
    }

    private fun resolveCurrentFromPointer(): File? {
        val ptr = File(recordDir(), CURRENT_POINTER)
        if (!ptr.exists()) return null
        val name = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(ptr.readText())
                .jsonObject["session"]?.toString()?.trim('"')
        }.getOrNull() ?: return null
        return File(recordDir(), name).takeIf { it.exists() }
    }

    private fun recordDir(): File = File(AppPaths.filesDir(appContext ?: return File("."), DIR_NAME))

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun saveState() {
        prefs()?.edit()
            ?.putBoolean(KEY_ACTIVE, active)
            ?.putString(KEY_SESSION, sessionFile?.name)
            ?.putInt(KEY_COUNT, eventCount)
            ?.putLong(KEY_STARTED_AT, startedAt)
            ?.apply()
        writePointer()
    }
}
