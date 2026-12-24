package me.rerere.rikkahub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.plugin.PluginManager
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.ui.floating.ChatFloatingWindows
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.EnvJobWatcher
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        PhoneUseManager()
    }

    single {
        LocalTools(get(), get(), get(), get(), get(), get())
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

    // 后台悬浮窗：ChatService 只在后台才用到，延迟创建
    single {
        ChatFloatingTracker(
            appScope = get(),
            lazyChatService = lazy { get() },
            settingsStore = get(),
        )
    }

    // 进程启动即开始监听前后台切换
    single(createdAtStart = true) {
        ChatFloatingWindows(
            context = get(),
            appScope = get(),
            tracker = get(),
            phoneUseManager = get(),
            lazyChatService = lazy { get() },
        )
    }

    // env_bg 后台任务的看门狗：job 跑完把结果送回发起它的会话。
    // notifier 里用惰性 get 取 ChatService，避免和下面那条 single 构成循环依赖
    // （这个 lambda 只在 job 真的跑完时才求值，那时 ChatService 早就就绪了）。
    single {
        EnvJobWatcher(
            context = get(),
            appScope = get(),
            notifier = { conversationId, reports ->
                get<ChatService>().notifyBackgroundJob(conversationId, reports)
            },
        )
    }

    single {
        me.rerere.rikkahub.plugin.PluginMessageBus()
    }

    single<me.rerere.rikkahub.plugin.PluginHostBridge> {
        me.rerere.rikkahub.plugin.PluginHostBridgeImpl(
            appEventBus = get(),
            messageBus = get(),
        )
    }

    single {
        me.rerere.rikkahub.plugin.PluginSessionService(get(), get(), get())
    }

    single {
        me.rerere.rikkahub.plugin.PluginAiService(get(), get(), get())
    }

    single {
        PluginManager(
            get(),
            get(),
            get(),
            { get<me.rerere.rikkahub.plugin.PluginSessionService>() },
            { get<me.rerere.rikkahub.plugin.PluginAiService>() },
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
            workspaceRepository = get(),
            generationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            localTools = get(),
            mcpManager = get(),
            filesManager = get(),
            skillManager = get(),
            envJobWatcher = get(),
            acpRuntime = get(),
            pluginManager = get(),
            pluginMessageBus = get(),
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
            filesManager = get()
        )
    }
}
