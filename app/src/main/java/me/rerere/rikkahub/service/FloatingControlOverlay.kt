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

    /** 悬浮球是否已吸附到边缘（吸附态缩成小球）。 */
    private var snapped = false

    private val bubbleSizeNormal: Int get() = dp(52)
    private val bubbleSizeSnapped: Int get() = dp(30)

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
            snapped = true // 初始就吸附在右边
            val size = bubbleSizeSnapped
            val params = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = context.resources.displayMetrics.widthPixels - size - dp(2)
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
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) {
                        if (!moved) {
                            // 开始拖动：从小球恢复到大球，好抓
                            moved = true
                            snapped = false
                            p.width = bubbleSizeNormal
                            p.height = bubbleSizeNormal
                            // 保持球心不变，修正左上角偏移
                            p.x = startX - (bubbleSizeNormal - bubbleSizeSnapped) / 2
                            p.y = startY - (bubbleSizeNormal - bubbleSizeSnapped) / 2
                        }
                    }
                    if (moved) {
                        p.x = startX - (bubbleSizeNormal - bubbleSizeSnapped) / 2 + dx
                        p.y = startY - (bubbleSizeNormal - bubbleSizeSnapped) / 2 + dy
                    }
                    runCatching { windowManager.updateViewLayout(v, p) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        // 松手吸附：按球心离哪边近就贴哪边，缩到边缘小半露。
                        snapToEdge(v, p)
                    } else {
                        toggleMenu()
                    }
                    true
                }
                else -> false
            }
        }
        return dot
    }

    /**
     * 松手后把悬浮球吸附到屏幕左/右边缘：贴边后小球大部分露在外面（不藏起来），
     * y 限制在屏幕内（留状态栏/导航栏余量）。
     */
    private fun snapToEdge(view: View, p: WindowManager.LayoutParams) {
        val w = context.resources.displayMetrics.widthPixels
        val h = context.resources.displayMetrics.heightPixels
        val size = bubbleSizeSnapped
        val margin = dp(2)
        val centerX = p.x + p.width / 2
        val toLeft = centerX < w / 2
        snapped = true
        p.width = size
        p.height = size
        p.x = if (toLeft) margin else w - size - margin
        p.y = p.y.coerceIn(dp(48), (h - size - dp(48)).coerceAtLeast(dp(48)))
        runCatching { windowManager.updateViewLayout(view, p) }
    }

    /** 重建悬浮球（从意外状态/拖飞后自愈），位置回到右上。 */
    private fun resetBubble() {
        mainHandler.post {
            closeMenu()
            bubbleView?.let { runCatching { windowManager.removeView(it) } }
            bubbleView = null
            bubbleParams = null
            show()
        }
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
            val w = context.resources.displayMetrics.widthPixels
            val menuW = dp(230)
            val bubbleCenter = bp.x + bp.width / 2
            // 球在左半屏 → 菜单放右边；球在右半屏 → 菜单放左边，都不出屏。
            x = if (bubbleCenter < w / 2) {
                (bp.x + bp.width + dp(4)).coerceAtMost(w - menuW - dp(4))
            } else {
                (bp.x - menuW - dp(4)).coerceAtLeast(dp(4))
            }
            y = bp.y.coerceIn(dp(48), (context.resources.displayMetrics.heightPixels - dp(200)).coerceAtLeast(dp(48)))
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
        box.addView(menuButton("↻ 重置悬浮球位置") {
            // 悬浮球如果被拖到奇怪位置或窗口意外丢失，重建它（自愈，不自杀）。
            resetBubble()
            toast("悬浮球已重置到右上角")
            refreshMenu()
        })
        box.addView(menuLine("点圆点开/关 · 拖动圆点换位 · 悬浮球常驻不可彻底隐藏"))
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
