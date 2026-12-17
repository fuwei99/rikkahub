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
data class BlockedPageRule(
    /** 规则名（仅日得/排查用）。 */
    val name: String = "",
    /** 包名子串（任一命中）。空 = 不限。 */
    val packages: List<String> = emptyList(),
    /** 类名子串（任一命中）。空 = 不限。 */
    val classes: List<String> = emptyList(),
    /** 页面可见文字子串（任一命中）。空 = 不限。 */
    val keywords: List<String> = emptyList(),
)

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

    /**
     * 页面黑名单：无障碍检测到前台窗口命中这些 class 子串时立即锁死
     * （防偷偷进 RikkaHub 应用信息/权限页关无障碍、悬浮窗）。
     * 匹配 className 或 packageName 包含任意一个子串（大小写不敏感）。
     * 例：["InstalledAppDetails", "ManageApplications", "AppAndNotificationDashboard",
     *      "ApplicationInfo", "AppDetails", "Permissions"]
     * 留空 = 不启用页面拦截。
     */
    val blockedPages: List<String> = emptyList(),

    /**
     * 命中 blockedPages 后是否同时强制黑屏冷静（enforce_blackout）。
     * true = 锁机页 + 黑屏惩罚；false = 只拉起锁机页。
     */
    val blackoutOnBlockedPage: Boolean = true,

    /** 命中页面黑名单时黑屏冷静时长（秒）。 */
    val blockedPageBlackoutSeconds: Long = 300L,

    /**
     * 规则式页面拦截（2026-12-17）：每条规则 = 包名/类名/页面文字关键词 三个维度，全部由
     * lock_screen.json 配置（代码里不写死任何词/页面）。
     * - 同一维度内是「任一子串命中」（大小写不敏感）；
     * - 非空维度之间是「AND」；空维度 = 不限；三维全空 = 该规则无效；
     * - keywords 拿无障碍 dump 到的页面可见文字（text + contentDescription）来匹；
     * - 与 blockedPages（老的包名/类名子串列表）任一命中都锁。
     */
    val blockedPageRules: List<BlockedPageRule> = emptyList(),
) {
    companion object {
        val DEFAULT_WHITELIST = listOf(
            "com.tencent.mm",   // 微信（联系家人）
            "md.obsidian",      // Obsidian（查笔记）
            "com.eusoft.eudic", // 欧路词典
        )
        // blockedPages / blockedPageRules 默认均为空——不硬编码任何页面、开关或词，
        // 锁什么、怎么匹配完全由 lock_screen.json 数据决定。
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
