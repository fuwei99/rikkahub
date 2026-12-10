package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.agent.AgentInboxStore
import me.rerere.rikkahub.data.ai.agent.AgentMessageKind
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.SupervisionEvent
import me.rerere.rikkahub.data.model.SupervisionEventFactory
import me.rerere.rikkahub.data.model.normalizeLockedPath
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "SupervisionLock"

/** 申诉材料在收件箱里的来源标记（开放枚举，见 AgentInboxSource）。 */
private const val INBOX_SOURCE_SUPERVISION = "supervision"

/**
 * 监督锁的落地协调器（PLAN_SUPERVISION_ADMIN_TOOL §5 / §9.6）。
 *
 * 为什么不把倒计时写在工具 `execute` 里：工具调用是同步返回的，agent 在等结果，
 * 里头 `delay(120_000)` 等于把整条生成挂在申诉窗口上（还会撞上工具超时）。
 * 所以工具只负责 [requestConversationLock] / [requestPathLock] 登记一笔，
 * 真正写配置由本类在「倒计时走完」或「用户操作」之后执行。
 *
 * 三条铁律（都是踩过的坑）：
 * 1. **落锁不依赖 LLM 往返**：超时、点 ❌、提交申诉，三种结局一律落锁。
 *    申诉正文只是投进发起 agent 的收件箱，解锁是它后续的二次动作。
 * 2. **无人值守也要生效**：schedule agent 发起时不弹窗（showDialog=false），
 *    倒计时照走，走完自动落锁。
 * 3. **加锁走普通 update**：Gate 的锁集合并集本来就放行加锁；
 *    只有解锁才需要 AdminBypass（见 [SettingsStore.updateSupervisionByAdmin]）。
 */
class SupervisionLockCoordinator(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val eventBus: AppEventBus,
    private val agentInboxStore: AgentInboxStore,
) {

    private data class PendingAppeal(
        val appealId: String,
        val target: LockTarget,
        val reason: String,
        /** 申诉正文的收件对话。null = 没有落点（外部调用方没给），正文直接丢弃。 */
        val initiatorConversationId: Uuid?,
        val targetLabel: String,
        val showDialog: Boolean,
        /** 到期时刻（epoch ms），0 = 不设上限（锁到本次时段结束）。见 SupervisionEvent.expireAt */
        val expireAt: Long = 0L,
        var deadlineAt: Long,
        var extensionsLeft: Int,
        val extensionSeconds: Int,
        var job: Job? = null,
    )

    private sealed interface LockTarget {
        data class Conversation(val id: Uuid) : LockTarget
        data class Path(val prefix: String) : LockTarget
    }

    private val pending = ConcurrentHashMap<String, PendingAppeal>()

    /** 结果描述，回给工具让 agent 知道是「已锁」还是「倒计时中」。 */
    data class LockRequestResult(
        val locked: Boolean,
        val appealId: String?,
        val deadlineAt: Long,
        val message: String,
    )

    suspend fun requestConversationLock(
        conversationId: Uuid,
        reason: String,
        initiatorConversationId: Uuid?,
        showDialog: Boolean,
        expireAt: Long = 0L,
    ): LockRequestResult = request(
        target = LockTarget.Conversation(conversationId),
        targetLabel = "对话 ${conversationId.toString().take(8)}…",
        reason = reason,
        initiatorConversationId = initiatorConversationId,
        showDialog = showDialog,
        expireAt = expireAt,
    )

    suspend fun requestPathLock(
        path: String,
        reason: String,
        initiatorConversationId: Uuid?,
        showDialog: Boolean,
        expireAt: Long = 0L,
    ): LockRequestResult {
        val normalized = normalizeLockedPath(path)
            ?: return LockRequestResult(
                locked = false,
                appealId = null,
                deadlineAt = 0L,
                message = "path must be an absolute rootfs path prefix",
            )
        return request(
            target = LockTarget.Path(normalized),
            targetLabel = "路径 $normalized",
            reason = reason,
            initiatorConversationId = initiatorConversationId,
            showDialog = showDialog,
            expireAt = expireAt,
        )
    }

    private suspend fun request(
        target: LockTarget,
        targetLabel: String,
        reason: String,
        initiatorConversationId: Uuid?,
        showDialog: Boolean,
        expireAt: Long = 0L,
    ): LockRequestResult {
        val sup = settingsStore.settingsFlow.value.supervision
        val countdown = sup.appealCountdownSeconds
        // 0 = 不给申诉机会，直接锁（用户自己在监督设置页调成 0 的，尊重它）
        if (countdown <= 0) {
            applyLock(target, reason, expireAt)
            return LockRequestResult(
                locked = true,
                appealId = null,
                deadlineAt = 0L,
                message = "已立即锁定（申诉倒计时被配置为 0）。",
            )
        }

        val appealId = Uuid.random().toString()
        val appeal = PendingAppeal(
            appealId = appealId,
            target = target,
            reason = reason,
            initiatorConversationId = initiatorConversationId,
            targetLabel = targetLabel,
            showDialog = showDialog,
            expireAt = expireAt,
            deadlineAt = System.currentTimeMillis() + countdown * 1000L,
            extensionsLeft = sup.appealMaxExtensions.coerceAtLeast(0),
            extensionSeconds = sup.appealExtensionSeconds.coerceAtLeast(0),
        )
        pending[appealId] = appeal
        emitPending(appeal)
        appeal.job = appScope.launch {
            // 睡到截止：期间 extendAppeal 可能把 deadlineAt 推后，所以循环重算
            while (true) {
                val left = appeal.deadlineAt - System.currentTimeMillis()
                if (left <= 0L) break
                delay(left)
            }
            // 超时兜底：人没理它（或压根没界面）也照样落锁
            finish(appealId, appealText = "")
        }
        return LockRequestResult(
            locked = false,
            appealId = appealId,
            deadlineAt = appeal.deadlineAt,
            message = "已通知用户，${countdown}s 倒计时结束后自动锁定（超时 / 拒绝 / 提交申诉都会落锁）。" +
                "若用户提交了申诉，正文会进你的收件箱，你可以再决定是否 unlock。",
        )
    }

    /** 「再给一会儿」：仅剩余次数 > 0 时有效。 */
    fun extendAppeal(appealId: String) {
        val appeal = pending[appealId] ?: return
        if (appeal.extensionsLeft <= 0) return
        appeal.extensionsLeft -= 1
        appeal.deadlineAt += appeal.extensionSeconds * 1000L
        appScope.launch { emitPending(appeal) }
    }

    /**
     * 撤销某目标上所有**还没落锁**的申诉倒计时。解锁时必须先调它。
     *
     * 坑（2026-12-10 实测）：锁定进入申诉倒计时（缓刑期）时，`unlock_*` 只产生一条
     * UNLOCK 事件，**完全没碰 pending map** —— 那颗「睡到 deadlineAt 再 applyLock」的
     * job 还挂着。倒计时走完 → 又 append 一条 LOCK 事件 → 事件日志 fold 后一条覆盖
     * 前一条 → 用户明明在缓刑期内解锁了，到点照样被锁死。
     *
     * 所以解锁 = 拆锁 + 拆倒计时：remove pending、cancel job、发 Resolved 让申诉弹窗收起。
     *
     * @return 被撤销的申诉条数（0 = 本来就没有待落锁的申诉）
     */
    fun cancelPendingConversationLock(conversationId: Uuid): Int =
        cancelPending(LockTarget.Conversation(conversationId))

    fun cancelPendingPathLock(path: String): Int =
        normalizeLockedPath(path)?.let { cancelPending(LockTarget.Path(it)) } ?: 0

    private fun cancelPending(target: LockTarget): Int {
        val hits = pending.values.filter { it.target == target }
        if (hits.isEmpty()) return 0
        hits.forEach {
            pending.remove(it.appealId)
            it.job?.cancel()
        }
        appScope.launch {
            hits.forEach { eventBus.emit(AppEvent.SupervisionAppealResolved(it.appealId)) }
        }
        Log.i(TAG, "cancelPending: $target 撤销 ${hits.size} 条待落锁申诉")
        return hits.size
    }

    /**
     * 用户处理完了：提交申诉（[appealText] 非空）或直接拒绝（空串）。
     * 两种情况都**立即落锁**——申诉不是否决权。
     */
    fun resolveAppeal(appealId: String, appealText: String) {
        appScope.launch { finish(appealId, appealText) }
    }

    private suspend fun finish(appealId: String, appealText: String) {
        // remove 保证同一 appeal 只落锁一次（超时 job 与用户操作会撞车）
        val appeal = pending.remove(appealId) ?: return
        // 别把自己掐死。
        //
        // 超时兜底这条路上，finish 就跑在 appeal.job 自己身上（见 request() 里那个
        // launch）。原来这里无脑 cancel，等于让当前协程在**自己内部**进入 cancelling：
        // 紧接着 applyLock 里的 suspend 调用（落盘 dataStore.edit）就撞
        // CancellationException，finish 半路夭折 —— 锁没落，
        // AppEvent.SupervisionAppealResolved 也从没发出去。
        // 现象就是：倒计时走完了，申诉弹窗还永久挂在屏幕上。
        //
        // 用户主动 resolve / 点「知道了」走的是另一个协程，job !== self，照常取消。
        val selfJob = currentCoroutineContext()[Job]
        if (appeal.job != null && appeal.job !== selfJob) {
            appeal.job?.cancel()
        }
        applyLock(appeal.target, appeal.reason, appeal.expireAt)
        if (appealText.isNotBlank()) {
            // 申诉落点 = **发起方会话**。但如果那个会话本身此刻正被锁着，正文就是扔进黑洞：
            // - 自锁：本对话把对话自己锁死（「我在这学，你别聊了」）；
            // - 设备桥：RemoteToolRegistry.resolveInitiator 在调用方没给 conversation_id 时
            //   直接把发起方默认成**被锁的那个会话**。
            // 两种情况下用户根本打不开那个会话，看不到收件箱。直接丢弃，别留一条
            // 「申诉已投递」的假记录。
            //
            // 2026-10-05 增补：外部调用方（设备桥 / 脚本）**可以根本不给落点**，此时
            // initiatorConversationId 就是 null —— 同样丢弃。锁已经落了，弹窗也弹过了，
            // 只是没人可收这条正文；比强迫调用方编一个 conversation_id 合理。
            val initiator = appeal.initiatorConversationId
            if (initiator == null) {
                Log.i(TAG, "appeal text dropped: caller provided no initiator conversation")
            } else {
                val lockedTarget = (appeal.target as? LockTarget.Conversation)?.id
                val initiatorLocked = initiator == lockedTarget ||
                    initiator in settingsStore.settingsFlow.value.supervision.lockedConversationIds
                if (initiatorLocked) {
                    Log.i(TAG, "appeal text dropped: initiator conversation $initiator is locked")
                } else {
                    runCatching {
                        agentInboxStore.enqueue(
                            target = initiator,
                            body = "用户对「${appeal.targetLabel}」的锁定提出申诉：\n$appealText\n\n" +
                                "（锁已生效。你可以用 supervision_admin 的 unlock_* 撤销，也可以驳回。）",
                            kind = AgentMessageKind.REPORT,
                            source = INBOX_SOURCE_SUPERVISION,
                        )
                    }.onFailure { Log.w(TAG, "failed to deliver appeal text", it) }
                }
            }
        }
        eventBus.emit(AppEvent.SupervisionAppealResolved(appealId))
    }

    /**
     * 真正把锁写进事件日志。
     *
     * @param reason 发起方给的理由。**必须传** —— 以前这里写死成
     *   `"锁定 $targetKey"`，于是监督事件历史里 195 条锁清一色是
     *   「锁定 /workspace/xxx」这种废话，谁也看不出当初为什么锁。
     *   调用方（工具 / 查岗任务）写的那句理由只进了申诉弹窗，从没落盘。
     */
    private suspend fun applyLock(target: LockTarget, reason: String = "", expireAt: Long = 0L) {
        // 阶段 B（v2 §3.2）：上锁也必须走事件，不能再裸写锁集合。
        //
        // 原因不是「上锁需要授权」（加严方向本来就放行），而是**一致性**：
        // 锁态现在由事件日志 fold 决定。如果上锁裸写集合、解锁产生事件，
        // 那么下一次 applyEventLog 会用 fold 结果整体覆盖锁集合，
        // 裸写进去的那把锁**压根不在日志里 → 当场被抹掉**，锁了等于没锁。
        //
        // 加严方向的事件由任何 actor 都能产生（产生层只拦 isRelaxing），
        // 所以这里不需要任何 bypass 或授权参数。
        val (kind, targetKey) = when (target) {
            is LockTarget.Conversation ->
                SupervisionEvent.Kind.LOCK_CONVERSATION to target.id.toString()

            is LockTarget.Path ->
                SupervisionEvent.Kind.LOCK_PATH to target.prefix
        }
        settingsStore.appendSupervisionEvent(
            kind = kind,
            target = targetKey,
            authority = SupervisionEventFactory.Authority(
                // 锁是由监督侧（守门员工具或查岗任务）发起的。加严方向不校验 actor，
                // 统一记 GRANTOR 只影响事件历史 UI 的展示文案。
                actor = SupervisionEvent.Actor.GRANTOR,
            ),
            // 没给理由时兜底成一句能看的；给了就原样落盘，别覆盖成废话
            reason = reason.trim().ifEmpty { "锁定 $targetKey" },
            // 0 = 不设上限，锁到本次监督时段结束（原行为）
            expireAt = expireAt,
        ).onFailure { e ->
            // 上锁失败几乎只可能是「当前不在监督时段」（NotInWindow）。
            // 这不是错误：锁本身只在时段内生效，时段外产生事件没有意义。
            Log.i(TAG, "lock event not created: ${e.message}")
        }
    }

    private suspend fun emitPending(appeal: PendingAppeal) {
        eventBus.emit(
            AppEvent.SupervisionAppealPending(
                appealId = appeal.appealId,
                initiatorConversationId = appeal.initiatorConversationId,
                targetLabel = appeal.targetLabel,
                reason = appeal.reason,
                deadlineAt = appeal.deadlineAt,
                extensionsLeft = appeal.extensionsLeft,
                extensionSeconds = appeal.extensionSeconds,
                showDialog = appeal.showDialog,
            )
        )
    }
}
