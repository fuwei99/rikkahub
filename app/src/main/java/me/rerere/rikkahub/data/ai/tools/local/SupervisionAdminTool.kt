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
import me.rerere.rikkahub.data.datastore.SettingsJsonExchange
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.PendingUnlock
import me.rerere.rikkahub.data.model.SupervisionEvent
import me.rerere.rikkahub.data.model.SupervisionEventFactory
import me.rerere.rikkahub.data.model.isActiveNow
import me.rerere.rikkahub.data.model.isUnlockStale
import me.rerere.rikkahub.data.model.normalizeLockedPath
import me.rerere.rikkahub.focus.FocusPolicyEngine
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

/** 稳定工具名，供 ChatService 识别并豁免于本地工具过滤器。 */
const val SUPERVISION_ADMIN_TOOL_NAME = "supervision_admin"

/**
 * `setting-json/` 在**工作区 rootfs 里**的路径。
 *
 * 2026-08-20：export/import 原先回的是 `File.absolutePath`，即
 * `/storage/emulated/0/Android/data/me.rerere.rikkahub/files/setting-json` —— 那是 Android 侧
 * 的真实路径，而 agent 手上只有 workspace 文件工具，它们看到的是 proot 里的挂载点。
 * 照着回参去 read/edit 一律 "File does not exist"，每次改配置都要先撞一次墙再自己换路径。
 *
 * 应用 files 目录固定 bind 到 `/rikkahub-data`（见 MemoryGraphDebugLog / AiWireLog 等注释），
 * 所以这里直接写成挂载路径：回参与 description 都只暴露 agent 真正能用的那一个地址。
 */
const val SETTING_JSON_MOUNT_DIR = "/rikkahub-data/${SettingsJsonExchange.DIR_NAME}"

/**
 * 监督管理工具（PLAN_SUPERVISION_ADMIN_TOOL）。
 *
 * 2026-08-18：原独立工具 `supervision_request_unlock` 已并入本工具的
 * [ACTION_REQUEST_UNLOCK] action。理由：那个工具**没有任何开关**，只要
 * 「守门员助手 + 监督时段」就自动挂载，约 900 字符的 description 每轮硬注入；
 * 而两者身份门槛本来就完全一致（都要求 `assistantId == unlockGrantorAssistantId`），
 * 没必要占两个工具位。合并后一律**默认关闭**，用户在助手本地工具页手动开
 * （监督期内 Gate 对这一位开了例外，所以随时能开，见 SupervisionGate 洞①）。
 *
 * ⚠️ 代价（天赢 2026-08-18 拍的方案 B）：开关关着时监督期内**没有**申请解锁的
 * 通道，得先去助手设置里把这个工具打开。不做「精简模式自动兜底」。
 *
 * 挂载条件（满足任一路径即可）：
 * 1. `assistantId == supervision.unlockGrantorAssistantId`（守门员）——全部 action；
 * 2. `templateId in supervision.adminScheduleAgentIds`（定时任务白名单）——只允许**加锁**类
 *    action，且不带 AdminBypass（只能收紧，不能松绑）。
 *
 * 为什么没有 read_config / write_config：设置本来就落在 `setting-json/` 的 json 文件里，
 * agent 用 workspace 的 read / write / edit 直接改文件即可，再包一层 JSON action
 * 是重复造 API。本工具在配置方面唯一的职责是**把文件与内存状态对上**，
 * 即 export / import 两下，逻辑与「偏好设置 → 数据与备份」的两个按钮完全一致
 * （同一个 [SettingsJsonExchange] 实例，不另写一套）。
 *
 * @param assistantId 当前对话使用的助手 id。
 * @param scheduleTemplateId 当前对话若为 schedule agent 会话，则为其模板 id；否则 null。
 */
internal fun buildSupervisionAdminTool(
    settingsStore: SettingsStore,
    settingsJsonExchange: SettingsJsonExchange,
    lockCoordinator: SupervisionLockCoordinator,
    /**
     * 申诉落点（发起方会话）。**可为 null**（2026-10-05）：设备桥/外部调用方可以不提供，
     * 此时锁照落、申诉弹窗照弹，只是申诉正文没有收件人会被丢弃。
     */
    conversationId: Uuid?,
    assistantId: Uuid,
    scheduleTemplateId: String?,
): Tool? {
    val settings = settingsStore.settingsFlow.value
    val sup = settings.supervision

    val isGrantor = sup.unlockGrantorAssistantId != null && sup.unlockGrantorAssistantId == assistantId
    val isAdminSchedule = scheduleTemplateId != null && scheduleTemplateId in sup.adminScheduleAgentIds
    // 两条身份路径都不满足 → 不挂载（开关开着也没用，这是「双重门」的第二道）
    if (!isGrantor && !isAdminSchedule) return null

    // request_unlock 的可用条件沿用原 SupervisionUnlockTool 的三条判断：
    // 监督期内 + 守门员 + 没有正在处理的申请（过期的已批准记录要跳过，否则解锁一次后永久不可用）。
    // 不满足时**不放进 enum**，省掉模型无意义的尝试和这段 schema 的 token。
    val activePending = sup.pendingUnlock?.takeUnless { sup.isUnlockStale() }
    val canRequestUnlock = isGrantor && sup.isActiveNow() && (
        activePending == null ||
            activePending.status == PendingUnlock.Status.REJECTED ||
            activePending.status == PendingUnlock.Status.CANCELLED
        )

    val allowedActions = when {
        isGrantor && canRequestUnlock -> GRANTOR_ACTIONS + ACTION_REQUEST_UNLOCK
        isGrantor -> GRANTOR_ACTIONS
        else -> SCHEDULE_ACTIONS
    }

    // 单独拼好再插进 description：raw string 里套 raw string 虽然编得过，
    // 但可读性差且容易再踩 42f4ddfe 那种注释/引号事故。
    val unlockSection = if (!canRequestUnlock) "" else "\n\n" + """
        `request_unlock` is the OPPOSITE direction, and the user's only escape hatch.
        Use it ONLY for a genuinely urgent, time-sensitive real-world emergency — not
        "I want to code / browse / play". Push back and demand a reason first. It does not
        unlock anything by itself: it registers a request, starts a ${sup.cooldownMinutes}-minute
        cooldown, and the user must still confirm in the UI. If you refuse, just say so
        without calling the tool.
    """.trimIndent()

    return Tool(
        name = SUPERVISION_ADMIN_TOOL_NAME,
        description = """
            Administer the focus-supervision lock on THIS DEVICE. You are the designated
            supervisor; the user cannot undo these actions from the UI while a supervision
            window is active (they can only appeal, which routes back to you).

            Available actions: ${allowedActions.joinToString(", ")}

            Editing supervision config is a THREE-step dance, do not skip step 1:
              1. `export_settings`  — flush in-memory settings to $SETTING_JSON_MOUNT_DIR/*.json
              2. edit the file with workspace_edit_file
                 (e.g. $SETTING_JSON_MOUNT_DIR/supervision.json)
              3. `import_settings`  — load the files back and sync to other devices

            Always address these files through the workspace mount path
            `$SETTING_JSON_MOUNT_DIR`. The on-device absolute path under
            /storage/emulated/0/... is NOT reachable from the workspace file tools.

            Skipping step 1 means the files may be a stale snapshot, and step 3 would then
            silently revert everything the user changed in the UI since the last export.

            Locks (`lock_conversation` / `lock_path`) only take effect **inside supervision
            windows**; outside them everything is unlocked again. Locking is immediate and
            does not wait for the user's consent: the appeal dialog is a courtesy, not a veto.
            The lock lands when the countdown ends, when the user refuses, or when the user
            files an appeal — all three. An appeal text is delivered to your inbox afterwards;
            deciding whether to `unlock_*` is a separate, later call.

            `expire_at` (optional, lock actions only) sets an ABSOLUTE deadline for the lock.
            Leave it empty and the lock lives until the end of the current **supervision day**
            (a day rolls over at 06:00 local, and one supervision day covers every study block
            plus the short class breaks and the lunch break in between). So a lock taken at
            08:35 is still in force at 21:00 the same day — it no longer dies at the 09:50
            class break. Pass e.g. `30m` / `15:00` / `2026-09-19 15:00` to pin an exact
            deadline instead. Either way the lock is only actually enforced while some
            supervision window is active; outside all windows nothing is blocked.

            Focus lock actions control the on-device AccessibilityService. The service must
            first be enabled by the user in Android settings. Phase 1 supports the HOME-action
            interceptor and temporary package grants; overlay UI is intentionally not enabled yet.

            `enforce_blackout` is the physical punish button: it immediately locks the screen
            via device-admin lockNow() and re-locks on every unlock for `duration_seconds`
            (default 3600, max 86400). The absolute deadline is persisted to
            focus_lock.json runtime.cooldownUntil AND SharedPreferences — rebooting or
            killing the app mid-blackout does NOT skip it; on boot the remaining time is
            restored. `cancel_blackout` ends it early. This is independent of supervision
            windows (works 24/7) and does NOT require the accessibility service, only
            device-admin permission. Use it for serious violations, not for trivial stuff.
        """.trimIndent() + unlockSection,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(allowedActions.map { JsonPrimitive(it) }))
                        put(
                            "description",
                            "export_settings: dump settings to $SETTING_JSON_MOUNT_DIR/. " +
                                "import_settings: apply $SETTING_JSON_MOUNT_DIR/ back into the app (bypasses the " +
                                "\"only stricter\" gate) and sync. " +
                                "lock_conversation / unlock_conversation: block sending in one conversation " +
                                "during supervision windows. " +
                                "lock_path / unlock_path: block workspace file tools under a rootfs path prefix." +
                                if (canRequestUnlock) {
                                    " request_unlock: ask to end the whole supervision window early " +
                                        "(cooldown + user confirmation; requires reason)."
                                } else {
                                    ""
                                },
                        )
                    })
                    put("conversation_id", buildJsonObject {
                        put("type", "string")
                        put("description", "Target conversation uuid, for lock_conversation / unlock_conversation.")
                    })
                    put("expire_at", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "OPTIONAL absolute deadline, for lock_conversation / lock_path only. " +
                                "Empty (default) = the lock lives until the end of the current " +
                                "supervision day (rolls over at 06:00 local; covers every study block " +
                                "and the class breaks / lunch break in between), so it no longer dies " +
                                "at the next class break. Set it to pin an exact deadline instead. " +
                                "Accepted: '30m' / '2h' / '90s' (relative), " +
                                "'15:00' (today, or tomorrow if already past), '2026-09-19 15:00', " +
                                "or 13-digit epoch millis. Must be in the future. " +
                                "Either way the lock is only enforced while a supervision window is active.",
                        )
                    })
                    put("path", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Absolute rootfs path prefix, for lock_path / unlock_path (e.g. /workspace/projects). " +
                                "Everything under it is blocked during supervision windows.",
                        )
                    })
                    put("reason", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Short reason shown to the user in the supervision settings page. " +
                                "REQUIRED for request_unlock (1-2 sentences, shown during confirmation).",
                        )
                    })
                    put("active", buildJsonObject {
                        put("type", "boolean")
                        put("description", "New physical focus-lock state for set_focus_lock_state.")
                    })
                    put("package", buildJsonObject {
                        put("type", "string")
                        put("description", "Android package name for grant_temporary_whitelist.")
                    })
                    put("duration_minutes", buildJsonObject {
                        put("type", "integer")
                        put("description", "Temporary whitelist duration; must be greater than zero.")
                    })
                    put("duration_seconds", buildJsonObject {
                        put("type", "integer")
                        put("description", "enforce_blackout 的冷静期秒数。1..86400，默认 3600（1小时）。" +
                            "截止时刻落盘，重启/关机只要没到期就继续回锁。")
                    })
                },
                required = listOf("action"),
            )
        },
        execute = { args ->
            val params = args.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val reason = params["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val active = params["active"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
            val packageName = params["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val durationMinutes = params["duration_minutes"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val durationSeconds = params["duration_seconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L

            val result: Map<String, Any?> = when {
                action !in allowedActions -> mapOf(
                    "success" to false,
                    "error" to "action must be one of ${allowedActions.joinToString(", ")}",
                )

                action == ACTION_EXPORT -> {
                    val exported = settingsJsonExchange.exportAll()
                    mapOf(
                        "success" to true,
                        "dir" to SETTING_JSON_MOUNT_DIR,
                        "files" to exported.file.listFilesSummary(),
                        "next" to "Edit the json files under $SETTING_JSON_MOUNT_DIR, then call import_settings.",
                    )
                }

                action == ACTION_IMPORT -> {
                    // adminBypass=true：只有这条路径允许「减弱」监督配置
                    settingsJsonExchange.importAllAndSync(adminBypass = true)
                    mapOf(
                        "success" to true,
                        "dir" to SETTING_JSON_MOUNT_DIR,
                        "message" to "已应用 setting-json/ 并进入同步队列（本次绕过了「只许加强」闸门）。",
                    )
                }

                action == ACTION_SET_FOCUS_LOCK_STATE -> {
                    when {
                        active == null -> mapOf(
                            "success" to false,
                            "error" to "active is required and must be a boolean",
                        )
                        !isGrantor && !active -> mapOf(
                            "success" to false,
                            "error" to "schedule agents may only enable the physical focus lock",
                        )
                        else -> {
                            FocusPolicyEngine.setLockActive(active)
                            // 回读真实生效状态，别只报意图（2026-08-19/20 两个 bug 的共同教训）。
                            buildMap<String, Any?> {
                                put("success", FocusPolicyEngine.isLockActive == active)
                                putAll(FocusPolicyEngine.diagnosticsSnapshot())
                                put(
                                    "note",
                                    "已写入并回读实际状态。若 is_lock_active 与请求不一致，说明被设置流或熔断改写。",
                                )
                            }
                        }
                    }
                }

                action == ACTION_GET_FOCUS_STATUS -> buildMap<String, Any?> {
                    put("success", true)
                    putAll(FocusPolicyEngine.diagnosticsSnapshot())
                    // 2026-10-05：白名单不再是引擎常量，改成报告**生效**的那一份
                    put("effective_whitelist", FocusPolicyEngine.effectiveWhitelist().toList())
                    put("blocked_packages", settingsStore.settingsFlow.value.focusLock.blockedPackages.toList())
                    put("never_block_packages", settingsStore.settingsFlow.value.focusLock.neverBlockPackages.toList())
                    put("temporary_whitelist", FocusPolicyEngine.temporaryWhiteListSnapshot())
                    put("temporary_blacklist", FocusPolicyEngine.temporaryBlackListSnapshot())
                    put(
                        "note",
                        "mode=whitelist 时只有白名单在说话（黑名单失效），mode=blacklist 时反之；" +
                            "never_block_packages 是两种模式都放行的保险丝。" +
                            "last_resolved_foreground / recent_decisions 反映实际判定结果，可用于排查误拦。",
                    )
                }

                action == ACTION_ENFORCE_BLACKOUT -> {
                    val durationMs = (durationSeconds * 1000L)
                        .coerceIn(1L, me.rerere.rikkahub.focus.CooldownScreenLock.MAX_COOLDOWN_MILLIS)
                    val screenLocked = FocusPolicyEngine.enforceBlackout(durationMs)
                    buildMap<String, Any?> {
                        put("success", true)
                        put("action", "enforce_blackout")
                        put("duration_seconds", durationMs / 1000L)
                        put("cooldown_until", FocusPolicyEngine.diagnosticsSnapshot()["cooldown_until"])
                        put("screen_locked", screenLocked)
                        put(
                            "note",
                            "已落盘：截止时刻在 focus_lock.json runtime.cooldownUntil。" +
                                if (!screenLocked) "（设备管理权限未激活，锁屏未生效 —— 去权限管理里开设备管理权限）" else "",
                        )
                    }
                }

                action == ACTION_CANCEL_BLACKOUT -> {
                    FocusPolicyEngine.cancelBlackout()
                    mapOf(
                        "success" to true,
                        "action" to "cancel_blackout",
                        "note" to "冷静期已清除，focus_lock.json runtime.cooldownUntil 归零。",
                    )
                }

                action == ACTION_GRANT_TEMPORARY_WHITELIST -> {
                    if (!isGrantor) {
                        mapOf("success" to false, "error" to "only the designated supervisor may grant temporary access")
                    } else if (packageName.isBlank() || durationMinutes <= 0) {
                        mapOf("success" to false, "error" to "package and positive duration_minutes are required")
                    } else {
                        val granted = FocusPolicyEngine.grantTemporary(packageName, durationMinutes)
                        mapOf(
                            "success" to granted,
                            "package" to packageName,
                            "duration_minutes" to durationMinutes,
                        )
                    }
                }

                action == ACTION_GRANT_TEMPORARY_BLACKLIST -> {
                    // 临时黑名单（2026-10-05）：从现在起 N 分钟拦掉这个包。
                    // 与上一个的关键差别：**不受监督时段约束** —— 授完立刻生效，
                    // 时段外也会把锁抬起来（见 FocusPolicyEngine.refreshLockState）。
                    // 只在 mode=blacklist 下真的拦人；白名单模式下白名单说话，它会被忽略。
                    if (!isGrantor) {
                        mapOf("success" to false, "error" to "only the designated supervisor may grant temporary blocks")
                    } else if (packageName.isBlank() || durationMinutes <= 0) {
                        mapOf("success" to false, "error" to "package and positive duration_minutes are required")
                    } else {
                        val granted = FocusPolicyEngine.grantTemporaryBlock(packageName, durationMinutes)
                        mapOf(
                            "success" to granted,
                            "package" to packageName,
                            "duration_minutes" to durationMinutes,
                            "mode" to settingsStore.settingsFlow.value.focusLock.mode.name,
                        )
                    }
                }

                action == ACTION_REQUEST_UNLOCK -> {
                    // 原 supervision_request_unlock 的逻辑整体搬过来（2026-08-18 合并）。
                    // 注意重新读一遍 settings：工具是在生成开始时构造的，等到真正 execute
                    // 可能已经过了几十秒，中间用户可能自己动过监督配置。
                    val fresh = settingsStore.settingsFlow.value
                    val freshSup = fresh.supervision
                    val freshPending = freshSup.pendingUnlock?.takeUnless { freshSup.isUnlockStale() }
                    when {
                        reason.isBlank() -> mapOf(
                            "success" to false,
                            "error" to "reason is required and must not be empty",
                        )

                        !freshSup.isActiveNow() -> mapOf(
                            "success" to false,
                            "error" to "not inside a supervision window right now; nothing to unlock",
                        )

                        freshPending != null &&
                            freshPending.status != PendingUnlock.Status.REJECTED &&
                            freshPending.status != PendingUnlock.Status.CANCELLED -> mapOf(
                            "success" to false,
                            "error" to "an unlock request is already ${freshPending.status}; " +
                                "wait for it instead of filing another",
                        )

                        else -> {
                            val now = System.currentTimeMillis()
                            val cooldownMs = freshSup.cooldownMinutes.coerceAtLeast(0) * 60_000L
                            val pending = PendingUnlock(
                                requestedAt = now,
                                expiresAt = now + cooldownMs,
                                reason = reason,
                                grantedByAssistantId = assistantId,
                                conversationId = conversationId,
                                status = PendingUnlock.Status.PENDING,
                            )
                            // 走普通 update 而非 updateSupervisionByAdmin：pendingUnlock 从
                            // null→PENDING 是 Gate 显式放行的合法迁移（sanitizePendingUnlock），
                            // 不该借 AdminBypass 的道 —— 那会顺手把别的字段也放开。
                            settingsStore.update(
                                fresh.copy(supervision = freshSup.copy(pendingUnlock = pending)),
                            )
                            mapOf(
                                "success" to true,
                                "status" to "pending",
                                "cooldown_minutes" to freshSup.cooldownMinutes,
                                "message" to "解锁请求已登记。冷却 ${freshSup.cooldownMinutes} 分钟后，" +
                                    "用户需要在「专注监督」设置里确认才会生效。",
                            )
                        }
                    }
                }

                action == ACTION_LOCK_CONVERSATION || action == ACTION_UNLOCK_CONVERSATION -> {
                    val target = params["conversation_id"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?.let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
                    // 到期时刻只有 lock_* 用得上；**解析失败必须当场报错**，
                    // 绝不能悄悄回落到默认值 —— 那会让用户以为锁到 15:00，实际提前开了。
                    val expireResult = parseExpireAt(
                        params["expire_at"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                    val expireAt = expireResult.getOrNull() ?: 0L
                    when {
                        target == null -> mapOf(
                            "success" to false,
                            "error" to "conversation_id is required and must be a valid uuid",
                        )
                        action == ACTION_LOCK_CONVERSATION && expireResult.isFailure -> mapOf(
                            "success" to false,
                            "error" to (expireResult.exceptionOrNull()?.message ?: "invalid expire_at"),
                        )
                        action == ACTION_LOCK_CONVERSATION -> {
                            // 上锁走协调器：先给用户一个申诉窗口（倒计时结束/拒绝/申诉都会落锁），
                            // 工具本身立即返回 —— 不能把整条生成挂在 120 秒倒计时上。
                            val outcome = lockCoordinator.requestConversationLock(
                                conversationId = target,
                                reason = reason,
                                initiatorConversationId = conversationId,
                                showDialog = !isAdminSchedule,
                                expireAt = expireAt,
                            )
                            mapOf(
                                "success" to true,
                                "locked" to outcome.locked,
                                "appeal_id" to outcome.appealId,
                                "deadline_at" to outcome.deadlineAt,
                                "expire_at" to expireAt,
                                "active_now" to settingsStore.settingsFlow.value.supervision.isActiveNow(),
                                "note" to (outcome.message +
                                    " 锁只在监督时段内生效；时段外一律放行。" +
                                    if (expireAt > 0L) {
                                        " 本次锁为绝对截止：将一直保持到 ${formatExpireAt(expireAt)}，" +
                                            "中途跨课间 / 午休 / 换小节都不会掉。"
                                    } else {
                                        " 未设 expire_at：锁到本监督日结束（本地 06:00 换日），" +
                                            "当天所有小节、课间、午休都不会掉。"
                                    }),
                            )
                        }

                        else -> {
                            val currentSup = settingsStore.settingsFlow.value.supervision
                            // 解锁前先拆掉还没落锁的申诉倒计时。不拆的话倒计时到点会再
                            // applyLock 一次，事件日志 fold 后 LOCK 覆盖 UNLOCK →
                            // 「缓刑期内解锁了，到点又被锁死」（2026-12-10 实测）。
                            val cancelledAppeals = lockCoordinator.cancelPendingConversationLock(target)
                            // 阶段 B（v2 §3.2）：解锁 = **产生一个 hlc 更大的事件**，
                            // 而不是「算出一个更弱的状态再 bypass 写下去」。
                            //
                            // 旧写法的病：推上云的是弱状态，对端 strengthenWith 的并集
                            // 没有减法，把锁原地加强回来并互相投喂 → 解不开（08-23 21:12）。
                            // 事件带 hlc，对端 fold 后锁真的开了。
                            val outcome = settingsStore.appendSupervisionEvent(
                                kind = SupervisionEvent.Kind.UNLOCK_CONVERSATION,
                                target = target.toString(),
                                authority = SupervisionEventFactory.Authority(
                                    actor = if (isAdminSchedule) {
                                        SupervisionEvent.Actor.SCHEDULE_AGENT
                                    } else {
                                        SupervisionEvent.Actor.GRANTOR
                                    },
                                    // 守门员经工具解锁属于已授权路径：工具本身的挂载条件
                                    // 已校验过「assistantId == unlockGrantorAssistantId」
                                    // （见文件头 §挂载规则），此处不再要求冷却确认。
                                    // 查岗 agent 走 SCHEDULE_AGENT，会被产生层直接拒绝。
                                    confirmedUnlock = !isAdminSchedule,
                                ),
                                reason = reason,
                            )
                            outcome.fold(
                                onSuccess = { event ->
                                    val now = settingsStore.settingsFlow.value.supervision
                                    mapOf(
                                        "success" to true,
                                        "locked_conversations" to now.lockedConversationIds.map { it.toString() },
                                        "active_now" to now.isActiveNow(),
                                        "event_id" to event.id,
                                        "cancelled_appeals" to cancelledAppeals,
                                        "note" to ("已解锁。本次解锁仅对当前监督时段生效，" +
                                            "下一个时段开始后恢复。" +
                                            if (reason.isNotBlank()) " 理由：$reason" else ""),
                                    )
                                },
                                onFailure = { e ->
                                    mapOf(
                                        "success" to false,
                                        "error" to (e.message ?: "解锁被拒绝"),
                                        "active_now" to currentSup.isActiveNow(),
                                    )
                                },
                            )
                        }
                    }
                }

                else -> {
                    // lock_path / unlock_path
                    val raw = params["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val normalized = normalizeLockedPath(raw)
                    val expireResult = parseExpireAt(
                        params["expire_at"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                    val expireAt = expireResult.getOrNull() ?: 0L
                    when {
                        normalized == null -> mapOf(
                            "success" to false,
                            "error" to "path must be an absolute rootfs path such as /workspace/projects " +
                                "(bare \"/\" is refused: it would lock the whole filesystem)",
                        )
                        action == ACTION_LOCK_PATH && expireResult.isFailure -> mapOf(
                            "success" to false,
                            "error" to (expireResult.exceptionOrNull()?.message ?: "invalid expire_at"),
                        )
                        action == ACTION_LOCK_PATH -> {
                            val outcome = lockCoordinator.requestPathLock(
                                path = normalized,
                                reason = reason,
                                initiatorConversationId = conversationId,
                                showDialog = !isAdminSchedule,
                                expireAt = expireAt,
                            )
                            mapOf(
                                "success" to true,
                                "locked" to outcome.locked,
                                "appeal_id" to outcome.appealId,
                                "deadline_at" to outcome.deadlineAt,
                                "expire_at" to expireAt,
                                "active_now" to settingsStore.settingsFlow.value.supervision.isActiveNow(),
                                "note" to (outcome.message +
                                    " 路径锁在监督时段内挡住指向该路径的 workspace 文件工具；" +
                                    "shell 只拒绝命令文本里显式引用该路径的调用，其余命令照跑。" +
                                    if (expireAt > 0L) {
                                        " 本次锁为绝对截止：将一直保持到 ${formatExpireAt(expireAt)}，" +
                                            "中途跨课间 / 午休 / 换小节都不会掉。"
                                    } else {
                                        " 未设 expire_at：锁到本监督日结束（本地 06:00 换日），" +
                                            "当天所有小节、课间、午休都不会掉。"
                                    }),
                            )
                        }

                        else -> {
                            val currentSup = settingsStore.settingsFlow.value.supervision
                            // 同上：解锁路径前先拆掉该前缀上还没落锁的申诉倒计时，
                            // 否则倒计时到点又 applyLock，fold 后把 UNLOCK 覆盖掉。
                            val cancelledAppeals = lockCoordinator.cancelPendingPathLock(normalized)
                            // 同上：改为产生 UNLOCK_PATH 事件。
                            //
                            // 注意 target 用 normalize 之后的路径：LOCK_PATH 事件存的也是
                            // normalize 后的值，fold 里做的是字符串集合增删，
                            // 两边不一致会导致「锁的是 /workspace/x/，解的是 /workspace/x」
                            // 这种解不掉的情况。
                            val outcome = settingsStore.appendSupervisionEvent(
                                kind = SupervisionEvent.Kind.UNLOCK_PATH,
                                target = normalized,
                                authority = SupervisionEventFactory.Authority(
                                    actor = if (isAdminSchedule) {
                                        SupervisionEvent.Actor.SCHEDULE_AGENT
                                    } else {
                                        SupervisionEvent.Actor.GRANTOR
                                    },
                                    confirmedUnlock = !isAdminSchedule,
                                ),
                                reason = reason,
                            )
                            outcome.fold(
                                onSuccess = { event ->
                                    val now = settingsStore.settingsFlow.value.supervision
                                    mapOf(
                                        "success" to true,
                                        "locked_paths" to now.lockedWorkspacePaths.toList(),
                                        "active_now" to now.isActiveNow(),
                                        "event_id" to event.id,
                                        "cancelled_appeals" to cancelledAppeals,
                                        "note" to ("已解锁路径。本次解锁仅对当前监督时段生效。" +
                                            if (reason.isNotBlank()) " 理由：$reason" else ""),
                                    )
                                },
                                onFailure = { e ->
                                    mapOf(
                                        "success" to false,
                                        "error" to (e.message ?: "解锁被拒绝"),
                                        "active_now" to currentSup.isActiveNow(),
                                    )
                                },
                            )
                        }
                    }
                }
            }

            listOf(UIMessagePart.Text(result.toJsonString()))
        },
    )
}

/**
 * 解析 `expire_at`。**故意比 [parseScheduledTime] 严格** ——
 * 那个解析器失败会悄悄回落到「10 分钟后」，对定时通知无所谓，
 * 但对锁来说「悄悄给个默认到期时刻」不可接受：用户以为锁到 15:00，
 * 实际 10 分钟后自己开了。所以这里失败一律报错。
 *
 * 接受格式：
 * - 空 / `0` / `never` / `permanent` / `forever` / `off` / `none` → 0（不设上限，锁到时段结束）
 * - `30m` / `2h` / `90s` → 相对现在
 * - `15:00` → 今天该时刻（已过则算明天）
 * - `2026-09-19 15:00` → 绝对时刻
 * - 13 位纯数字 → epoch 毫秒
 */
private fun parseExpireAt(raw: String): Result<Long> {
    val t = raw.trim()
    if (t.isEmpty()) return Result.success(0L)
    if (t.lowercase() in PERMANENT_TOKENS) return Result.success(0L)

    val now = System.currentTimeMillis()

    t.toLongOrNull()?.let { n ->
        return when {
            n <= 0L -> Result.success(0L)
            n >= 1_000_000_000_000L -> Result.success(n)
            else -> Result.failure(
                IllegalArgumentException(
                    "expire_at 纯数字必须是 epoch 毫秒（13 位）；相对时间请写 30m / 2h"
                )
            )
        }
    }

    Regex("""^(\d+)\s*([smh])$""", RegexOption.IGNORE_CASE).find(t)?.let { m ->
        val n = m.groupValues[1].toLongOrNull()
            ?: return Result.failure(IllegalArgumentException("expire_at 数字部分非法：$t"))
        val ms = when (m.groupValues[2].lowercase()) {
            "s" -> n * 1_000L
            "m" -> n * 60_000L
            else -> n * 3_600_000L
        }
        if (ms <= 0L) return Result.failure(IllegalArgumentException("expire_at 必须为正"))
        return Result.success(now + ms)
    }

    val zone = ZoneId.systemDefault()

    if (Regex("""^\d{1,2}:\d{2}$""").matches(t)) {
        val h = t.substringBefore(":").toIntOrNull()
        val m = t.substringAfter(":").toIntOrNull()
        if (h == null || m == null || h !in 0..23 || m !in 0..59) {
            return Result.failure(IllegalArgumentException("expire_at 时刻非法：$t"))
        }
        val today = LocalDate.now(zone).atTime(h, m)
        val todayMs = today.atZone(zone).toInstant().toEpochMilli()
        val target = if (todayMs <= now) today.plusDays(1) else today
        return Result.success(target.atZone(zone).toInstant().toEpochMilli())
    }

    return runCatching {
        LocalDateTime.parse(t, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
    }.fold(
        onSuccess = { Result.success(it) },
        onFailure = {
            Result.failure(
                IllegalArgumentException(
                    "expire_at 无法识别：$t（支持 30m / 2h / 15:00 / \"2026-09-19 15:00\" / epoch 毫秒 / 留空=不设上限）"
                )
            )
        },
    )
}

private val PERMANENT_TOKENS = setOf("0", "never", "permanent", "forever", "off", "none")

/** 给工具回参用的短时间格式 —— 别把 13 位 epoch 数字甩给模型看。 */
private fun formatExpireAt(ms: Long): String =
    Instant.ofEpochMilli(ms)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

private const val ACTION_EXPORT = "export_settings"
private const val ACTION_IMPORT = "import_settings"
private const val ACTION_LOCK_CONVERSATION = "lock_conversation"
private const val ACTION_UNLOCK_CONVERSATION = "unlock_conversation"
private const val ACTION_LOCK_PATH = "lock_path"
private const val ACTION_UNLOCK_PATH = "unlock_path"

/**
 * 申请提前结束整个监督时段（原独立工具 `supervision_request_unlock`，2026-08-18 并入）。
 *
 * 只在「守门员 + 监督期内 + 无进行中的申请」时进入 enum；不满足则整条 action 不存在，
 * 连 schema 都不生成。语义与旧工具一致：只登记 [PendingUnlock]，冷却结束后用户在 UI 确认。
 */
private const val ACTION_REQUEST_UNLOCK = "request_unlock"
private const val ACTION_SET_FOCUS_LOCK_STATE = "set_focus_lock_state"
private const val ACTION_GRANT_TEMPORARY_WHITELIST = "grant_temporary_whitelist"
private const val ACTION_GRANT_TEMPORARY_BLACKLIST = "grant_temporary_blacklist"
private const val ACTION_GET_FOCUS_STATUS = "get_focus_status"

/**
 * 强制执行一段黑屏冷静期（2026-12-10）：立即锁屏 + 时长内解锁即回锁。
 * 时长由调用方指定，截止时刻落盘（focus_lock.json runtime + SharedPreferences），
 * 防关机跳过。守门员与 admin 定时任务都可用。
 */
private const val ACTION_ENFORCE_BLACKOUT = "enforce_blackout"
private const val ACTION_CANCEL_BLACKOUT = "cancel_blackout"

/** 守门员：全部 action。 */
private val GRANTOR_ACTIONS = listOf(
    ACTION_EXPORT,
    ACTION_IMPORT,
    ACTION_LOCK_CONVERSATION,
    ACTION_UNLOCK_CONVERSATION,
    ACTION_LOCK_PATH,
    ACTION_UNLOCK_PATH,
    ACTION_SET_FOCUS_LOCK_STATE,
    ACTION_GRANT_TEMPORARY_WHITELIST,
    ACTION_GRANT_TEMPORARY_BLACKLIST,
    ACTION_GET_FOCUS_STATUS,
    ACTION_ENFORCE_BLACKOUT,
    ACTION_CANCEL_BLACKOUT,
)

/**
 * 定时任务白名单：**只许加锁**。
 *
 * 定时任务无人值守、被 prompt 注入骗到的风险最高，给它解锁 / 导入设置的权限
 * 等于把整套监督交给一个自动脚本（PLAN §1「允许增强（收紧配置）」）。
 */
private val SCHEDULE_ACTIONS = listOf(
    ACTION_LOCK_CONVERSATION,
    ACTION_LOCK_PATH,
    ACTION_SET_FOCUS_LOCK_STATE,
    ACTION_GET_FOCUS_STATUS,
    ACTION_ENFORCE_BLACKOUT,
    ACTION_CANCEL_BLACKOUT,
)

private fun File.listFilesSummary(): String =
    listFiles()
        ?.filter { it.isFile && it.name.endsWith(".json") }
        ?.sortedBy { it.name }
        ?.joinToString(", ") { "${it.name}(mtime=${it.lastModified()})" }
        .orEmpty()

private fun Map<String, Any?>.toJsonString(): String = buildJsonObject {
    this@toJsonString.forEach { (key, value) ->
        when (value) {
            null -> Unit
            is Boolean -> put(key, value)
            is Int -> put(key, value)
            is Long -> put(key, value)
            is List<*> -> put(key, JsonArray(value.map { JsonPrimitive(it?.toString().orEmpty()) }))
            else -> put(key, value.toString())
        }
    }
}.toString()
