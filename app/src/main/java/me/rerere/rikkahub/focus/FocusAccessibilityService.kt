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
