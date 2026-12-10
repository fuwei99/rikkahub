package me.rerere.rikkahub.ui.activity

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import me.rerere.rikkahub.focus.FocusAppLauncher
import me.rerere.rikkahub.focus.FocusPolicyEngine
import me.rerere.rikkahub.focus.LockScreenConfig
import me.rerere.rikkahub.focus.LockScreenConfigStore

/**
 * 独立锁机页（2026-12-10）。
 *
 * 由 `/rikkahub-data/lock_screen.json` 的 `active` 字段驱动：active=true 时全屏盖住手机，
 * 屏蔽返回键，显示白名单 app 按钮 + 无障碍入口。到期 / active=false 自动退场。
 *
 * 无障碍权限检测：没拿到 → 顶部红字警告，只能跳无障碍设置页（软锁，HOME 能逃）；
 * 拿到了 → 正常锁机（配合无障碍服务拉回 = 硬锁）。
 *
 * 与监督系统完全解耦：只读独立 json，不碰 Settings / 云同步。
 */
class LockScreenActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 全屏 + 锁屏般盖住：FLAG_SHOW_WHEN_LOCKED / FLAG_DISMISS_KEYGUARD 让它能盖过锁屏，
        // FLAG_NO_HISTORY 让它不留在返回栈。
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        setContent {
            MaterialTheme {
                LockScreenRoot(onFinish = { finish() })
            }
        }
    }

    /** 屏蔽物理/手势返回键 —— 锁机页不能被 BACK 关掉。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Composable
    private fun LockScreenRoot(onFinish: () -> Unit) {
        val context = LocalContext.current
        var config by remember { mutableStateOf(LockScreenConfigStore.read(context)) }
        var a11yEnabled by remember {
            mutableStateOf(FocusPolicyEngine.isAccessibilityServiceEnabled(context))
        }

        // 轮询：每 1s 读一次配置 + 无障碍状态。
        // active 变 false / 到期 → finish；配置变化 → 实时刷新 UI。
        LaunchedEffect(Unit) {
            while (true) {
                delay(1000L)
                if (LockScreenConfigStore.expireIfNeeded(context)) {
                    onFinish()
                    return@LaunchedEffect
                }
                val fresh = LockScreenConfigStore.read(context)
                if (!fresh.active) {
                    onFinish()
                    return@LaunchedEffect
                }
                config = fresh
                a11yEnabled = FocusPolicyEngine.isAccessibilityServiceEnabled(context)
            }
        }

        // 进入时如果已经过期/未激活，直接退场。
        DisposableEffect(Unit) {
            val c = LockScreenConfigStore.read(context)
            if (!c.active || (c.deadline > 0L && System.currentTimeMillis() >= c.deadline)) {
                onFinish()
            }
            onDispose { }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            // 背景图（images/ 文件夹里的 svg/png）
            val bgFile = remember(config.background) {
                LockScreenConfigStore.backgroundFile(context, config)
            }
            if (bgFile != null) {
                AsyncImage(
                    model = bgFile,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 暗化遮罩，保证文字可读
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.35f))
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF101418))
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 28.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = config.title,
                    color = Color.White,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = config.message,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 17.sp,
                    textAlign = TextAlign.Center,
                )

                Spacer(Modifier.height(28.dp))

                // 无障碍状态提示
                if (!a11yEnabled) {
                    Text(
                        text = "⚠ 无障碍权限未开启：当前为软锁，按 HOME 可逃出。\n点下面按钮开启无障碍，才能完全锁死。",
                        color = Color(0xFFFF8A80),
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("去开启无障碍权限")
                    }
                    Spacer(Modifier.height(16.dp))
                } else {
                    Text(
                        text = "🔒 硬锁生效中 · 无障碍已开启",
                        color = Color(0xFF81C784),
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(16.dp))
                }

                // 白名单 app 快捷按钮
                config.whitelist.forEach { pkg ->
                    val label = appLabel(context, pkg)
                    OutlinedButton(
                        onClick = { FocusAppLauncher.launch(context, pkg) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    ) {
                        Text(label, fontSize = 15.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // 可选的退出按钮（默认隐藏 = 硬锁）
                if (config.allowExit) {
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = {
                            val c = LockScreenConfigStore.read(context)
                            LockScreenConfigStore.write(context, c.copy(active = false))
                            onFinish()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF555555)),
                    ) {
                        Text("结束锁机")
                    }
                }
            }
        }
    }

    private fun appLabel(context: Context, packageName: String): String = runCatching {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(appInfo).toString()
    }.getOrDefault(packageName)
}
