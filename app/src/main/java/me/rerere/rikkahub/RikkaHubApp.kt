package me.rerere.rikkahub

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.AppPaths
import me.rerere.rikkahub.data.files.LegacyDataMigrator
import me.rerere.rikkahub.data.model.isActiveNow
import java.io.File
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.common.android.appTempFolder
import com.whl.quickjs.android.QuickJSLoader
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.agent.AgentProfile
import me.rerere.rikkahub.data.ai.agent.parseLocalTool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.registry.WorkspaceRegistryMigrator
import me.rerere.rikkahub.data.sync.core.FastSyncWorker
import me.rerere.rikkahub.data.sync.core.SyncEngine
import me.rerere.rikkahub.data.sync.core.SyncLifecycleObserver
import me.rerere.rikkahub.data.sync.core.BackgroundSyncKeepAlive
import me.rerere.rikkahub.data.workspace.WorkspaceScheduledProcessManager
import me.rerere.rikkahub.data.screentime.ScreenTimeCollectWorker
import me.rerere.rikkahub.focus.FocusPolicyEngine
import me.rerere.workspace.WorkspaceManager
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin

const val PREF_WORKSPACE_MATERIALIZED = "workspace_materialized_v1"

private const val TAG = "RikkaHubApp"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"
const val WORKSPACE_PROCESS_NOTIFICATION_CHANNEL_ID = "workspace_process"

class RikkaHubApp : Application() {
    /** 多功能悬浮窗（操作录制控制面），onCreate 挂上，进程存活期间常驻。 */
    private var floatingControlOverlay: me.rerere.rikkahub.service.FloatingControlOverlay? = null

    override fun onCreate() {
        super.onCreate()

        // 启动期崩溃诊断（2026-08-09）：把 CrashHandler 装到最前面，
        // 这样 LegacyDataMigrator / startKoin / DI 图构建阶段崩也能落盘
        // （之前 CrashHandler 在 startKoin 之后，Koin/DI 阶段崩溃什么都写不下来）。
        runCatching { CrashHandler.install(this) }
            .onFailure { android.util.Log.e("BOOT_DIAG", "CrashHandler.install failed", it) }
        bootStage("enter onCreate")

        // 数据根目录迁移（data/data -> Android/data）：必须在 Koin / Room / DataStore 初始化之前
        bootStage("before LegacyDataMigrator")
        LegacyDataMigrator.migrate(this)
        bootStage("after LegacyDataMigrator")

        bootStage("before startKoin")
        startKoin {
            androidLogger()
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        bootStage("after startKoin")

        this.createNotificationChannel()

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // init file logging
        bootStage("before initLogDir")
        me.rerere.common.android.Logging.initLogDir(AppPaths.filesDir(this))
        // AI 请求线路日志（实际发给 LLM 的 header/payload/response，文件在 filesDir/logs/ai_wire.log）
        me.rerere.common.android.AiWireLog.init(AppPaths.filesDir(this))
        // 记忆图链路专项调试日志（纯旁路，文件在 filesDir/logs/memory_graph_debug.log）
        me.rerere.common.android.MemoryGraphDebugLog.init(AppPaths.filesDir(this))
        // 工具调用链路专项调试日志（纯旁路，文件在 filesDir/logs/tool_call_debug.log）
        me.rerere.common.android.ToolCallDebugLog.init(AppPaths.filesDir(this))
        // D1 同步性能剖析日志（纯旁路，文件在 filesDir/logs/sync_perf.log）
        me.rerere.common.android.SyncPerfLog.init(AppPaths.filesDir(this))

        // Init QuickJS native library
        bootStage("before QuickJSLoader.init")
        QuickJSLoader.init()
        bootStage("after QuickJSLoader.init")

        // delete temp files
        deleteTempFiles()

        // cleanup stale tool output files
        cleanupToolOutputs()

        // cleanup workspace temp dirs (proot + rootfs /tmp)
        cleanupWorkspaceTempDirs()

        // migrate workspace registry from Room DB to json file
        bootStage("before migrateWorkspaceRegistry")
        migrateWorkspaceRegistry()
        bootStage("after migrateWorkspaceRegistry")

        // check workspace integrity (mark workspaces with missing files as broken after backup restore)
        checkWorkspaceIntegrity()

        // sync managed files to DB
        bootStage("before syncManagedFiles")
        syncManagedFiles()
        bootStage("after syncManagedFiles")

        // 2026-08-23：workspace 从「继承助手」改为「创建时物化」。
        // 旧对话的 workspace_id 是空串，在新逻辑下意味着「不挂载」—— 但用户期望的是
        // 「仍然跟着助手默认」不变。所以首次启动时跑一次性的 backfill，
        // 把每个助手的工作区灌进它旗下所有未设过显式挂载的对话。
        // 同一对话如有 agent_session 行且 profile 里有工具但对话字段为空，
        // 也一并回填（profile 工具 → 对话字段）。
        backfillConversationWorkspaceId()

        // keep avatars in a dedicated folder, independent from chat uploads
        migrateAvatarFiles()

        // install built-in skills (no sync enqueue; users can enable them per assistant)
        installBuiltinSkills()

        // Start WebServer if enabled in settings
        bootStage("before startWebServerIfEnabled")
        startWebServerIfEnabled()
        bootStage("after startWebServerIfEnabled")

        // Increment launch count
        incrementLaunchCount()

        // 云锚点同步：注册前后台生命周期挂钩（P1）
        registerSyncLifecycleHook()

        // 跨设备屏幕时间（方案 2026-08-09）：启动采集链（立即采一发 + 5 分钟续发 + 15 分钟兜底）
        bootStage("before startScreenTimeCollector")
        startScreenTimeCollector()
        bootStage("after startScreenTimeCollector")
        bootStage("before startFastSync")
        startFastSync()
        bootStage("after startFastSync")

        // 工作区计划进程：读取 workspace 内配置并按时间窗口拉起 shell 进程
        startWorkspaceScheduledProcesses()

        // 记忆图 P3：启动记忆自动提炼轮询器（60s tick，候选攒批后才调 LLM）
        startMemoryAutoSaveScheduler()

        // 记忆日志配置（开关/清理策略）随设置同步，不硬编码
        applyMemoryLogSettings()

        // Schedule Agent（定时任务）：确保默认查岗模板存在 + 重启后恢复闹钟
        bootStage("before startScheduleAgents")
        startScheduleAgents()
        startSupervisionWatcher()
        startFocusLockWatcher()
        // 锁机冷静期（2026-11-25）：注册 USER_PRESENT 监听（进程启动时恢复未过期冷静期）
        // API 强制黑屏冷静（enforce_blackout）需要一个不依赖无障碍服务的 Context。
        me.rerere.rikkahub.focus.FocusPolicyEngine.injectedContext = this
        runCatching { me.rerere.rikkahub.focus.CooldownScreenLock.attach(this) }
            .onFailure { Log.w(TAG, "CooldownScreenLock.attach failed", it) }

        // 操作录制器 + 多功能悬浮窗（2026-12-10）：恢复录制状态 + 挂悬浮球。
        runCatching { me.rerere.rikkahub.focus.ActionRecorder.attach(this) }
            .onFailure { Log.w(TAG, "ActionRecorder.attach failed", it) }
        runCatching {
            floatingControlOverlay = me.rerere.rikkahub.service.FloatingControlOverlay(this)
            floatingControlOverlay?.show()
        }.onFailure { Log.w(TAG, "FloatingControlOverlay.show failed", it) }
        bootStage("before startFocusRuntimeMirror")
        startFocusRuntimeMirror()
        bootStage("after startFocusRuntimeMirror")
        bootStage("after startScheduleAgents")

        bootStage("onCreate complete")
        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    /**
     * 启动期诊断：把当前阶段同时写进 logcat 和 files/boot_diag.log，
     * 这样崩溃时即使 logcat 缓冲被清掉也能从文件定位到挂在哪个阶段。
     */
    private fun bootStage(stage: String) {
        android.util.Log.i("BOOT_DIAG", stage)
        runCatching {
            val file = java.io.File(AppPaths.filesDir(this), "boot_diag.log")
            file.appendText(
                "${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(java.util.Date())}  $stage\n"
            )
        }
    }

    private fun applyMemoryLogSettings() {
        runCatching {
            get<AppScope>().launch(Dispatchers.IO) {
                // 常驻订阅：设置变更（含设置页修改、云端同步）即时生效
                get<SettingsStore>().settingsFlowRaw.collect { settings ->
                    val cfg = settings.memoryLog.sanitized()
                    me.rerere.common.android.MemoryGraphDebugLog.configure(
                        enabled = cfg.enabled,
                        maxAgeHours = cfg.maxAgeHours,
                        maxLines = cfg.maxLines,
                        keepBackups = cfg.keepBackups,
                    )
                    val reqCfg = settings.requestLog.sanitized()
                    me.rerere.common.android.AiWireLog.configure(
                        enabled = reqCfg.enabled,
                        maxAgeHours = reqCfg.maxAgeHours,
                        maxBodyChars = reqCfg.maxBodyChars,
                        includeResponseBody = reqCfg.includeResponseBody,
                    )
                    // 工具调用日志：总开关 + 每工具子开关（当前只有 ask_user 通道）
                    val toolCfg = settings.toolLog.sanitized()
                    me.rerere.common.android.ToolCallDebugLog.configure(
                        enabled = toolCfg.enabled,
                        channels = toolCfg.enabledChannels,
                        maxAgeHours = toolCfg.maxAgeHours,
                        maxLines = toolCfg.maxLines,
                        keepBackups = toolCfg.keepBackups,
                    )
                    // D1 同步性能剖析：轮次汇总 / 阶段耗时 / 单请求明细
                    val perfCfg = settings.syncPerfLog.sanitized()
                    me.rerere.common.android.SyncPerfLog.configure(
                        enabled = perfCfg.enabled,
                        channels = perfCfg.enabledChannels,
                        maxAgeHours = perfCfg.maxAgeHours,
                        maxLines = perfCfg.maxLines,
                        keepBackups = perfCfg.keepBackups,
                    )
                }
            }
        }.onFailure { Log.e(TAG, "applyMemoryLogSettings failed", it) }
    }

    private fun startMemoryAutoSaveScheduler() {
        runCatching {
            val scheduler = get<me.rerere.rikkahub.data.ai.memory.MemoryAutoSaveScheduler>()
            get<AppScope>().launch(Dispatchers.IO) {
                // 给数据库与 DataStore 初始化留时间
                delay(3000L)
                runCatching { scheduler.start() }
                    .onFailure { Log.e(TAG, "startMemoryAutoSaveScheduler failed", it) }
            }
        }.onFailure { Log.e(TAG, "startMemoryAutoSaveScheduler init failed", it) }
    }

    /**
     * Schedule Agent（定时任务）：启动时补默认模板 + 恢复 AlarmManager 闹钟
     * （进程被杀 / 重启后靠这里 + BootReceiver 恢复，PLAN_SCHEDULE_AGENTS §3.1/§6）。
     */
    private fun startScheduleAgents() {
        runCatching {
            get<AppScope>().launch(Dispatchers.IO) {
                delay(3000L)
                runCatching { get<me.rerere.rikkahub.data.ai.schedule.ScheduleAgentManager>().ensureDefault() }
                    .onFailure { Log.e(TAG, "schedule agent ensureDefault failed", it) }
                // 进程重启后：先把 DB 里残留的 running/waiting 尸体拉回 IDLE，
                // 否则监督查岗面板一直显示「运行中」、且后续触发被旧状态阻塞（2026-08-21）。
                runCatching { get<me.rerere.rikkahub.data.ai.agent.AgentBridge>().recoverStaleScheduleSessions() }
                    .onFailure { Log.e(TAG, "schedule agent stale-recover failed", it) }
                runCatching { get<me.rerere.rikkahub.data.ai.schedule.ScheduleAgentScheduler>().rescheduleAll() }
                    .onFailure { Log.e(TAG, "schedule agent rescheduleAll failed", it) }
            }
        }.onFailure { Log.e(TAG, "startScheduleAgents init failed", it) }
    }

    /**
     * 专注监督时段观察者：时段开始时自动把当前助手切回学习助手
     * （isActiveNow 是纯时间函数，没有事件源，只能采样，2026-08-18）。
     */
    private fun startSupervisionWatcher() {
        runCatching {
            get<AppScope>().launch(Dispatchers.IO) {
                delay(3000L)
                get<me.rerere.rikkahub.data.ai.schedule.SupervisionWatcher>().run()
            }
        }.onFailure { Log.e(TAG, "startSupervisionWatcher init failed", it) }
    }

    private fun startFocusLockWatcher() {
        runCatching {
            val settingsStore = get<SettingsStore>()
            // agent 设的锁要落盘：不然进程被杀就丢，定时任务锁机不可靠（2026-08-20 修复）。
            FocusPolicyEngine.lockStatePersister = { active ->
                get<AppScope>().launch {
                    runCatching {
                        settingsStore.update { current ->
                            current.copy(focusLock = current.focusLock.copy(agentLockActive = active))
                        }
                    }.onFailure { Log.w(TAG, "persist agentLockActive failed", it) }
                }
            }
            get<AppScope>().launch(Dispatchers.IO) {
                settingsStore.settingsFlow.collect { settings ->
                    // 助手锁受**监督时段**门控（2026-10-05）：时段外不该 24 小时锁着手机。
                    //
                    // 时段表的权威定义在 supervision.schedules，这里只是把已有判定喂给引擎——
                    // 不新增任何配置项。旧行为是「agent 上过锁就再也管不住」，
                    // 实测午饭时段照样拦人，连「不做手机控」本身都被弹回去。
                    FocusPolicyEngine.setSupervisionWindowActive(settings.supervision.isActiveNow())
                    FocusPolicyEngine.updateSettings(settings.focusLock)
                }
            }
        }.onFailure { Log.e(TAG, "startFocusLockWatcher init failed", it) }
    }

    /**
     * 物理锁机 · 运行态镜像（2026-10-04）。
     *
     * 把 [FocusPolicyEngine] 的进程内诊断落进 `settings.focusLock.runtime`，
     * 于是它会出现在 `/rikkahub-data/setting-json/focus_lock.json` 里 ——
     * agent / 人用 workspace 的 read_file 就能看「锁到底生效了没」，
     * 不用再把 `get_focus_status` 的一坨 json 刷在对话里。
     *
     * ⚠️ 这是**只读镜像**：引擎写，其它地方只读。写回 settings 会触发一次
     * settingsFlow 发射 → 又走一遍 [FocusPolicyEngine.updateSettings]，
     * 但 updateSettings 只读配置字段、不会反向触发落盘，所以不自激。
     * 真正防写爆的是引擎侧的 60s 节流 + 实质变化判定。
     *
     * 早先这里挂的是一条 Worker 自续链（定时拉起目标 App）。已拆掉：定时刻表是硬编码，
     * 而且每拉一次都会把目标弹到前台。改为设备桥接口驱动，见 `POST /api/app/launch`。
     */
    private fun startFocusRuntimeMirror() {
        runCatching {
            val settingsStore = get<SettingsStore>()
            FocusPolicyEngine.runtimeStatePersister = { snapshot ->
                get<AppScope>().launch {
                    runCatching {
                        settingsStore.update { current ->
                            current.copy(focusLock = current.focusLock.copy(runtime = snapshot))
                        }
                    }.onFailure { Log.w(TAG, "persist focus runtime failed", it) }
                }
            }
        }.onFailure { Log.e(TAG, "startFocusRuntimeMirror init failed", it) }
    }

    private fun startScreenTimeCollector() {
        runCatching { ScreenTimeCollectWorker.start(this) }
            .onFailure { Log.e(TAG, "startScreenTimeCollector failed", it) }
    }

    /**
     * 监督锁自续拉取链（2026-09-19）：每 5 分钟拉一次对端事件。
     * 推是事件驱动的，见 `SettingsStore.appendSupervisionEvent`。
     */
    private fun startFastSync() {
        runCatching { FastSyncWorker.start(this) }
            .onFailure { Log.e(TAG, "startFastSync failed", it) }
    }

    private fun registerSyncLifecycleHook() {
        runCatching {
            val engine = get<SyncEngine>()
            // T7 信令：push 成功 -> 广播给同房间其他设备。
            // 在这里接线而不是构造注入，同样是为了避开 engine <-> notifyClient 的 Koin 环。
            val notifyClient = get<me.rerere.rikkahub.data.sync.core.SyncNotifyClient>()
            engine.onPushed = { kind, ref -> notifyClient.notifyPeers(kind, ref) }
            // 分叉另存后通知 UI：在这里接线而非让 SyncEngine 直接依赖 ChatService，
            // 避免 Koin 循环依赖（ChatService 侧也持有同步相关组件）。
            engine.onConversationForked = { conversationId, branchTitle ->
                runCatching {
                    val uuid = kotlin.uuid.Uuid.parse(conversationId)
                    get<me.rerere.rikkahub.service.ChatService>().notifyMergeBranch(uuid, branchTitle)
                }.onFailure { Log.w(TAG, "notify merge branch failed", it) }
            }
            // 后台保活接线（2026-09-11）：Schedule Agent 在后台跑时顶住 D1 同步。
            // 用 provider 而不是直接传 engine：保活是 object 单例，进程存活期内
            // 只接一次线，避免持有可能被重建的实例。
            BackgroundSyncKeepAlive.attach(get<AppScope>()) { engine }
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                SyncLifecycleObserver(
                    context = this,
                    engine = engine,
                    appScope = get(),
                    database = get(),
                    syncAdvancedConfigStore = get(),
                    settingsStore = get(),
                    notifyClient = notifyClient,
                    okHttpClient = get(),
                )
            )
        }.onFailure { Log.e(TAG, "registerSyncLifecycleHook failed", it) }
    }

    private fun startWorkspaceScheduledProcesses() {
        get<AppScope>().launch(Dispatchers.IO) {
            val manager = get<WorkspaceScheduledProcessManager>()
            // 给数据库与 Proot 存储留 2 秒初始化就绪时间，随后立即触发拉起
            delay(2000L)
            runCatching { manager.reconcileAll() }
                .onFailure { Log.e(TAG, "workspace scheduled process initial reconcile failed", it) }
            while (true) {
                delay(15_000L)
                runCatching { manager.reconcileAll() }
                    .onFailure { Log.e(TAG, "workspace scheduled process reconcile failed", it) }
            }
        }
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                val store = get<SettingsStore>()
                val current = store.settingsFlowRaw.first()
                store.update(current.copy(launchCount = current.launchCount + 1))
                Log.i(TAG, "incrementLaunchCount: ${store.settingsFlowRaw.first().launchCount}")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun cleanupWorkspaceTempDirs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs()
            }.onFailure {
                Log.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
        }
    }

    private fun migrateWorkspaceRegistry() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceRegistryMigrator>().migrateIfNeeded()
            }.onFailure {
                Log.e(TAG, "migrateWorkspaceRegistry failed", it)
            }
        }
    }

    private fun checkWorkspaceIntegrity() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                Log.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
        }
    }

    private fun deleteTempFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun cleanupToolOutputs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val dir = File(AppPaths.filesDir(this@RikkaHubApp), FileFolders.TOOL_OUTPUTS)
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
            }
        }
    }

    /**
     * 一次性数据搬迁：把「继承助手工作区」物化成对话自己的 workspace_id（2026-08-23）。
     *
     * 背景：workspace 挂载从「运行时继承助手」改为「新建对话时物化」。
     * 旧数据的 `workspace_id` 全是空串（旧语义 = 继承助手），而新语义下空串 = 不挂载 ——
     * 不搬迁的话所有老对话升级后会突然全部失去工作区。
     *
     * 助手默认值存在 settings.pb（DataStore）里，SQL migration 拿不到，只能在这里跑。
     * 用 launchCount 之外的独立 flag 防重复：只在第一次成功后写 flag。
     *
     * agent 会话的工具（旧版存在 profileJson 快照里）同时回填进对话字段，
     * 否则删掉 profile 通道后那些常驻定时会话会裸奔（工具全空）。
     */
    private fun backfillConversationWorkspaceId() {
        get<AppScope>().launch(Dispatchers.IO) {
            val prefs = getSharedPreferences("rikkahub.preferences", MODE_PRIVATE)
            if (prefs.getBoolean(PREF_WORKSPACE_MATERIALIZED, false)) return@launch
            runCatching {
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                val dao = get<AppDatabase>().conversationDao()
                var total = 0
                settings.assistants.forEach { assistant ->
                    val wsId = assistant.workspaceId ?: return@forEach
                    total += dao.backfillWorkspaceIdOfAssistant(
                        assistantId = assistant.id.toString(),
                        workspaceId = wsId.toString(),
                    )
                }
                // agent 会话：把 profileJson 里的工具白名单并进对话字段。
                // 删掉 profile 工具通道后，已在跑的常驻定时会话/子代理如果对话字段为空
                // 就会突然一个工具都没有 —— 这里一次性搬过来。
                val migratedAgents = backfillAgentSessionTools()
                Log.i(
                    TAG,
                    "backfillConversationWorkspaceId: conversations=$total agentSessions=$migratedAgents",
                )
                prefs.edit().putBoolean(PREF_WORKSPACE_MATERIALIZED, true).apply()
            }.onFailure {
                // 失败不写 flag：下次启动重试（幂等，SQL 只命中 workspace_id='' 的行）
                Log.e(TAG, "backfillConversationWorkspaceId failed", it)
            }
        }
    }

    /**
     * agent 会话工具搬迁：profileJson 快照里的工具白名单 → Conversation 持久字段。
     *
     * 只对「对话字段为空」的会话生效（幂等），并集写入，不覆盖用户已有设置。
     * @return 实际改写的会话数
     */
    private suspend fun backfillAgentSessionTools(): Int {
        val db = get<AppDatabase>()
        val repo = get<ConversationRepository>()
        val rows = db.agentSessionDao().getAll()
        var changed = 0
        rows.forEach { row ->
            runCatching {
                val profile = JsonInstant.decodeFromString<AgentProfile>(row.profileJson)
                val id = Uuid.parse(row.childId)
                val conversation = repo.getConversationById(id) ?: return@runCatching
                val profileLocal = profile.localTools.mapNotNull { parseLocalTool(it) }
                val profileWorkspace = profile.workspaceTools.toSet()
                val profileMcp = profile.mcpTools.toSet()
                if (profileLocal.isEmpty() && profileWorkspace.isEmpty() && profileMcp.isEmpty()) {
                    return@runCatching
                }
                // 已有显式设置就不动（用户/新逻辑已经写过了）
                val needLocal = conversation.localTools == null && profileLocal.isNotEmpty()
                val needWorkspace = conversation.workspaceTools == null && profileWorkspace.isNotEmpty()
                val needMcp = conversation.mcpTools == null && profileMcp.isNotEmpty()
                val needWorkspaceId = conversation.workspaceId == null && profile.workspaceId != null
                if (!needLocal && !needWorkspace && !needMcp && !needWorkspaceId) return@runCatching
                repo.updateConversation(
                    conversation.copy(
                        localTools = if (needLocal) profileLocal else conversation.localTools,
                        workspaceTools = if (needWorkspace) profileWorkspace else conversation.workspaceTools,
                        mcpTools = if (needMcp) profileMcp else conversation.mcpTools,
                        mcpServers = if (needMcp) {
                            conversation.mcpServers.orEmpty() + profileMcp.mapNotNull { key ->
                                runCatching { Uuid.parse(key.substringBefore('/')) }.getOrNull()
                            }
                        } else conversation.mcpServers,
                        workspaceId = if (needWorkspaceId) {
                            runCatching { Uuid.parse(profile.workspaceId!!) }.getOrNull()
                        } else conversation.workspaceId,
                    )
                )
                changed++
            }.onFailure { Log.w(TAG, "backfillAgentSessionTools failed for ${row.childId}", it) }
        }
        return changed
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val filesManager = get<FilesManager>()
                filesManager.syncFolder(FileFolders.UPLOAD)
                filesManager.syncFolder(FileFolders.AI_READ_IMAGES)
                filesManager.syncFolder(FileFolders.AVATARS)
                filesManager.syncFolder(FileFolders.IMAGES)
                filesManager.syncFolder(FileFolders.LLM_PREVIEWS)
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun installBuiltinSkills() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching { get<SkillManager>().installBuiltinSkills() }
                .onFailure { Log.e(TAG, "installBuiltinSkills failed", it) }
        }
    }

    private fun migrateAvatarFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val store = get<SettingsStore>()
                val filesManager = get<FilesManager>()
                val current = store.settingsFlowRaw.first()
                val migrated = filesManager.migrateAvatarsToAvatarFolder(current)
                if (migrated != current) {
                    store.update(migrated)
                    filesManager.syncFolder(FileFolders.AVATARS)
                    Log.i(TAG, "migrateAvatarFiles: migrated avatars to dedicated folder")
                }
            }.onFailure {
                Log.e(TAG, "migrateAvatarFiles failed", it)
            }
        }
    }

    private fun startWebServerIfEnabled() {
        get<AppScope>().launch {
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.webServerEnabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: notification permission not granted, skipping")
                        return@launch
                    }
                    if (Build.VERSION.SDK_INT >= 37 &&
                        !settings.webServerLocalhostOnly &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: local network permission not granted, skipping")
                        return@launch
                    }
                    val intent = Intent(this@RikkaHubApp, WebServerService::class.java).apply {
                        action = WebServerService.ACTION_START
                        putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                        putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
                    }
                    startForegroundService(intent)
                }
            }.onFailure {
                Log.e(TAG, "startWebServerIfEnabled failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)

        val workspaceProcessChannel = NotificationChannelCompat
            .Builder(WORKSPACE_PROCESS_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName("Workspace processes")
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(workspaceProcessChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + Dispatchers.Main
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "AppScope exception", e)
    }
)
