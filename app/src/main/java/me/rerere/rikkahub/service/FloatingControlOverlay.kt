package me.rerere.rikkahub.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import me.rerere.rikkahub.focus.ActionRecorder

/**
 * RikkaHub 多功能悬浮窗（2026-12-10）：平时缩在角落一个小圆点，点开弹出菜单。
 *
 * 核心功能：**录制操作** —— 调用 [ActionRecorder] 把无障碍看到的用户操作落盘成 JSONL，
 * AI 读完后自己写 py 脚本调 `phone_control` API 模拟点击（模仿人的行为）。
 *
 * 实现走纯 View + WindowManager（`TYPE_APPLICATION_OVERLAY`），零 Compose 依赖 ——
 * 理由与 [ToastOverlayManager] 相同：本地无 SDK，ComposeView 挂 WindowManager 要造
 * 三件套 Owner，编译风险高。悬浮窗本就只有「圆点 + 弹出菜单」，纯 View 足够。
 *
 * 可拖动：小圆点响应 ACTION_MOVE，实时改 WindowManager.LayoutParams.x/y。
 * 权限：SYSTEM_ALERT_WINDOW（用户个人设备，已在权限页引导开启）。
 */
class FloatingControlOverlay(private val context: Context) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var menuView: View? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var menuOpen = false

    fun canDraw(): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    /** 显示悬浮球。没权限静默 return。 */
    fun show() {
        if (!canDraw()) return
        mainHandler.post {
            if (bubbleView != null) return@post
            val bubble = buildBubble()
            val params = WindowManager.LayoutParams(
                dp(52), dp(52),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = context.resources.displayMetrics.widthPixels - dp(60)
                y = (context.resources.displayMetrics.heightPixels * 0.35f).toInt()
            }
            try {
                windowManager.addView(bubble, params)
                bubbleView = bubble
                bubbleParams = params
            } catch (_: Throwable) { }
        }
    }

    fun hide() {
        mainHandler.post {
            closeMenu()
            bubbleView?.let { runCatching { windowManager.removeView(it) } }
            bubbleView = null
            bubbleParams = null
        }
    }

    fun isShowing(): Boolean = bubbleView != null

    private fun buildBubble(): View {
        val dot = TextView(context).apply {
            text = "RK"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE6_1E88E5.toInt())
                setStroke(dp(2), Color.WHITE)
            }
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        dot.setOnTouchListener { v, ev ->
            val p = bubbleParams ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = p.x; startY = p.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                    p.x = startX + dx
                    p.y = startY + dy
                    runCatching { windowManager.updateViewLayout(v, p) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleMenu()
                    true
                }
                else -> false
            }
        }
        return dot
    }

    private fun toggleMenu() {
        if (menuOpen) closeMenu() else openMenu()
    }

    private fun openMenu() {
        if (menuView != null) return
        menuOpen = true
        val menu = buildMenu()
        val bp = bubbleParams ?: return
        val params = WindowManager.LayoutParams(
            dp(230), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (bp.x - dp(170)).coerceAtLeast(0)
            y = bp.y + dp(56)
        }
        try {
            windowManager.addView(menu, params)
            menuView = menu
            menuParams = params
        } catch (_: Throwable) { menuOpen = false }
    }

    private fun closeMenu() {
        menuView?.let { runCatching { windowManager.removeView(it) } }
        menuView = null
        menuParams = null
        menuOpen = false
    }

    private fun buildMenu(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF0_202124.toInt())
            }
            elevation = dp(8).toFloat()
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val status = ActionRecorder.status()
        val recState = if (status["active"] == true) "● 录制中" else "○ 未录制"
        val count = status["event_count"] ?: 0

        box.addView(menuTitle("操作录制 · $recState"))
        box.addView(menuLine("已记 $count 条 · ${status["session_file"] ?: "无 session"}"))
        box.addView(menuButton(if (status["active"] == true) "⏹ 停止录制" else "⏺ 开始录制") {
            if (ActionRecorder.isActive()) {
                ActionRecorder.stop()
                toast("已停止录制")
            } else {
                ActionRecorder.start()
                toast("开始录制 → /rikkahub-data/agent-record")
            }
            refreshMenu()
        })
        box.addView(menuButton("📄 查看状态") {
            toast("记录数：${ActionRecorder.status()["event_count"]} 条")
        })
        box.addView(menuButton("🗑 清空历史") {
            ActionRecorder.clearHistory()
            toast("录制历史已清空")
            refreshMenu()
        })
        box.addView(menuButton(if (isShowing()) "✖ 收起悬浮窗" else "显示悬浮窗") {
            if (isShowing()) hide() else show()
        })
        box.addView(menuLine("点圆点开/关 · 拖动圆点换位"))
        return box
    }

    private fun refreshMenu() {
        mainHandler.post {
            val old = menuView ?: return@post
            val p = menuParams ?: return@post
            runCatching { windowManager.removeView(old) }
            val fresh = buildMenu()
            try {
                windowManager.addView(fresh, p)
                menuView = fresh
            } catch (_: Throwable) { closeMenu() }
        }
    }

    private fun menuTitle(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(0xFF64B5F6.toInt())
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, dp(8))
    }

    private fun menuLine(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(0xFFB0B0B0.toInt())
        textSize = 11f
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun menuButton(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 14f
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF_333840.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
}
