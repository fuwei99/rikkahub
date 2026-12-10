package me.rerere.rikkahub.focus

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import me.rerere.rikkahub.data.files.AppPaths
import java.io.File

/**
 * 独立锁机页配置（2026-12-10）。
 *
 * 与现有 Settings / SupervisionGate / 云同步**完全解耦** —— 这是一个设备本地文件，
 * AI / 定时任务直接写 `/rikkahub-data/lock_screen.json` 即可控制锁机页，
 * 不进 settingsFlow、不走同步、不受"只许加强"闸门影响。
 *
 * 文件路径：Android 侧 `<filesDir>/lock_screen.json`，workspace 侧 `/rikkahub-data/lock_screen.json`。
 */
@JsonIgnoreUnknownKeys
@Serializable
data class LockScreenConfig(
    /** 锁机页是否激活。AI/定时任务置 true 拉起，置 false 关闭。 */
    val active: Boolean = false,
    /** 到期时刻（epoch ms），0 = 不过期。到期自动关闭锁机页。 */
    val deadline: Long = 0L,
    /** 标题。 */
    val title: String = "专注锁机",
    /** 提示正文。 */
    val message: String = "滚回去做题，别碰手机",
    /**
     * 锁屏背景图文件名（svg/png/jpg/webp），放在 lock_screen.json 旁边的 images/ 文件夹。
     * 例："bg.svg" → /rikkahub-data/images/bg.svg。留空用默认深色背景。
     */
    val background: String = "",
    /**
     * 白名单 app 包名。锁机页上只显示这些 app 的快捷按钮，
     * 点按钮跳到对应 app；此外永远有一个"去开无障碍"按钮。
     */
    val whitelist: List<String> = DEFAULT_WHITELIST,
    /**
     * 是否允许在锁机页上看到"关闭锁机"按钮。
     * false = 只能等 deadline 或 AI 改 json 解锁（硬锁）。
     */
    val allowExit: Boolean = false,
) {
    companion object {
        val DEFAULT_WHITELIST = listOf(
            "com.tencent.mm",   // 微信（联系家人）
            "md.obsidian",      // Obsidian（查笔记）
            "com.eusoft.eudic", // 欧路词典
        )
    }
}

object LockScreenConfigStore {
    private const val FILE_NAME = "lock_screen.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun file(context: Context): File = File(AppPaths.filesDir(context), FILE_NAME)

    /** workspace 侧路径，给工具回参用。 */
    const val WORKSPACE_PATH = "/rikkahub-data/lock_screen.json"

    /** 读配置。文件不存在 / 解析失败 → 返回默认（active=false，不锁）。 */
    fun read(context: Context): LockScreenConfig {
        val f = file(context)
        if (!f.exists()) return LockScreenConfig()
        return runCatching {
            json.decodeFromString<LockScreenConfig>(f.readText(Charsets.UTF_8))
        }.getOrElse {
            LockScreenConfig()
        }
    }

    /** 是否处于有效锁机状态（active 且未过期）。 */
    fun isLockActive(context: Context): Boolean {
        val c = read(context)
        if (!c.active) return false
        if (c.deadline > 0L && System.currentTimeMillis() >= c.deadline) return false
        return true
    }

    /**
     * 到期后写回 active=false（只做一次，避免反复写）。
     * 由锁机页/看门调用。
     */
    fun expireIfNeeded(context: Context): Boolean {
        val c = read(context)
        if (c.active && c.deadline > 0L && System.currentTimeMillis() >= c.deadline) {
            write(context, c.copy(active = false))
            return true
        }
        return false
    }

    /** images/ 文件夹（lock_screen.json 同级），AI 往这里塞 svg/png。 */
    fun imagesDir(context: Context): File = File(AppPaths.filesDir(context), "images")

    /** workspace 侧图片目录。 */
    const val WORKSPACE_IMAGES_PATH = "/rikkahub-data/images"

    /** 把配置里的 background 文件名解析成实际文件；不存在返回 null。 */
    fun backgroundFile(context: Context, config: LockScreenConfig): File? {
        if (config.background.isBlank()) return null
        val name = config.background.substringAfterLast('/')
        val f = File(imagesDir(context), name)
        return f.takeIf { it.exists() }
    }

    fun write(context: Context, config: LockScreenConfig) {
        val f = file(context)
        f.parentFile?.mkdirs()
        f.writeText(json.encodeToString(config), Charsets.UTF_8)
    }

    /** 确保 images/ 目录存在。 */
    fun ensureImagesDir(context: Context) {
        imagesDir(context).mkdirs()
    }

    /** 确保文件存在（首次写默认配置），方便 AI 直接改。 */
    fun ensureExists(context: Context) {
        if (!file(context).exists()) write(context, LockScreenConfig())
    }
}
