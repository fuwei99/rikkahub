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

        独立锁机页（/rikkahub-data/lock_screen.json）：
        - lockscreen_status：读锁机配置 + 是否激活。
        - lockscreen_set：改配置。参数 active/title/message/background/deadline_ms/allow_exit/whitelist。
          只传要改的字段，其余保持原值。active=true 即拉起全屏锁机页。
        - lockscreen_open：立即拉起锁机页（不改配置，用于测试）。
        背景图放 /rikkahub-data/images/ 目录，background 填文件名（svg/png/jpg/webp）。

        ★ 页面黑名单（防偷关权限）：blocked_pages 是 包名/类名子串数组（默认空，不硬编码），
        由 AI 写 lock_screen.json 决定拦哪些页面。无障碍检测到前台命中就【立即】锁死
        （拉起锁机页 + 默认强制黑屏 300s），毫秒级，不靠脚本轮询。
        例：["InstalledAppDetails", "com.android.settings"] 拦应用信息页。
        匹配的是"包名 类名"包含子串，大小写不敏感。留空数组=关闭页面拦截。
        配 blackout_on_blocked_page=false 可只弹锁机页不黑屏；blocked_page_blackout_seconds 调时长。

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
                        "lockscreen_status", "lockscreen_set", "lockscreen_open",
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
                put("active", buildJsonObject { put("type", "boolean"); put("description", "lockscreen_set: 是否激活锁机页") })
                put("title", buildJsonObject { put("type", "string") })
                put("message", buildJsonObject { put("type", "string") })
                put("background", buildJsonObject { put("type", "string"); put("description", "背景图文件名（images/ 目录里的 svg/png）") })
                put("deadline_ms", buildJsonObject { put("type", "integer"); put("description", "到期时刻 epoch ms，0=不过期") })
                put("allow_exit", buildJsonObject { put("type", "boolean") })
                put("whitelist", buildJsonObject {
                    put("type", "array"); put("items", buildJsonObject { put("type", "string") })
                    put("description", "白名单 app 包名数组")
                })
                put("blocked_pages", buildJsonObject {
                    put("type", "array"); put("items", buildJsonObject { put("type", "string") })
                    put("description", "页面黑名单：class/包名子串，命中即锁死（防偷关权限）。留空数组=关闭拦截")
                })
                put("blackout_on_blocked_page", buildJsonObject {
                    put("type", "boolean"); put("description", "命中黑名单页是否同时强制黑屏，默认 true")
                })
                put("blocked_page_blackout_seconds", buildJsonObject {
                    put("type", "integer"); put("description", "命中黑名单页黑屏时长秒，默认 300")
                })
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

            "lockscreen_status" -> lockscreenStatusJson()

            "lockscreen_set" -> {
                val ctx = appContextForTool()
                if (ctx == null) {
                    buildJsonObject { put("ok", false); put("error", "no context") }.toString()
                } else {
                    val cur = me.rerere.rikkahub.focus.LockScreenConfigStore.read(ctx)
                    var next = cur.copy(
                        active = boolVal("active", cur.active),
                        title = strVal("title").ifBlank { cur.title },
                        message = strVal("message").ifBlank { cur.message },
                        background = if (p.containsKey("background")) strVal("background") else cur.background,
                        deadline = if (p.containsKey("deadline_ms")) longVal("deadline_ms", 0L) else cur.deadline,
                        allowExit = boolVal("allow_exit", cur.allowExit),
                    )
                    fun stringArray(key: String): List<String>? {
                        val el = p[key] as? kotlinx.serialization.json.JsonArray ?: return null
                        return el.map { it.toString().trim('"') }.filter { it.isNotBlank() }
                    }
                    stringArray("whitelist")?.let { next = next.copy(whitelist = it) }
                    stringArray("blocked_pages")?.let { next = next.copy(blockedPages = it) }
                    (p["blocked_page_rules"] as? kotlinx.serialization.json.JsonArray)?.let { arr ->
                        next = next.copy(blockedPageRules = arr.mapNotNull { el ->
                            val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                            fun str(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: ""
                            fun strs(k: String) = (o[k] as? kotlinx.serialization.json.JsonArray)
                                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim() }
                                ?.filter { it.isNotEmpty() } ?: emptyList()
                            me.rerere.rikkahub.focus.BlockedPageRule(
                                name = str("name"),
                                packages = strs("packages"),
                                classes = strs("classes"),
                                keywords = strs("keywords"),
                            )
                        })
                    }
                    if (p.containsKey("blackout_on_blocked_page")) {
                        next = next.copy(blackoutOnBlockedPage = boolVal("blackout_on_blocked_page", cur.blackoutOnBlockedPage))
                    }
                    if (p.containsKey("blocked_page_blackout_seconds")) {
                        next = next.copy(blockedPageBlackoutSeconds = longVal("blocked_page_blackout_seconds", cur.blockedPageBlackoutSeconds))
                    }
                    me.rerere.rikkahub.focus.LockScreenConfigStore.write(ctx, next)
                    me.rerere.rikkahub.focus.LockScreenConfigStore.ensureImagesDir(ctx)
                    if (next.active) openLockScreen(ctx)
                    buildJsonObject {
                        put("ok", true)
                        put("config", kotlinx.serialization.json.Json.parseToJsonElement(lockscreenConfigJson(next)))
                        put("workspace_path", me.rerere.rikkahub.focus.LockScreenConfigStore.WORKSPACE_PATH)
                    }.toString()
                }
            }

            "lockscreen_open" -> {
                val ctx = appContextForTool()
                if (ctx == null || !openLockScreen(ctx)) {
                    buildJsonObject { put("ok", false); put("error", "cannot open lockscreen (no context)") }.toString()
                } else {
                    buildJsonObject { put("ok", true); put("action", "lockscreen_open") }.toString()
                }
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

/** 复用 FocusPolicyEngine 启动时注入的 Context（本地工具无构造参数）。 */
private fun appContextForTool(): android.content.Context? =
    me.rerere.rikkahub.focus.FocusPolicyEngine.toolContext()

/** 立即拉起锁机页。返回是否发出 startActivity。 */
private fun openLockScreen(ctx: android.content.Context): Boolean = runCatching {
    ctx.startActivity(
        android.content.Intent(ctx, me.rerere.rikkahub.ui.activity.LockScreenActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
    )
    true
}.getOrDefault(false)

/** 锁机配置 → JSON 字符串。 */
private fun lockscreenConfigJson(c: me.rerere.rikkahub.focus.LockScreenConfig): String =
    buildJsonObject {
        put("active", c.active)
        put("deadline", c.deadline)
        put("title", c.title)
        put("message", c.message)
        put("background", c.background)
        put("allowExit", c.allowExit)
        put("whitelist", kotlinx.serialization.json.JsonArray(
            c.whitelist.map { kotlinx.serialization.json.JsonPrimitive(it) }
        ))
        put("blockedPages", kotlinx.serialization.json.JsonArray(
            c.blockedPages.map { kotlinx.serialization.json.JsonPrimitive(it) }
        ))
        put("blockedPageRules", kotlinx.serialization.json.JsonArray(
            c.blockedPageRules.map { r ->
                buildJsonObject {
                    put("name", r.name)
                    put("packages", kotlinx.serialization.json.JsonArray(r.packages.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    put("classes", kotlinx.serialization.json.JsonArray(r.classes.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    put("keywords", kotlinx.serialization.json.JsonArray(r.keywords.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
            }
        ))
        put("blackoutOnBlockedPage", c.blackoutOnBlockedPage)
        put("blockedPageBlackoutSeconds", c.blockedPageBlackoutSeconds)
    }.toString()

/** lockscreen_status 的结果。 */
private fun lockscreenStatusJson(): String {
    val ctx = appContextForTool()
        ?: return buildJsonObject { put("ok", false); put("error", "no context") }.toString()
    me.rerere.rikkahub.focus.LockScreenConfigStore.ensureExists(ctx)
    me.rerere.rikkahub.focus.LockScreenConfigStore.ensureImagesDir(ctx)
    val c = me.rerere.rikkahub.focus.LockScreenConfigStore.read(ctx)
    return buildJsonObject {
        put("ok", true)
        put("active", me.rerere.rikkahub.focus.LockScreenConfigStore.isLockActive(ctx))
        put("config", kotlinx.serialization.json.Json.parseToJsonElement(lockscreenConfigJson(c)))
        put("workspace_path", me.rerere.rikkahub.focus.LockScreenConfigStore.WORKSPACE_PATH)
        put("images_path", me.rerere.rikkahub.focus.LockScreenConfigStore.WORKSPACE_IMAGES_PATH)
        put("background_exists", me.rerere.rikkahub.focus.LockScreenConfigStore.backgroundFile(ctx, c) != null)
    }.toString()
}
