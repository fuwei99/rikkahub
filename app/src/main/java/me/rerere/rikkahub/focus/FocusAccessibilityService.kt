package me.rerere.rikkahub.focus

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Captures window changes without a polling loop.
 *
 * 注意：这里**不做**锁机判定，包名解析与白名单判定全在 [FocusPolicyEngine]。
 * 事件的 packageName 只作为线索传下去——它可能是输入法、系统弹窗、Toast 的包名，
 * 直接拿来当前台应用会导致白名单失效（2026-08-20 bug）。
 *
 * 2026-12-10：同时作为 [AgentPhoneController] 的宿主 —— agent 通过该服务
 * dump UI 树 / 模拟点击。service 实例在 onServiceConnected 注册，
 * 这是系统级门槛（用户必须手动开启无障碍），工具层不再加二次确认。
 */
class FocusAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AgentPhoneController.attach(this)
        Log.i("FocusAccessibilityService", "onServiceConnected: AgentPhoneController attached")
    }

    override fun onDestroy() {
        AgentPhoneController.detach(this)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 操作录制：把用户操作事件喂给录制器（内部有 active 开关 + 去抖，开销极小）。
        ActionRecorder.onEvent(event)

        // 页面黑名单：检测到 RikkaHub 应用信息/权限页，立即锁死（防偷关权限）。
        // 走无障碍事件，毫秒级，不靠脚本轮询。
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            checkBlockedPage(event)
        }

        // 硬锁：锁机页 active 时，检测到前台不是锁机页/白名单 app 就把它拉回来。
        enforceLockScreen()

        val relevant = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (!relevant) return
        FocusPolicyEngine.handleWindowEvent(
            service = this,
            eventPackage = event.packageName?.toString().orEmpty(),
            eventClassName = event.className?.toString().orEmpty(),
        )
    }

    override fun onInterrupt() = Unit

    /**
     * 页面黑名单拦截：前台窗口命中 lock_screen.json.blockedPages 就锁死。
     *
     * 拦什么页面完全由 json 的 blockedPages 决定（包名/类名子串）。
     * 当前配置含无障碍设置页 = 连"改权限"的路一起封（防偷关到底）。
     * ⚠️ 代价：真丢了权限也进不去设置页自救，只能重启/ADB。用户已知悉并选了这个强度。
     * 命中后 ①拉起锁机页 ②递进黑屏(20/30/60s) ③记事件日志。节流 1s 防事件风暴。
     */
    private var lastBlockedPageAt = 0L
    private fun checkBlockedPage(event: AccessibilityEvent) {
        val now = System.currentTimeMillis()
        if (now - lastBlockedPageAt < 1000L) return
        val cfg = LockScreenConfigStore.read(this)
        if (cfg.blockedPages.isEmpty()) return

        val cls = event.className?.toString().orEmpty()
        val pkg = event.packageName?.toString().orEmpty()
        // 从真实前台窗口取包名+类名（比 event 更准，避免系统弹窗误判）。
        val fg = runCatching {
            val w = windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            val fgPkg = w?.root?.packageName?.toString().orEmpty()
            val fgCls = w?.root?.className?.toString().orEmpty()
            Pair(fgPkg.ifBlank { pkg }, fgCls.ifBlank { cls })
        }.getOrDefault(Pair(pkg, cls))

        // 匹配规则完全由 json 的 blockedPages 决定——包名或类名命中任意子串即拦。
        // 不硬编码任何"必须是设置app"的判断，AI 想屏蔽哪个页面就写哪个页面的特征串。
        val hay = "${fg.first} ${fg.second} $pkg $cls".lowercase()
        val hit = cfg.blockedPages.any { needle ->
            needle.isNotBlank() && hay.contains(needle.lowercase())
        }
        if (!hit) return

        lastBlockedPageAt = now
        val matchedNeedle = cfg.blockedPages.firstOrNull { it.isNotBlank() && hay.contains(it.lowercase()) }.orEmpty()
        android.util.Log.w("FocusAccessibilityService", "blocked page detected: $pkg/$cls (matched=$matchedNeedle)")
        // 写进持久事件日志（get_focus 的 recent_decisions / focus_events.log 都能看到）
        me.rerere.rikkahub.focus.FocusPolicyEngine.logFocusEvent(
            "blocked-page: pkg=$pkg cls=$cls matched=$matchedNeedle"
        )

        // 递进惩罚：2 分钟内第1次20s / 第2次30s / 第3次+60s（上限），记进 get_focus 日志。
        // baseline 取 json 的 blockedPageBlackoutSeconds（默认 20）。
        val baseline = cfg.blockedPageBlackoutSeconds.coerceIn(1L, 60L)
        val seconds = FocusPolicyEngine.escalatingBlockedPageBlackout(
            baseline, doBlackout = cfg.blackoutOnBlockedPage
        )

        // ① 临时激活锁机页：写 active=true + deadline=now+时长，让锁机页留住且到期自动解锁。
        LockScreenConfigStore.write(
            this,
            cfg.copy(active = true, deadline = now + seconds * 1000L)
        )
        runCatching {
            startActivity(
                Intent(this, me.rerere.rikkahub.ui.activity.LockScreenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        }

        // ② 黑屏已在 escalatingBlockedPageBlackout 里按 doBlackout 开关处理。
    }

    /**
     * 硬锁拉回（2026-12-10）：lock_screen.json active 时，如果前台既不是锁机页
     * 也不是白名单 app，就把 LockScreenActivity 拉回前台。防 HOME / 切 app 逃跑。
     * 节流到 800ms，避免事件风暴把系统按崩。
     */
    private var lastEnforceAt = 0L
    private fun enforceLockScreen() {
        val now = System.currentTimeMillis()
        if (now - lastEnforceAt < 800L) return
        if (!LockScreenConfigStore.isLockActive(this)) return
        val foreground = runCatching {
            windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.root?.packageName?.toString()
        }.getOrNull() ?: return

        val cfg = LockScreenConfigStore.read(this)
        val allowed = cfg.whitelist + packageName
        if (foreground in allowed) return

        lastEnforceAt = now
        runCatching {
            startActivity(
                Intent(this, me.rerere.rikkahub.ui.activity.LockScreenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }
}
