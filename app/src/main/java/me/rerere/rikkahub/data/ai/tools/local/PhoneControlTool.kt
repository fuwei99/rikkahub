package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.focus.AgentPhoneController

/**
 * 手机操作工具：让 agent 通过无障碍服务看屏幕（UI 树）+ 点屏幕。
 *
 * 权限口径：用户自己的个人设备，无密码 / 二次确认屏蔽。
 * 唯一门槛 = 无障碍服务必须被用户手动开启（系统级，绕不过）。
 *
 * 覆盖的 action：
 * - dump_ui：抓 UI 树（坐标 / 文本 / resource-id / 可点击标记）
 * - tap / long_click / swipe：坐标手势
 * - click_text / click_node_action：按文本点击
 * - click_id：按 resource-id 点击
 * - status：查无障碍服务连接状态
 *
 * "屏蔽页面"不集成在本体：agent 自己写 workspace 脚本，通过本工具拿 UI、做判定、
 * 再调 FocusPolicyEngine / 设备桥执行拦截。这里只提供看 + 点两个原子能力。
 */
val PHONE_CONTROL_TOOL_NAME = "phone_control"

internal fun buildPhoneControlTool(): Tool = Tool(
    name = PHONE_CONTROL_TOOL_NAME,
    description = """
        通过已启用的 RikkaHub 无障碍服务查看并操作当前手机屏幕。
        个人设备工具，无二次确认——调用即执行。

        ⚠️ 前置：用户必须在系统「设置 → 无障碍」里开启 RikkaHub 无障碍服务，
        否则所有 action 都返回 ok=false。先调 status 确认。

        action:
        - status：查服务是否连接。
        - dump_ui：抓当前窗口的 UI 树。每个节点含 className / text / desc /
          id(resource-id) / bounds("l,t,r,b" 屏幕像素坐标) / clickable / focusable /
          scrollable / enabled / visible / depth / children。
          参数：max_depth(默认12), max_nodes(默认250), interactive_only(默认true，
          只保留有文本/id/可交互的节点，强烈建议开着)。
        - tap：坐标点击。参数 x, y（屏幕像素，来自 dump_ui 的 bounds）。
        - long_click：坐标长按。参数 x, y, hold_ms(默认600)。
        - swipe：坐标滑动。参数 x1,y1,x2,y2, duration_ms(默认300)。
        - click_text：按文本找节点并点击其中心。参数 text, exact(默认true)。
          优先点可点击节点；找不到就返回 ok=false。
        - click_node_action：对文本匹配节点执行 AccessibilityNodeInfo.ACTION_CLICK，
          比坐标点击对自定义 View 更可靠。参数 text。
        - click_id：按 resource-id 点击。参数 view_id（如 com.tencent.mm:id/btn）。

        操作录制（让 AI 看你的操作后模仿）：
        - record_start / record_stop：开/关录制。录制把无障碍看到的用户操作逐条落盘到
          /rikkahub-data/agent-record/session-<epoch>.jsonl（workspace 可读），每条形如
          {"kind":"click","t":...,"pkg":...,"view_id":...,"bounds":...,"text":...,"source":"user"}。
          agent 自己发起的点击标 source=agent，跟真人操作区分。
        - record_status：查录制状态（active / session_file / workspace_path / event_count）。
        - record_read：读最近记录（参数 last_n，默认 200，0=全读），返回 JSON 数组。
          AI 读完就能自己写 workspace py 脚本调本工具的 tap/swipe 复现操作。
          悬浮窗圆点也能开/关录制（点 RK 小球 → 开始/停止录制）。

        典型用法：先 dump_ui 看结构 → 找目标节点 bounds → tap 中心坐标。
        屏幕坐标与 bounds 同一坐标系（物理像素），不用换算。
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(
                        "status", "dump_ui", "tap", "long_click", "swipe",
                        "click_text", "click_node_action", "click_id",
                        "record_start", "record_stop", "record_status", "record_read",
                    ).map { JsonPrimitive(it) }))
                    put("description", "要执行的操作")
                })
                put("max_depth", buildJsonObject {
                    put("type", "integer"); put("description", "dump_ui 最大深度，默认 12")
                })
                put("max_nodes", buildJsonObject {
                    put("type", "integer"); put("description", "dump_ui 节点数上限，默认 250")
                })
                put("interactive_only", buildJsonObject {
                    put("type", "boolean"); put("description", "dump_ui 只保留可交互/有文本节点，默认 true")
                })
                put("x", buildJsonObject { put("type", "integer") })
                put("y", buildJsonObject { put("type", "integer") })
                put("hold_ms", buildJsonObject { put("type", "integer"); put("description", "长按毫秒，默认 600") })
                put("duration_ms", buildJsonObject { put("type", "integer"); put("description", "滑动毫秒，默认 300") })
                put("x1", buildJsonObject { put("type", "integer") })
                put("y1", buildJsonObject { put("type", "integer") })
                put("x2", buildJsonObject { put("type", "integer") })
                put("y2", buildJsonObject { put("type", "integer") })
                put("text", buildJsonObject { put("type", "string"); put("description", "click_text / click_node_action 的文本") })
                put("exact", buildJsonObject { put("type", "boolean"); put("description", "click_text 是否精确匹配，默认 true") })
                put("view_id", buildJsonObject { put("type", "string"); put("description", "click_id 的 resource-id") })
                put("last_n", buildJsonObject { put("type", "integer"); put("description", "record_read 读最近 N 条，0=全读，默认 200") })
            },
            required = listOf("action"),
        )
    },
    execute = { args ->
        val p = args.jsonObject
        val action = p["action"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val intVal = { key: String -> p[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0 }
        val longVal = { key: String, default: Long ->
            p[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: default
        }
        val boolVal = { key: String, default: Boolean ->
            p[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: default
        }
        val strVal = { key: String -> p[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }

        val result = when (action) {
            "status" -> buildJsonObject {
                put("ok", AgentPhoneController.isReady())
                put("service", if (AgentPhoneController.isReady()) "connected" else "not_connected")
                put("hint", "若 not_connected，去系统设置 → 无障碍 → 开启 RikkaHub 无障碍服务")
            }.toString()

            "dump_ui" -> AgentPhoneController.dumpUi(
                maxDepth = intVal("max_depth"),
                maxNodes = intVal("max_nodes"),
                interactiveOnly = boolVal("interactive_only", true),
            )

            "tap" -> AgentPhoneController.tap(intVal("x"), intVal("y"))

            "long_click" -> AgentPhoneController.tap(
                intVal("x"), intVal("y"), longVal("hold_ms", 600L)
            )

            "swipe" -> AgentPhoneController.swipe(
                intVal("x1"), intVal("y1"), intVal("x2"), intVal("y2"),
                longVal("duration_ms", 300L),
            )

            "click_text" -> AgentPhoneController.clickText(
                strVal("text"), boolVal("exact", true)
            )

            "click_node_action" -> AgentPhoneController.clickNodeAction(strVal("text"))

            "click_id" -> AgentPhoneController.clickId(strVal("view_id"))

            "record_start" -> statusMapToJson(
                me.rerere.rikkahub.focus.ActionRecorder.start()
            )

            "record_stop" -> statusMapToJson(
                me.rerere.rikkahub.focus.ActionRecorder.stop()
            )

            "record_status" -> statusMapToJson(
                me.rerere.rikkahub.focus.ActionRecorder.status()
            )

            "record_read" -> {
                val records = me.rerere.rikkahub.focus.ActionRecorder.readRecords(intVal("last_n"))
                buildJsonObject {
                    put("ok", true)
                    put("records", kotlinx.serialization.json.Json.parseToJsonElement(records))
                }.toString()
            }

            else -> buildJsonObject {
                put("ok", false)
                put("error", "unknown action: $action")
            }.toString()
        }
        listOf(UIMessagePart.Text(result))
    },
)

/** 把 ActionRecorder 的状态 Map 转成 JSON 字符串（值按真实类型写，不无脑转字符串）。 */
private fun statusMapToJson(map: Map<String, Any?>): String = buildJsonObject {
    put("ok", true)
    map.forEach { (k, v) ->
        when (v) {
            null -> put(k, kotlinx.serialization.json.JsonNull)
            is String -> put(k, v)
            is Boolean -> put(k, v)
            is Int -> put(k, v)
            is Long -> put(k, v)
            is Float -> put(k, v)
            is Double -> put(k, v)
            else -> put(k, v.toString())
        }
    }
}.toString()
