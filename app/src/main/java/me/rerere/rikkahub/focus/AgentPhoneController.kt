package me.rerere.rikkahub.focus

import android.accessibilityservice.AccessibilityService
import android.graphics.Path
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 让 agent 通过无障碍服务「看屏幕 + 点屏幕」的最小控制面。
 *
 * 只依赖 Android 原生 Accessibility API，不引入 uiautomator / ADB：
 * - 抓 UI：从 [AccessibilityService.rootInActiveWindow] 递归遍历 [AccessibilityNodeInfo]，
 *   输出可序列化的树（文本 / 资源 id / className / bounds / clickable / focusable …）；
 * - 点击：走 [AccessibilityService.dispatchGesture]，先 down 再 up（点按），
 *   长按 / 滑动同理，只是时长 / 路径不同。
 *
 * 权限口径：这是用户自己的个人设备应用，工具层不做密码 / 二次确认屏蔽。
 * 真正的闸门只有一条 —— 无障碍服务本身必须被用户手动启用（系统级门槛，绕不过）。
 */
object AgentPhoneController {
    private const val TAG = "AgentPhoneController"

    /** 无障碍服务实例。由 [FocusAccessibilityService.onServiceConnected] 注册。 */
    @Volatile
    private var service: AccessibilityService? = null

    fun attach(service: AccessibilityService) {
        this.service = service
        Log.i(TAG, "attached")
    }

    fun detach(service: AccessibilityService) {
        if (this.service === service) this.service = null
    }

    fun isReady(): Boolean = service != null

    /** UI 树单节点最大展开深度 / 节点数，防止一次 dump 把 token 打爆。 */
    private const val DEFAULT_MAX_DEPTH = 12
    private const val DEFAULT_MAX_NODES = 250

    /**
     * 抓当前前台窗口的 UI 树，返回可直接塞进工具结果的 JSON 字符串。
     *
     * @param maxDepth 遍历深度上限（0 = 用默认）。
     * @param maxNodes 节点数上限（0 = 用默认）。
     * @param interactiveOnly true = 只保留可交互 / 有文本的节点（推荐，树小）。
     */
    fun dumpUi(
        maxDepth: Int = 0,
        maxNodes: Int = 0,
        interactiveOnly: Boolean = true,
    ): String {
        val svc = service ?: return errorJson("无障碍服务未连接，请先在系统设置里启用 RikkaHub 无障碍服务")
        val root = svc.rootInActiveWindow
            ?: return errorJson("当前没有可读取的窗口（rootInActiveWindow=null）")
        val depthLimit = if (maxDepth > 0) maxDepth else DEFAULT_MAX_DEPTH
        val nodeLimit = if (maxNodes > 0) maxNodes else DEFAULT_MAX_NODES
        val truncated = booleanArrayOf(false)
        var count = 0

        val rootJson = try {
            nodeToJson(root, 0, depthLimit, nodeLimit, interactiveOnly, truncated) { ++count }
        } finally {
            // 不 recycle root：它是系统给的窗口根，回收了会影响无障碍服务自己的判定。
        }

        return buildJsonObject {
            put("ok", true)
            put("packageName", root.packageName?.toString())
            put("nodeCount", count)
            put("truncated", truncated[0])
            put("maxDepth", depthLimit)
            put("maxNodes", nodeLimit)
            put("interactiveOnly", interactiveOnly)
            put("tree", rootJson)
        }.toString()
    }

    /**
     * 把一个节点及其子树转成 JSON。
     * @param budget 剩余节点预算，用完就标记 truncated。
     */
    private fun nodeToJson(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int,
        maxNodes: Int,
        interactiveOnly: Boolean,
        truncated: BooleanArray,
        count: () -> Int,
    ): JsonObject {
        count()

        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val className = node.className?.toString().orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        // 用字符串拼 rect，避免多引入 parcelable 序列化依赖
        val rect = runCatching {
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            "${r.left},${r.top},${r.right},${r.bottom}"
        }.getOrDefault("-1,-1,-1,-1")

        val clickable = node.isClickable
        val checkable = node.isCheckable
        val focusable = node.isFocusable
        val scrollable = node.isScrollable
        val longClickable = node.isLongClickable
        val enabled = node.isEnabled
        val visible = node.isVisibleToUser
        val childCount = node.childCount

        val obj = buildJsonObject {
            put("className", className.ifBlank { "?" })
            put("text", text)
            put("desc", desc)
            put("id", viewId)
            put("bounds", rect)
            put("clickable", clickable)
            put("checkable", checkable)
            put("focusable", focusable)
            put("scrollable", scrollable)
            put("longClickable", longClickable)
            put("enabled", enabled)
            put("visible", visible)
            put("depth", depth)
        }.toMutableMap()

        val hasSignal = text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank() ||
            clickable || checkable || focusable || scrollable || longClickable

        if (depth >= maxDepth) {
            if (childCount > 0 && !interactiveOnly) truncated[0] = true
            return JsonObject(obj)
        }

        val children = buildJsonArray {
            for (i in 0 until childCount) {
                if (count() >= maxNodes) { truncated[0] = true; break }
                val child = node.getChild(i) ?: continue
                try {
                    // interactiveOnly：没信号且还有孙子的节点，先看子树有没有可交互内容
                    val shouldInclude = !interactiveOnly || hasSignal || hasInteractiveDescendant(child, 2)
                    if (!shouldInclude) continue
                    add(nodeToJson(child, depth + 1, maxDepth, maxNodes, interactiveOnly, truncated, count))
                } finally {
                    child.recycle()
                }
                if (truncated[0]) break
            }
        }
        obj["children"] = children
        return JsonObject(obj)
    }

    /** 浅探两层，判断一个「无信号」节点底下有没有值得保留的交互元素。 */
    private fun hasInteractiveDescendant(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth <= 0) return false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                if (!child.isVisibleToUser) { child.recycle(); continue }
                if (child.isClickable || child.isCheckable || child.isFocusable ||
                    child.isScrollable || !child.text.isNullOrBlank() ||
                    !child.contentDescription.isNullOrBlank() ||
                    !child.viewIdResourceName.isNullOrBlank()
                ) { child.recycle(); return true }
                if (hasInteractiveDescendant(child, depth - 1)) { child.recycle(); return true }
                child.recycle()
            } catch (_: Exception) { runCatching { child.recycle() } }
        }
        return false
    }

    /**
     * 点击屏幕坐标（基于屏幕物理像素，与 dump_ui 的 bounds 同一坐标系）。
     *
     * @param x,y 屏幕坐标。
     * @param holdMs >0 为长按（默认 0 = 短按）。
     */
    fun tap(x: Int, y: Int, holdMs: Long = 0L): String {
        val svc = service ?: return errorJson("无障碍服务未连接")
        if (x < 0 || y < 0 || holdMs < 0 || holdMs > 60_000) {
            return errorJson("非法参数：x/y 必须 >=0，holdMs 必须在 0..60000")
        }
        return dispatchClick(svc, x.toFloat(), y.toFloat(), holdMs)
    }

    /** 按文本点击：在 UI 树里找 text/desc 精确或包含匹配的可交互节点，点它的中心。 */
    fun clickText(text: String, exact: Boolean = true): String {
        if (text.isBlank()) return errorJson("text 不能为空")
        val svc = service ?: return errorJson("无障碍服务未连接")
        val root = svc.rootInActiveWindow ?: return errorJson("当前没有可读取的窗口")
        val target = findNode(root, text, exact) ?: return errorJson("没找到匹配节点: $text")
        val rect = android.graphics.Rect()
        target.getBoundsInScreen(rect)
        if (rect.isEmpty) return errorJson("节点找到但 bounds 为空: $text")
        val x = rect.centerX().toFloat()
        val y = rect.centerY().toFloat()
        return dispatchClick(svc, x, y, 0L)
    }

    /** 按 viewId 点击（resource-id，如 com.tencent.mm:id/btn）。 */
    fun clickId(viewId: String): String {
        if (viewId.isBlank()) return errorJson("view_id 不能为空")
        val svc = service ?: return errorJson("无障碍服务未连接")
        val root = svc.rootInActiveWindow ?: return errorJson("当前没有可读取的窗口")
        val target = findNodeById(root, viewId) ?: return errorJson("没找到 view_id 节点: $viewId")
        val rect = android.graphics.Rect()
        target.getBoundsInScreen(rect)
        if (rect.isEmpty) return errorJson("节点 bounds 为空: $viewId")
        return dispatchClick(svc, rect.centerX().toFloat(), rect.centerY().toFloat(), 0L)
    }

    /** 在当前聚焦节点上执行 ACTION_CLICK（比坐标点击更可靠，尤其对自定义 View）。 */
    fun clickNodeAction(text: String): String {
        if (text.isBlank()) return errorJson("text 不能为空")
        val svc = service ?: return errorJson("无障碍服务未连接")
        val root = svc.rootInActiveWindow ?: return errorJson("当前没有可读取的窗口")
        val target = findNode(root, text, false) ?: return errorJson("没找到匹配节点: $text")
        return if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            ActionRecorder.recordAgentAction("click_node_action", "text=$text")
            okJson("click_node_action", mapOf("text" to text))
        } else {
            errorJson("节点找到但 ACTION_CLICK 失败: $text")
        }
    }

    /** 滑动：从 (x1,y1) 到 (x2,y2)，durationMs 默认 300ms。 */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300L): String {
        val svc = service ?: return errorJson("无障碍服务未连接")
        if (durationMs <= 0 || durationMs > 60_000) return errorJson("duration_ms 必须在 1..60000")
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(
                android.accessibilityservice.GestureDescription.StrokeDescription(
                    path, 0L, durationMs
                )
            ).build()
        return if (svc.dispatchGesture(gesture, null, null)) {
            ActionRecorder.recordAgentAction("swipe", "$x1,$y1 -> $x2,$y2 in ${durationMs}ms")
            okJson("swipe", mapOf("from" to "$x1,$y1", "to" to "$x2,$y2", "duration_ms" to durationMs))
        } else {
            errorJson("dispatchGesture 失败（手势被系统拒绝）")
        }
    }

    private fun dispatchClick(
        svc: AccessibilityService,
        x: Float,
        y: Float,
        holdMs: Long,
    ): String {
        val path = Path().apply { moveTo(x, y) }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            path, 0L, if (holdMs > 0) holdMs else 50L
        )
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke).build()
        return if (svc.dispatchGesture(gesture, null, null)) {
            if (holdMs > 0) {
                ActionRecorder.recordAgentAction("long_click", "x=${x.toInt()},y=${y.toInt()},hold=${holdMs}ms")
                okJson("long_click", mapOf("x" to x, "y" to y, "hold_ms" to holdMs))
            } else {
                ActionRecorder.recordAgentAction("tap", "x=${x.toInt()},y=${y.toInt()}")
                okJson("tap", mapOf("x" to x, "y" to y))
            }
        } else {
            errorJson("dispatchGesture 失败（手势被系统拒绝，检查 canPerformGestures 权限）")
        }
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        text: String,
        exact: Boolean,
    ): AccessibilityNodeInfo? {
        val needle = text.trim()
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectMatches(root, needle, exact, matches, 0)
        // 优先返回可点击的，其次最深的（叶子更精确）
        return matches.firstOrNull { it.isClickable }
            ?: matches.maxByOrNull { nodeDepth(it) }
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo,
        needle: String,
        exact: Boolean,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
    ) {
        if (depth > 20) return
        val t = node.text?.toString().orEmpty()
        val d = node.contentDescription?.toString().orEmpty()
        val hit = if (exact) t == needle || d == needle
                  else t.contains(needle, ignoreCase = true) || d.contains(needle, ignoreCase = true)
        if (hit && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectMatches(child, needle, exact, out, depth + 1)
            } finally {
                // 不回收 child：命中的节点要返回给调用方用，统一由 GC / 窗口失效处理
            }
        }
    }

    private fun findNodeById(root: AccessibilityNodeInfo, viewId: String): AccessibilityNodeInfo? {
        if (root.viewIdResourceName == viewId) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNodeById(child, viewId)
            if (found != null) return found  // 命中节点不回收，调用方还要用
            child.recycle()
        }
        return null
    }

    private fun nodeDepth(node: AccessibilityNodeInfo): Int {
        var d = 0
        var p = node.parent
        while (p != null && d < 30) { d++; p = p.parent }
        return d
    }

    private fun errorJson(msg: String): String = buildJsonObject {
        put("ok", false)
        put("error", msg)
    }.toString()

    private fun okJson(action: String, extra: Map<String, Any?> = emptyMap()): String =
        buildJsonObject {
            put("ok", true)
            put("action", action)
            extra.forEach { (k, v) ->
                when (v) {
                    null -> put(k, kotlinx.serialization.json.JsonNull)
                    is String -> put(k, v)
                    is Boolean -> put(k, v)
                    is Number -> put(k, v)
                    else -> put(k, v.toString())
                }
            }
        }.toString()
}
