package me.rerere.rikkahub.focus

import android.accessibilityservice.AccessibilityService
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
}
