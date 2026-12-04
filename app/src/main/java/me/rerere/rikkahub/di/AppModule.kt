package me.rerere.rikkahub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.serialization.json.Json
import me.rerere.highlight.Highlighter
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.agent.AgentBridge
import me.rerere.rikkahub.data.ai.agent.AgentInboxStore
import me.rerere.rikkahub.data.ai.schedule.ScheduleAgentManager
import me.rerere.rikkahub.data.ai.schedule.ScheduleAgentRunner
import me.rerere.rikkahub.data.ai.schedule.ScheduleAgentScheduler
import me.rerere.rikkahub.data.ai.subagent.SubagentJobManager
import me.rerere.rikkahub.data.ai.subagent.SubagentRunner
import me.rerere.rikkahub.data.ai.subagent.SubagentTemplateManager
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.shizuku.ShellRunner
import me.rerere.rikkahub.data.shizuku.ShizukuShell
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.rikkahub.web.routes.DbBridge
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    // 模型默认配置规则（agent 可编辑 config/model_rules.json）
    single {
        me.rerere.rikkahub.data.model.ModelRulesLoader(context = get())
    }

    single {
        Highlighter(get())
    }

    single {
        AppEventBus()
    }

    single {
        LocalTools(get(), get(), get(), get(), get(), get(), get(), get(), get())
    }

    single {
        UpdateChecker(get())
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.analytics
    }

    single {
        SoundEffectPlayer(get())
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
        )
    }

    single {
        SubagentRunner(generationHandler = get())
    }

    single {
        SubagentTemplateManager(context = get(), json = get())
    }

    single {
        SubagentJobManager(runner = get())
    }

    // 信箱落盘归档（2026-09-22）：每封信入箱时额外追加一份明文 md，
    // 让「读即已读」（I4）不等于「历史消失」。不进云同步。
    single {
        me.rerere.rikkahub.data.ai.agent.AgentMailArchive(context = get())
    }

    // 收件箱存储门面：通信内核的唯一真相源（方案 2026-08-07「多 Agent 通信内核」Step 2）
    single {
        AgentInboxStore(dao = get(), settingsStore = get(), archive = get())
    }

    // 「对话即 Agent」编排核心：只依赖仓库/DAO，不依赖 ChatService
    // （ChatService 在 init 里 attach 窄接口回来，避免 Koin 循环依赖）
    single {
        AgentBridge(
            conversationRepo = get(),
            folderRepo = get(),
            agentSessionDao = get(),
            inboxStore = get(),
            templateManager = get(),
            scheduleManager = get(),
            settingsStore = get(),
            appScope = get(),
            appEventBus = get(),
        )
    }

    // ---- Schedule Agent（定时任务，PLAN_SCHEDULE_AGENTS）----
    single {
        ScheduleAgentManager(context = get(), json = get(), settingsStore = get())
    }

    single {
        ScheduleAgentScheduler(context = get(), manager = get())
    }

    single {
        // 定时任务会话保护（禁 cancel/fork/重 roll/删/移动）的唯一判定源，2026-08-21
        me.rerere.rikkahub.data.ai.schedule.ScheduleProtectionGuard(
            agentSessionDao = get(),
            scheduleManager = get(),
        )
    }

    single {
        // 专注监督时段翻转观察者（自动切回学习助手，2026-08-18）
        me.rerere.rikkahub.data.ai.schedule.SupervisionWatcher(settingsStore = get())
    }

    single {
        ScheduleAgentRunner(
            manager = get(),
            bridge = get(),
            chatService = get(),
            settingsStore = get(),
            agentSessionDao = get(),
            conversationRepo = get(),
        )
    }

    single {
        // 监督锁的落地协调器（申诉倒计时）：工具 execute 只登记，落锁由它在超时/用户操作后执行
        me.rerere.rikkahub.data.ai.tools.local.SupervisionLockCoordinator(
            settingsStore = get(),
            appScope = get(),
            eventBus = get(),
            agentInboxStore = get(),
        )
    }

    single {
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            memoryRepository = get(),
            generationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            localTools = get(),
            mcpManager = get(),
            filesManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            folderRepository = get(),
            subagentRunner = get(),
            subagentJobManager = get(),
            subagentTemplateManager = get(),
            agentBridge = get(),
            agentSessionDao = get(),
            agentInboxStore = get(),
            mediaResolver = get(),
            candidateDAO = get(),
            memoryGraphBindingResolver = get(),
            settingsJsonExchange = get(),
            supervisionLockCoordinator = get(),
            scheduleProtectionGuard = get(),
        )
    }

    single {
        ShizukuShell()
    }

    single {
        ShellRunner(shizukuShell = get())
    }

    // 远程可调工具的注册表（HTTP /api/tools*）。白名单见类注释。
    // 注意 2026-09-22 起含 workspace_shell / workspace_shell_session —— 那是工作区内的
    // 任意代码执行，理由与收权方式都写在 RemoteToolRegistry 的类注释里。
    single {
        me.rerere.rikkahub.data.ai.tools.local.RemoteToolRegistry(
            localTools = get(),
            settingsStore = get(),
            settingsJsonExchange = get(),
            lockCoordinator = get(),
            conversationRepo = get(),
            workspaceRepository = get(),
        )
    }

    single {
        DbBridge(
            context = get(),
            database = get(),
            settingsExchange = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get(),
            agentBridge = get(),
            shellRunner = get(),
            advancedConfigStore = get(),
            eventBus = get(),
            remoteToolRegistry = get(),
            agentInboxStore = get(),
            dbBridge = get(),
            agentSessionDao = get(),
            scheduleManager = get(),
            scheduler = get(),
        )
    }
}
