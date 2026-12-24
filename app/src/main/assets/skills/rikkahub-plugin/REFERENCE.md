# REFERENCE — 插件系统架构与维护地图

`SKILL.md` 的参照卷。改宿主、导入流程、排错、确认「到底有什么」时查这里；写插件直接看 [API.md](API.md)。

## 现状（2026-12-24）

| 项 | 值 |
|---|---|
| 仓库 / 分支 | `timetetng/rikkahub-plus`（独立非 fork），`main`（v3.0.0，历史单提交） |
| 已完成 commit | v0 运行时 `95c9f2287`；插件管理页 + 按助手启用 `9a7122b95`；示例 `c781994be`；v1 runtime（事件/定时器/fetch/storage/transformer）`f26bbb886`，类型修复 `054d95dc5`；小包（fetch 重定向/二进制、off、多 part、设置 UI）`92bc8fe06`；Kotlin/dex 骨架 `cb88fb8ef` + `2d6259652`；multidex `6a2599981`；R8 keep 规则 `825aaf75e`；dex 能力补齐（storage/settings/定时器/fetch/transformer + 共享服务）`8f3d36cd7` + 导入修复 `cbddcad90` + Kotlin marker keep `5c8416ff9` + getInt 浮点修复 `57e65c62b`；JS 多文件 require 模块 `3a7b8245d`；消息/通知 API `917b5ff6b` + 桥接可见性/群聊注入修复 `df35234ed` + 事件上下文空值修复 `a5e381c00`；fetch 流式 `d762d1634` |
| 已安装验证包 | `rikkahub-plus-a5e381c00-arm64.apk`（runtime_lab 0.2.2 实测：`lab_notify` 前台 toast 截图通过；后台系统通知渠道 `plugin_notification` 标题/正文/类别实测通过（dumpsys）；`lab_inject` `persist=false,modelVisible=true,trigger=false` 注入下一步模型收到且 DB 无记录；`hello_dex` 旧包 ping/dex_stats 兼容回归通过；CommonJS/设置/fetch/transformer 沿用 3a7b8245d） |
| 已实现 | QuickJS 单插件运行时、CommonJS 多文件模块、工具（text/image/document/video/audio 多 part，同步或 Promise 异步 execute，600s 超时）、提示词片段、按助手启用 `enabledPlugins`、管理页（ZIP/文件夹/GitHub 导入、重载、删除、设置）、事件钩子、定时器、`rikka.fetch`（含重定向/二进制）、`rikka.fetchStream`、storage、设置、transformer、Kotlin/dex 插件（与 JS 对齐，含 PluginAsyncTool 异步工具）、消息注入/通知、插件文件落盘 + `list()`/`read()`、会话只读 `rikka.session`、模型 API `rikka.ai`（listProviders/listModels/非流式 chat）、助手卡只读 `rikka.assistants`（list/current/get）、示例插件（runtime_lab 0.5.0、hello_dex 1.3.0）、UI 插件 v1+v2（pages/toolCards、本地虚拟域、`window.rikka` 同步桥 + 异步 Promise fetch/readAttachment/files.save/list/read、设置页入口 `settingsEntries`、输入框快捷按钮 `inputActions`）、内置技能（grill-me/make-a-skill/rikkahub-plugin）与内置示例插件（runtime_lab）首次启动释放 |
| 未实现 | Compose 原生自定义页面/任意布局、`registerTool` 的 systemPrompt/needsApproval、ES Module import/export、跨插件存储、fetch 流式请求上传、`rikka.settings.set`、插件文件删除 API、模型流式/embed/图片/TTS、UI 页面内 injectMessage/settings.set |
| 计划文档 | `/storage/emulated/0/AgentWork/project/rikkahub-plus/plans/extension-plugin-layer.md`、`extension-plugin-runtime-detail.md`（愿景与细节，**不是现状**） |

## 源码地图

| 文件 | 作用 |
|---|---|
| `app/src/main/java/me/rerere/rikkahub/plugin/PluginManifest.kt` | `@Serializable` manifest、`PluginSettingField/PluginSettingOption`、`PluginValidation`（id `^[a-z0-9_-]{1,32}$`、tool 名 `^[a-zA-Z0-9_-]{1,48}$`、settings key/type、entry 类名校验）、`PluginManifest` 字段 `id/name/version/apiVersion/description/main/permissions/settings/entry/dex`；`defaultValue/normalizeValue` |
| `app/.../plugin/PluginEvents.kt` | `PLUGIN_EVENT_NAMES`（generation.start/end、step.start/end、tool.before/after + app.start/app.foreground/app.background/screen.on/screen.off/conversation.created/conversation.deleted/user.message）；`fun interface PluginEventSink { emit(event, payload: JsonObject) }` |
| `app/.../plugin/PluginAttachments.kt` | `readPluginAttachment(context, ref)`（data:base64/content://file:///绝对路径，12MB 上限）、`pluginAttachmentMeta`（mime/size）、`buildPluginPartsJson`（user.message parts） |
| `app/.../plugin/PluginFileService.kt` | 插件生成文件落盘服务：根目录 `filesDir/plugin-files/<pluginId>/`；`save(name,mime,text?,base64?)`（≤32MB），`begin/appendBase64/appendText/appendBytes/finish/cancel` 流式 writer（单文件 ≤512MB、每插件 ≤1000 文件/2GB、≤8 open writer），`list()`（扫描目录解析 meta + FileProvider URL）、`read(id,maxBytes=12MB)`；文件名净化、MIME 猜测、FileProvider `content://`；`close()` 清理未 finish 半成品；卸载插件不删已生成文件 |
| `app/.../plugin/PluginUiBridge.kt` | UI 桥：`PluginUiBridge`（@JavascriptInterface `__RikkaHost.call(method,argsJson)`，JSON 返回 ok/value 或同步错误；构造含 evaluateJs 回调；`scope`/`asyncSeq` 异步请求，结果经 `window.__rikkaUiResolve(id,ok,payload)` 回注 Promise）、`PluginUiTheme`、`PLUGIN_UI_HOST`/`pluginUiUrl()`/`isPluginUiUrl()`/`openPluginExternalUrl()`；方法 context/storage.get,set,remove/settings.get,all/notify/log/openUrl/resize/tool.data + 异步 `fetch`、`files.save/list/read`、`attachment.read`（复用 PluginManager uiFetch/uiSaveFile/uiListFiles/uiReadFile/requireUiMediaPermission）；`close()` 取消 scope |
| `app/.../plugin/PluginUiHtml.kt` | 注入插件 HTML 的 bootstrap：基础 CSS 变量 + 同步 `window.rikka`（context/storage/settings/notify/log/resize/openUrl/tool）+ `uiResolvers`/`callAsync`/`window.__rikkaUiResolve` 异步桥；`rikka.fetch`/`readAttachment`/`files.save/list/read` 返回 Promise；绑定 error/unhandledrejection；`inject(html)` 插入 `<head>` 开头 |
| `app/.../ui/components/plugin/PluginUiComponents.kt` | `rememberPluginUiTheme()`、`rememberPluginToolCardTarget()`、`PluginToolCard`（WebView 默认 160dp、resize 回调、blockExternalRequests、bridge close）、`PluginPageLinks`、`rememberPluginUiSlotEntries(enabledPlugins, settingsSlot)`、`PluginSettingsEntries`（设置页 FlowRow chip）、`PluginInputActions`（输入框工具行 Surface 快捷按钮，跳 Screen.PluginUi）；SettingPage.kt 在 generalSettings 后接入 `PluginSettingsEntries`；ChatInput.kt 工具行在 ActionIconButton 前接入 `PluginInputActions`；已编译并随 v3.0.0 发布 |
| `app/.../ui/pages/plugin/PluginUiPage.kt` | 独立 UI 页面 `Screen.PluginUi(pluginId,pageId)`：查找 loaded 插件/page，顶栏标题（pageTitle/fallback）、刷新、BackHandler、WebView + bridge、缺失提示 |
| `app/.../ui/components/webview/WebView.kt`、`WebViewLocalAssets.kt` | WebViewState 新 `blockExternalRequests`（非本地 http(s) 403）与 `onNavigate`（shouldOverrideUrlLoading 钩子）；`WebViewLocalAssets.intercept` 新增 `plugin.rikkahub.local/<id>/ui/...`：canonical 限制在 `filesDir/plugins/<id>/ui`、MIME、HTML 注入 bootstrap，其余 404 |
| `app/.../plugin/PluginTransformers.kt` | `PluginInputTransformer`（transform → runtime.transformMessages("input")）；`PluginOutputTransformer`（`transform` 原样返回，`onGenerationFinish` → transformMessages("output")） |
| `app/.../plugin/JsPluginRuntime.kt` | JS 单插件运行时（实现 `PluginRuntime`）：单线程 executor + QuickJSContext（64MiB）；SHIM_JS 定义 `rikka`（含 notify/injectMessage/fetchStream/ws/files/session/ai/assistants/addUserMessageInterceptor）/定时器；hostCall 处理注册/日志/错误/timer/storage/settings/fetch/http_stream_start/http_stream_cancel/ws_open/ws_send/ws_close/unregister_event/register_interceptor/notify/inject_message/session_*/files_*（含 files_list/files_read）/ai_*/assistant_*/tool_result；`activeCallContext` 传递工具/事件/transformer 上下文及异步 resolve 回调；异步请求经 launchJsonRequest → __rikka_async_request/__rikka_resolve；工具支持同步返回或 Promise 异步（pendingToolCalls，600s 超时）；ws 用独立 OkHttpClient（无读超时 + 30s ping，`WS_CLIENT`），二进制帧按 UTF-8 解码成字符串回调，权限 `ws:<origin>`；interceptor 由 `interceptUserMessage(payloadJson)` 在插件线程同步调用（3s 超时）；示例 runtime_lab 0.5.0 用 lab_ai/lab_ai_chat/lab_file_read 验证 |
| `app/.../plugin/PluginRuntime.kt` | JS/dex 共同接口：`manifest/dirName/lastError/toolCount/promptCount/handlesInputTransformer/handlesOutputTransformer/handlesUserMessageInterceptor`（默认 false）/`start/buildTools/promptSections/transformMessages/handlesEvent/postEvent/interceptUserMessage`（默认 false）/`updateSettings/close` |
| `app/.../plugin/DexPluginRuntime.kt` | Kotlin/dex 运行时（实现 `PluginRuntime`）：复制/解出 dex 到 `cacheDir/plugin-dex/<id>/code` 并只读（APK/JAR 会把 `classes*.dex` 全部解出并按 path list 加载，支持 multidex）；`DexClassLoader` + 反射 `manifest.entry`、`RikkaPlugin.activate`；单线程 executor；支持工具、提示词、事件、日志、storage/settings/定时器/fetch/fetchStream/transformer/notify/injectMessage/files（含 list/read）/session/ai/assistants；`launchDataRequest` 异步回调 Success(dataJson)/Failure；transformer 用 JSON 字符串 API、5s 超时；log tag `DexPluginRuntime` |
| `app/.../plugin/PluginAiService.kt` | 模型 API 与助手卡只读服务：`listProvidersJson`（id/name/enabled/type/models，脱敏不传 apiKey/baseUrl/headers）、`listModelsJson`、`listAssistantsJson/currentAssistantJson/getAssistantJson`（原样 systemPrompt/chatModelId/effective model/temperature/topP/maxTokens/reasoningLevel/enabledPlugins）、`chatJson`（JSON 或纯字符串→user 消息；messages 1~128、单条≤200k、总≤1M、system≤200k；assistantId 取原样 prompt；模型解析 providerId(+modelId)→modelId→assistant.chatModelId→context/current→settings.chatModelId，仅 CHAT；temperature 0..2/topP 0..1/maxTokens 1..1M；非流式 timeout 300s、不写会话不触发工具；返回 id/model/text/reasoning/parts/finishReason/usage）；依赖 SettingsStore、ProviderManager、ConversationRepository；已编译并随 v3.0.0 发布 |
| `app/.../plugin/PluginStorageService.kt` | JS/dex 共用的插件 KV：`plugin-data/<id>/kv.json`，懒加载、256KiB/1MiB 限制、写失败回滚；`get/set/remove` 抛异常给调用方转错误 |
| `app/.../plugin/PluginSettingsService.kt` | JS/dex 共用的设置：`settings.json` + manifest 默认值补齐；`load/update/get/all` |
| `app/.../plugin/PluginSessionService.kt` | JS/dex 共用的只读会话信息：`summaryJson(conversationId)`（id/title/assistant/时间/pinned/messageCount/nodeCount/lastMessage/usage/model/acp）、`messagesJson(conversationId, offset, limit)`（当前分支消息摘要分页，默认 50 上限 200，含 preview≤200 字/partTypes/toolNames/usage）、`messageJson(conversationId, messageId)`（整棵节点按 id 查、selected 标记、parts 规范化详情；media 的 data: URL 只返回 dataUrl+urlLength）。依赖 `ConversationRepository`/`AcpRuntime`/`SettingsStore`，只读现有数据，不跑 ACP pipeline；`model` 解析 assistant.chatModelId 回退 settings.chatModelId，不回传 apiKey |
| `app/.../plugin/PluginHttp.kt` | JS/dex 共用的 fetch：`parsePluginHttpRequest`（权限/方法/头/体/响应类型/超时校验）、`executePluginHttp`（手动重定向、逐跳权限检查、跨域去敏感头、2MB 限制、text/base64 响应）、共享 `HTTP_CLIENT`；`streamPluginHttp(manifest,spec,emit)` + `STREAM_HTTP_CLIENT`（readTimeout 0）：timeoutMs 只限每跳等响应头，打开后按块 emit `PluginHttpStreamEvent.Open/Chunk/End`（text 用 InputStreamReader UTF-8 4096 字符；base64 每 8192 字节独立编码）；协程取消时 `Call.cancel()` 打断阻塞读；响应无总超时/总大小上限 |
| `app/.../plugin/PluginTimers.kt` | JS/dex 共用的定时器调度器（2 daemon 线程，delay 0..24h，repeat 最小 10ms） |
| `app/.../plugin/PluginBridge.kt` | `PluginNotifyRequest`/`PluginInjectMessageRequest(parts: List<UIMessagePart>)`、`PluginHostBridge`（`notify`/`injectMessage` 返回错误字符串或 null）、`PluginMessageBus`（`Channel(64)`）、`PluginHostBridgeImpl`（notify 发 `AppEvent.PluginNotification`，消息入队；空 parts 报 `parts is required`；role 允许 user/system/assistant）；在 `AppModule` 单例注册并传 `PluginManager`/`ChatService` |
| `app/.../plugin/PluginManager.kt` | 新增 `emitGlobalEvent(event, conversationId?, assistantId?, extra)`：发给 `_enabledAnywhere`（所有助手 enabledPlugins 并集，initAsync 时从 settingsFlowRaw.first() seed）里启用且 handlesEvent 的 runtime；payload 固定 conversationId/assistantId（null→JsonNull）+ extra |
| `app/.../data/event/AppEvent.kt` / `RouteActivity.kt` / `service/ChatNotificationManager.kt` / `RikkaHubApp.kt` | `AppEvent.PluginNotification(pluginId,title?,text,conversationId?)`；前台 Activity STARTED 时 toast；后台用独立渠道 `plugin_notification` 发系统通知（有会话跳会话，否则开 app）；`RikkaHubApp` 创建渠道，strings 中英文名 |
| `ai/.../UIMessageAnnotation.kt` | 新增 `PluginEphemeral`（`plugin_ephemeral`，不落库/不显示）与 `PluginHiddenFromModel`（`plugin_hidden_from_model`，落库显示但发给模型前过滤） |
| `app/src/main/keepRules/plugin-api.keep` | R8 保留规则：`-keep class me.rerere.rikkahub.plugin.api.** { *; }`，以及 `kotlin.jvm.internal.DefaultConstructorMarker`、`kotlin.jvm.functions.Function0/1/2`（plugin-api 公开签名里用到的 Kotlin 类型）；release 开启 `optimization` 时必须保留这些原始类名，否则 dex 插件找不到 `RikkaPlugin`/API 类，或 Kotlin 默认参数构造器描述符不匹配 |
| `plugin-api/src/main/kotlin/me/rerere/rikkahub/plugin/api/PluginApi.kt` | 给 Kotlin/dex 插件用的编译期 API：`RikkaPlugin`、`PluginContext`（含 storage/settings/定时器/transformer/fetch/fetchStream/notify/injectMessage/files/session）、`PluginStorage`、`PluginSettings`、`PluginTransformer`、`PluginHttpRequest/Response/Result`、`PluginHttpStreamInfo/Listener/Handle`、`PluginFiles/PluginFileWriter/PluginFileInfo`、`PluginSession/PluginSessionMessagesRequest/PluginSessionResult`、`PluginTool`、`PluginPart`、`PluginApi.VERSION`、`PluginEventNames`；模块 `plugin-api` 由 app `implementation` 引入、示例 `compileOnly` |
| `app/.../plugin/PluginManager.kt` | 扫描/加载/关闭 runtime、`PluginInfo`（含 settings schema/ui）+ `plugins: StateFlow`、按 `enabledPlugins` 过滤的 `tools/promptSections/inputTransformers/outputTransformers/eventSink`；导入/删除/重载/settings；`uiFetch`（http 权限/重定向/限额）、`uiSaveFile/uiListFiles/uiReadFile/requireUiMediaPermission`；`ensureBundledPlugins()`（首次启动把 assets/plugins/<name> 复制到 filesDir/plugins，marker `.bundled-plugins-v1`，不覆盖已有、不自动启用）；`_enabledAnywhere` 全局事件/定时器；`manifest.entry` 非空走 `DexPluginRuntime` |
| `app/.../data/model/Assistant.kt` | `val enabledPlugins: Set<String> = emptySet()`（按助手） |
| `app/.../service/ChatService.kt` | 两处 `generateText` 调用：传 `pluginPromptSections`、`pluginEvents = pluginManager.eventSink(...)`、`inputTransformers` 追加 `pluginManager.inputTransformers(...)`、`outputTransformers + pluginManager.outputTransformers(...)`、`pluginInjectProvider = { drainPluginStepMessages(conversationId) }`；工具调用传 `pluginManager.tools(assistant.enabledPlugins, conversationId, assistant.id)`；`sendMessage` 落库后 emit `user.message`，再按 `assistant.enabledPlugins` 调 `pluginManager.interceptUserMessage(...)`，命中则跳过 `handleMessageComplete`；`buildPluginMessage` 支持 role=assistant；构造注入 `pluginMessageBus`；含插件消息队列/临时消息/落库过滤逻辑（见「消息与通知 API」） |
| `app/.../data/ai/GenerationHandler.kt` | `generateText(..., pluginPromptSections, pluginEvents, pluginInjectProvider)`；step 边界合并注入消息；`safeChat` 过滤 `PluginHiddenFromModel`；flow 内 `emitPluginEvent`、事件发射（generation/step/tool）；工具统一走 `runRunnableTool`；prompt 拼在 system prompt 工具段后（normal / tavern / fallback） |
| `app/.../di/AppModule.kt` | Koin 单例 `PluginSessionService`、`PluginAiService`；`PluginManager(get(), get(), get(), { get<PluginSessionService>() }, { get<PluginAiService>() })`（Context + SettingsStore + HostBridge + 惰性 session/ai provider，避开循环依赖） |
| `app/.../service/SkillManager.kt` | 内置技能：BUNDLED_SKILLS = grill-me / make-a-skill / rikkahub-plugin，首次启动 `ensureBundledSkills()` 从 `assets/skills/<name>` 复制到 `getExternalFilesDir(null)/skills`，标记 `filesDir/.bundled-skills-v2`；已有目标不覆盖 |
| `app/.../RikkaHubApp.kt` | 启动时 `QuickJSLoader.init()` 后 `PluginManager.initAsync()` |
| `app/.../ui/pages/extensions/PluginsPage.kt` / `PluginsVM.kt` | 管理页：列表、重载、导入 sheet、删除确认、错误显示、插件设置 sheet（string/boolean/number/select/model；model 列已启用服务商的 CHAT 模型 RadioButton，默认空=当前会话模型）；已编译并随 v3.0.0 发布 |
| `app/.../ui/pages/extensions/ExtensionsPage.kt` | 扩展管理入口「插件」item（`Screen.Plugins`） |
| `app/.../ui/components/ExtensionContent.kt` | `PluginsContent`：仿 SkillsContent 的列表 + Switch |
| `app/.../ui/components/ExtensionSelector.kt` | 聊天扩展选择器第 5 个 tab「插件」 |
| `app/.../ui/pages/extensions/AssistantExtensionsPage.kt` | 助手扩展管理第 5 个 tab「插件」 |
| `app/.../ui/pages/chat/FilesPicker.kt` | 扩展角标计数包含 `assistant.enabledPlugins.size` |
| `app/.../ui/pages/chat/AssistantDetailVM.kt` | 注入 `PluginManager`，暴露 `plugins` |
| `app/.../ui/route/RouteActivity.kt` / `ViewModelModule.kt` | `Screen.Plugins` 路由与 `PluginsVM` 注册 |
| `samples/plugins/{hello,dice,textstat,json_tools,brief}/` | v0 示例：单工具/多工具/prompt-only |
| `samples/plugins/runtime_lab/` | v0.5.0 示例：事件计数、定时器、fetch、fetchStream、storage、settings（含 model 类型 testModel）、多 part、priority、transformer、notify/injectMessage、readAttachment、files（save/begin/list/read：lab_file_save/lab_file_stream/lab_file_read）、session（lab_session）、ai（lab_ai；lab_ai_chat 用 async execute + await rikka.ai.chat 返回文本）、assistants（含在 lab_ai）、UI pages+toolCards+settingsEntries+inputActions；`lib/helper.js` + `config.json` 演示 require 与 JSON 模块 |
| `samples/dex-plugin/` / `samples/plugins/hello_dex/plugin.json` | Kotlin/dex 示例：`HelloDexPlugin`（entry）注册 `ping`/`dex_ops`/`dex_stats`/`dex_file` 工具、prompt、`tool.after` 监听，并验证 storage/settings/定时器/fetch/transformer/files；权限 storage/settings/files/http:127.0.0.1:8766；CI 额外构建 debug APK 作为 artifact `sample-dex-plugin`；PluginContext 新 ai/assistants 成员已加入 API，示例未调用 |
| `app/src/main/assets/skills/rikkahub-plugin/`、`app/src/main/assets/plugins/runtime_lab/` | 内置技能文档文件与 runtime_lab 0.5.0 插件资产（随 APK assets 打包），供首次启动释放（marker `.bundled-skills-v2`/`.bundled-plugins-v1`；已存在的目录跳过） |

## 加载生命周期

1. `RikkaHubApp` 初始化 QuickJS 后调用 `PluginManager.initAsync()`：先 `runCatching { ensureBundledPlugins() }`（若 `filesDir/.bundled-plugins-v1` 不存在，把 `assets/plugins/<name>` 复制到 `filesDir/plugins/<name>`；已有目录 skip；失败只 log），再 `reloadAll()`（IO 协程）。`PluginManager` 的 init 同时启动 `settingsStore.settingsFlow` 收集，更新 `_enabledAnywhere`（所有助手 `enabledPlugins` 并集）。`SkillManager` 有类似 `ensureBundledSkills()`（assets/skills → 外部 files/skills，marker `.bundled-skills-v2`）。
- `ChatService` 的 init 消费 `PluginMessageBus.requests`（容量 64），逐条调用 `handlePluginInjectRequest`；异常只记 `ChatService` log。
2. `scanLocked()` 在 `Mutex` 内：关闭所有旧 runtime（`close()`：取消定时器/networkScope，3s 超时内 destroy ctx，关 executor），扫描 `filesDir/plugins/` 下不以 `.` 开头的目录（按目录名排序）。
3. 每个目录 `loadDirLocked`：
   - 读 `plugin.json`（允许未知字段/宽松 JSON）；缺/坏、id 非法、`apiVersion != 1`、重复 id 均返回带 `error` 的 `PluginInfo`，不入 runtimes。
   - 按 `manifest.entry` 是否为空选 `DexPluginRuntime(manifest, pluginDir, cacheDir=context.cacheDir, dataDir=filesDir/plugin-data/<id>, json, isActive={ id in _enabledAnywhere.value })` 或 `JsPluginRuntime(manifest, pluginDir, dataDir=filesDir/plugin-data/<id>, json, isActive={ id in _enabledAnywhere.value })`；两者都实现 `PluginRuntime`，各自在插件线程上 `start()`。
   - JS runtime 的 `start()`：
     - 先 `loadStorage()`（读 `plugin-data/<id>/kv.json` 到内存 map）和 `loadSettings()`（读 `settings.json` 并以 manifest 默认值补齐）；
     - 创建 `QuickJSContext`、`setMemoryLimit(64MiB)`、设置 `__host_call`、evaluate `SHIM_JS`、用 `__rikka_run_entry(mainRel, function(exports, module, require, __filename, __dirname){...})` 包住 `main` 脚本执行；
     - 失败记录 `lastError`；结束时快照工具/提示词/事件/transformer 计数；`lastError == null` 才放入 `runtimes[id]`。
   - Dex runtime 的 `start()`：校验 `entry` 类名，解析 `manifest.dex` 或候选 `plugin.dex`/`plugin.jar`/`plugin.apk`；APK/JAR 用 `ZipFile` 解出全部 `classes*.dex`（multidex），普通 dex 直接复制，都放 `cacheDir/plugin-dex/<id>/code` 并 `setReadOnly()`；用 `File.pathSeparator` 拼 dexPath 交给 `DexClassLoader`（oat 目录 `.../oat`，parent 为 app classloader）→ `Class.forName(entry)` → 检查实现 `RikkaPlugin` → 无参构造 → `activate(ContextImpl())`；失败记录 `lastError` 且不入 runtimes。结束后快照工具/提示词/事件/transformer 计数；事件/tool/prompt/transformers 快照后可被管理。
   - 注意：app release 启用 `optimization`（R8），`plugin-api` 类必须通过 `app/src/main/keepRules/plugin-api.keep` 保留原始类名；否则动态加载的 dex 插件会加载失败。
   - `PluginInfo(loaded, toolCount, promptCount, error)` 供 UI。
4. 启用判断在 `PluginManager` 各方法里：`id in enabledPluginIds && lastError == null`。未启用插件仍加载（可看错误/管理），但不贡献任何工具/提示词/事件/定时器触发。

注意：所有插件启动由 `PluginManager` 的 mutex 串行等待；`JsPluginRuntime.start()` 内部经 `withContext(dispatcher)` 在插件线程执行。

## 运行与数据流

### JS 多文件模块（CommonJS require）

- 入口脚本以 `__rikka_run_entry(mainRel, function(exports, module, require, __filename, __dirname){...})` 执行，顶层 `var/let/const` 是模块作用域；`mainRel` 为入口在插件目录内的相对路径（`/` 分隔）。
- `hostCall` 新增 `module_resolve` / `module_read`：
  - `module_resolve({from, spec})`：只接受 `.`、`..`、`./...`、`../...`；按 `from` 所在目录用段栈规范化，禁止 `..` 越出插件目录；候选顺序为原路径（仅 `.js`/`.json` 会被接受）、补 `.js`/`.json`、目录下 `index.js`；每个候选都做 canonical 位于 `pluginDir` 内的检查；返回 `{ok, id, type}`（`id` 为相对路径，`type` 为 `js` 或 `json`），失败返回 `{error}`。
  - `module_read({id})`：再次校验 id（不含绝对路径、`..`、反斜杠、NUL，canonical 在插件目录内）与文件存在；单文件 >8MiB 报错；`.js` 返回 `{ok,type:"js",id,code}`；`.json` 用 `json.parseToJsonElement` 解析后返回 `{ok,type:"json",id,value}`，非法 JSON 报错；其他类型报错。
- SHIM：`__rikka_module_ids[from + "\n" + spec]` 缓存解析结果；`__rikka_modules[id]` 缓存已加载模块（执行前先放入以支持循环 require 拿到部分 exports，执行异常时删除）；JS 模块用 `new Function("exports", "module", "require", "__filename", "__dirname", code)` 执行，传入绑定当前 id 的 `require`；JSON 模块直接 `module.exports = loaded.value`。
- 模块只能读取插件目录内文件（不暴露文件系统 API）；裸模块名、绝对路径、路径越界、ESM `import/export` 均不支持。

### Kotlin/dex 插件

- 能力与 JS 对齐：工具、提示词、事件、日志、storage、settings、定时器、fetch、transformer。`PluginContext` 实现在 `DexPluginRuntime.ContextImpl`；`on` 返回 `e<n>` id，`off(id)` 移除；事件在 dex 单线程 executor `plugin-<id>-dex` 上异步派发，异常写日志。
- storage/settings/fetch/定时器委托共享服务 `PluginStorageService`/`PluginSettingsService`/`PluginHttp`/`PluginTimers`；权限检查在 `ContextImpl`：storage 需 `storage`，settings 需 `settings`，fetch 需 `http:<origin>`；`settings.updateSettings` 写入后插件立即读到。
- 定时器：`setTimeout/setInterval` 返回 `t<n>`；触发前查 `isActive`（至少一个助手启用）；回调 post 到 dex executor；`close()` 取消全部定时器、cancel networkScope。
- fetch：`context.fetch(PluginHttpRequest, callback)` 在 `networkScope`（IO）执行，回调通过 executor 投递；解析/权限错误也走 `PluginHttpResult.Failure` 回调，回调异常写日志。
- fetchStream：`context.fetchStream(request, listener)` 同步 parse/权限校验失败直接抛；`networkScope.launch(CoroutineStart.LAZY)` 存 `streamJobs[id]` 后启动，每事件 `withContext(dispatcher)` 调 `listener.onOpen/onChunk/onEnd`，打开后无总超时/总大小；超时/异常（未被取消/关闭）经 `listener.onError(message)`；`PluginHttpStreamHandle.cancel()` 从 map 移除并 cancel job；`close()` 取消全部 streamJobs。
- transformer：`PluginTransformer.transform(messagesJson, ctxJson)` 返回 messages JSON 数组字符串；`transformMessages` 在 dex dispatcher 上链式执行，5s 超时/非数组/异常回退原 messages。
- 消息/通知：`ContextImpl.notify(text,title?,conversationId?)` 需权限 `notify`；`injectMessage(...)` 需权限 `message`，省略 conversationId 时用 `activeCallContext`，无上下文则抛错。`PluginTool.execute(argsJson)` 不收第二参，工具/事件/transformer 上下文由运行时在调用前设置 `activeCallContext` 并在 finally 恢复。
- 工具 execute 仍在同一 dex dispatcher 上执行：`PluginTool` 同步返回 `List<PluginPart>`（映射到 `UIMessagePart` text/image/document 等）；`PluginAsyncTool(name, description, parametersJson, execute(argsJson, callback))` 注册进 `asyncToolDefs`，启动时合并进 `toolMetas`（`DexToolMeta` 保存 parametersJson）；`callTool` 对 async 工具建 `pendingAsyncToolCalls[id] = CompletableDeferred<DexAsyncToolOutcome>`，回调用 `AtomicBoolean` 只取第一次（`callback(parts,null)` 成功 / `callback(null,error)` 失败），执行后 `withTimeoutOrNull(600_000)` 等待，超时/error/空 parts 转 `UIMessagePart.Text`，关闭时 complete 所有 pending 为 `plugin closed`。`launchDataRequest(work, deliver)` 捕获 `activeCallContext`，异步回调回到 executor 时设置/恢复它。各 sync/async 同名注册互相覆盖；`parametersJson` 解析成 `InputSchema.Obj`。
- `close()` 关闭 executor 和 dispatcher；JVM 类加载器不会被卸载，缓存 dex 文件保留。

### 消息与通知 API（JS/dex 共用桥）

- 权限：`notify` 管 `rikka.notify` / `context.notify`；`message` 管 `rikka.injectMessage` / `context.injectMessage`。`PluginHostBridgeImpl` 只做校验+投递：notify 校验非空 text 后 `appEventBus.tryEmit(AppEvent.PluginNotification)`，队列满返回 `notification queue full`；inject 校验 text/role 后 `PluginMessageBus.tryEnqueue`，满返回 `message queue full`。
- 通知：`RouteActivity` 收集 `AppEvent.PluginNotification`，仅 lifecycle ≥ STARTED 时 `toastState.show(title+text 或 text, ToastType.Info)`；`ChatNotificationManager` 在后台发系统通知（渠道 `plugin_notification`，`autoCancel`、`CATEGORY_MESSAGE`；有 conversationId 用会话 PendingIntent，无则用启动 app 的 PendingIntent）；`RikkaHubApp` 创建 IMPORTANCE_DEFAULT 渠道，`strings.xml`/`values-zh` 提供名称。
- 注入：`ChatService` 消费 `PluginMessageBus` → `handlePluginInjectRequest`：
  - 先按 conversationId 获取会话；不存在/空节点且空闲时 `initializeConversation`；
  - `session.isGenerating`：`persist=false && modelVisible=false` 直接忽略；否则入 `pluginStepQueues[conversationId]`（生成结束 `onCompletion` 后 flush：非 `PluginEphemeral` 追加到 `current.messageNodes` 再 updateConversation，随后 checkpoint/保存；临时消息丢弃）；
  - 空闲 `persist=true`：`buildPluginMessage` 构造带 `PluginHiddenFromModel`（modelVisible=false）等注解的消息，`saveConversation` 落库后按 `trigger` 调 `triggerGeneration`；
  - 空闲 `persist=false && modelVisible=true`：入 `pendingPluginExtras[conversationId]` 不落库；`trigger=true` 时触发生成，生成开始时 `handleMessageComplete` 将 pending extras 拼到 messages 末尾；
  - 空闲 `persist=false && modelVisible=false`：仅 `trigger=true` 触发一次生成（不带消息）。
- `GenerationHandler.generateText` 的 `pluginInjectProvider` 在 `injectQueuedMessages` 与 interjection/jobNotice 一起于 step 边界追加并 emit Messages/Checkpoint；`generateInternal` 的 `safeChat` 在 ACP 转换后 `filterNot { it.annotations.any PluginHiddenFromModel }`，ephemeral 消息仍发给模型。
- UI/落库过滤：ChatService 的 Messages/Checkpoint chunk 与 onCompletion 对 `ENVJOB_TAIL_NOTICE_ID` 及 `PluginEphemeral` 过滤；`PluginHiddenFromModel` 正常显示/落库。
- 上下文：JS `execute(args, ctx)` 第二参 `{conversationId?,assistantId?}`；`postEvent`、`callTool`、`transformMessages` 都设置/恢复 `activeCallContext`（事件从 payload 的 conversationId/assistantId 解析）。Dex 工具不传 ctx，运行时自动设置；事件/定时器/fetch 回调无上下文时插件必须显式传 conversationId，否则报 `conversationId required outside tool/event context`。

### 工具

- 每插件单线程 `plugin-<id>` + 一个 QuickJSContext。QuickJS 只能在创建线程调用，工具执行走 `withContext(dispatcher)`。
- `registerTool` 在顶层 evaluate 期间把 `PluginToolMeta(name, description, parameters)` 放进 `toolRegs`；启动结束后快照到 `toolMetas`；`buildTools()` 生成 `Tool(name="plugin__<id>__<tool>", parameters=InputSchema.Obj(properties, required), execute={ callTool(...) })`。启动后注册的工具不会进入快照。
- 调用：宿主在插件线程 evaluate `__rikka_call_tool(name, argsJson, ctxJson, callId)`；`__rikka_tools[name].execute(args, ctx)` 可同步返回数组，也可返回 Promise。同步返回 `{ok:true,parts}` 直接解析；返回 thenable 时 `callTool` 预置 `pendingToolCalls[callId] = CompletableDeferred<String>`、evaluate 得到 `{ok:true,pending:true}` 后在插件 dispatcher 上 `withTimeoutOrNull(600_000)` 等待。Promise resolve/reject 经 `__rikka_tool_done` → `__host_call("tool_result", {id, ok, parts/error})` → `handleToolResult` 完成 deferred；超时返回工具文本 `plugin <id>: tool <name> timed out after 600s`，close 清空全部 pending（`plugin closed`）。解析 `parsePluginParts`：`text`、`image`、`document`、`video`、`audio`（url 或 data+mimeType，data 上限 4,000,000 字符；video/audio 可带 metadata）；其他丢弃；非数组/undefined → `ok`。injectMessage 的 `parts` 数组走同一 parsePluginParts。
- 上下文：`launchJsonRequest`、`handleReadAttachment`、`handleHttpFetch` 在发起时捕获 `activeCallContext`，完成后以该上下文 `postToPlugin` 执行 `__rikka_resolve`，Promise 续体（含 async execute `await` 之后）仍可拿到工具/事件上下文；`callTool` 自身也保存/恢复 prev。
- 工具状态：`GenerationHandler.describeTool("plugin__…")` → `🔧 插件 → 正在执行...`，但毫秒级工具 UI 来不及显示。

### 提示词

- `promptRegs` 存 `PluginPromptEntry(content, priority)`（priority 默认 100，clamp ±1e6）；`PluginManager.promptSections(enabledIds)` 收集启用的 runtime 的段落，按 `priority` 降序、pluginId、注册顺序排序后只返回 content。
- 在 `GenerationHandler.buildCachedSystemPrompt` 拼在工具 prompt 之后；三处（酒馆分支、普通、fallback）都会注入；酒馆模式不发工具但 prompt 仍注入。

### 事件

- 宿主侧 `registeredEvents` 由 `register_event`/`unregister_event` 维护（`off` 移除最后一个 handler 时调 `unregister_event`）；JS 侧 `__rikka_event_counts` 计数。

- `PluginEvents.kt` 定义 14 种事件；`PluginManager.eventSink(enabledIds)` 返回的 sink 对每个启用且 `handlesEvent(event)` 的 runtime 调 `postEvent(event, payloadJson)`。
- 全局事件发送点：`RikkaHubApp.registerPluginGlobalEventHooks()`（ProcessLifecycleOwner → app.foreground/background；动态 BroadcastReceiver ACTION_SCREEN_ON/OFF → screen.on/off）、`PluginManager.initAsync` 末尾 app.start、`ChatService.sendMessage` 落库后 user.message（messageId/text/parts）、`ConversationRepository.insertConversation/deleteConversation`（构造注入 PluginManager → conversation.created/deleted；RepositoryModule 8 个 get()）。
- `JsPluginRuntime.postEvent` 用 `executor.execute` 在插件线程 evaluate `__rikka_emit(event, payloadJson)`；`__rikka_emit` 遍历 `__rikka_events` 匹配 event 的 handler，逐个 try/catch，异常调 host `client_error`（只 log）。事件是**异步**的，可能晚于生成步骤完成。
- `GenerationHandler` 发射点：
  - `generation.start`：timer 初始化后、进入循环前（只有公共字段 conversationId/assistantId）
  - `generation.end`：外层 finally，`ok = generationError == null`，失败带 `error`（CancellationException 记 message/"cancelled"，其他异常记 message/类名）
  - `step.start` / `step.end`：for 循环每步开头 try，尾部 finally 发 step.end（`stepIndex`）；break/continue 也会发
  - `tool.before` / `tool.after`：`runRunnableTool` 里，含 stepIndex、toolName、toolCallId、inputPreview(≤2048)/ok、durationMs、error?
- `emitPluginEvent` 用 `buildJsonObject` 自动加 `conversationId`（null 用 JsonNull）、`assistantId`，再合并 extra；`runCatching` 防止 sink 异常影响生成。

### Transformer

- 注册：顶层 `addInputTransformer(fn)`/`addOutputTransformer(fn)` 在 SHIM 里维护数组，并调 host `register_transformer(kind)` 累加计数；启动后快照 `inputTransformerCount/outputTransformerCount`，`handlesInputTransformer`/`handlesOutputTransformer` 据此。
- 输入：`PluginInputTransformer.transform` → `runtime.transformMessages("input", messages, ctx)`。输出：`PluginOutputTransformer.transform` 直接返回原 messages（避免流式每 chunk 过 JS）；`onGenerationFinish` 才调 `transformMessages("output", ...)`。
- `transformMessages`：`JsonInstant.encodeToString(ListSerializer(UIMessage.serializer()), messages)`，ctx JSON 含 assistantId/assistantName/conversationId/modelId/generationType；`withTimeoutOrNull(5000)` 在插件线程 evaluate `__rikka_apply_transformers(kind, messagesJson, ctxJson)`。
- JS 侧链式：`fns` 依次执行，每个必须返回 Array，否则 throw；异常/非数组返回 `{ok:false,error}`；宿主对超时、非 ok、解码失败都返回**原** messages，不中断生成。多个插件 transformer 按插件 id 排序（`PluginManager.inputTransformers/outputTransformers`），同一插件内按注册顺序。
- QuickJS 无 interrupt：5s 超时只是放弃等待，死循环仍占线程。

### 定时器

- 注入的 `setTimeout/setInterval` 在 SHIM 里生成 id（`t1`…），存回调 `__rikka_timers[id]`，调 host `timer_set{id,delayMs,repeat}`；`clear*` 调 `timer_clear`。
- 宿主：共享 `TIMER_SCHEDULER`（2 线程 daemon）；每插件 `timerFutures: ConcurrentHashMap`；delay clamp 0..24h，repeat 最小 10ms；达到触发时间时若 `closed` 则跳过；若 `!isActive()`（没有助手启用该插件）则跳过（一次性不补发）；否则 `postToPlugin("__rikka_fire_timer(id)")` 到插件线程；一次性先移除，重复保留；重复用 `scheduleAtFixedRate`。
- 关闭/重载：`close()` cancel 全部 timer 并清 map；SHIM 回调抛错只记 client_error。

### Fetch

- `rikka.fetch(req)` 在 SHIM 里用 Promise；调用 host `http_fetch` 同步校验后返回 `{async:true,id}`（同步错误返回 `{error}` 并 reject）。Promise resolver 存在 `__rikka_fetch_resolvers[id]`。
- 宿主校验：URL 经 `toHttpUrlOrNull()`；权限匹配 `manifest.permissions` 里的 `http:<origin>`（必须 scheme/host/port 完全相同，path prefix 规则；声明根 `/` 放行该 origin 任意路径）；方法限 GET/POST/PUT/PATCH/DELETE/HEAD；GET/HEAD 禁 body；headers ≤64；body 可为字符串 `body` 或 `bodyBase64` 二进制（互斥、解码后 ≤2MiB）；`followRedirects` 默认 false，`maxRedirects` 0..10 默认 5；`responseType` 为 text/base64；timeoutMs clamp 1000..60000（默认 20000）。
- 执行：共享 `HTTP_CLIENT`（followRedirects=false、connect 15s/read 60s/write 30s）；`networkScope.launch` 里 `withTimeout` + OkHttp enqueue 桥接 suspend（取消时 call.cancel）；读取 body 上限 2 MiB（超限抛错）；响应 `{status,url,redirects,headers,bodyText}` 或 `bodyBase64`。
- 重定向由宿主手动循环：每一跳都重新检查 `http:<origin>` 权限并解析返回 `Location`；跨 origin 删除 Authorization/Cookie/Proxy-Authorization；303 或 301/302 POST 改 GET 并丢 body，307/308 保留方法和 body；超出 maxRedirects 或目标无权限则 reject。
- 结果通过 `postToPlugin("__rikka_resolve(id, true/false, payload)")` 回到插件线程，兑现/拒绝 Promise。失败只 log（`plugin <id> fetch ... failed`），同时 reject。关闭插件时 cancel networkScope，晚到结果不再投递。
- 不自动重试、不发送 cookie jar 特别处理（沿用共享 OkHttpClient 默认）。

### fetch 流式（fetchStream）

- 宿主 `streamPluginHttp(manifest, spec, emit)`：解析/权限/重定向/请求体规则与 `executePluginHttp` 共用 `parsePluginHttpRequest`/校验；用 `STREAM_HTTP_CLIENT`（`HTTP_CLIENT.newBuilder().readTimeout(0)`）；每跳 `withTimeout(spec.timeoutMs)` 只等响应头；打开响应后发 `Open(status,url,redirects,headers)`，读 body 发 `Chunk(data)`，结束发 `End`；响应 body null（如 204/HEAD）也 Open+End；最后 `finally` cancel Call + close Response。读取协程 Job 的 `invokeOnCompletion { call.cancel() }` 保证取消能打断阻塞 `read`。
- text：`InputStreamReader(UTF-8)` 每次读 4096 字符，避免拆多字节；base64：每次读最多 8192 字节，每块独立 `Base64.encodeToString`。无总字节限制/无响应读超时；请求体仍 ≤2MiB。
- JS `rikka.fetchStream(req, handlers)`：SHIM 同步调 `http_stream_start`，得 `{id}` 后存 `__rikka_streams[id] = {handlers, handle}`，返回 `{id, cancel()}`（不是 Promise）；`cancel()` 删表项并 host `http_stream_cancel`。回调脚本 `__rikka_stream_open/ chunk/ end/ error`；各回调独立 try/catch 记 client_error。
- JS host：`handleHttpStreamStart` parse spec → `networkScope.launch(LAZY)`，`streamPluginHttp` 每个事件 `postStreamScript`（`withContext(dispatcher)` evaluate 回调，等回调完再读下一块=背压）；`catch TimeoutCancellationException/Throwable` 在 `!closed && streamJobs[id] === thisJob` 时 post `__rikka_stream_error`；`CancellationException` 静默（用户 cancel/关闭）；`finally streamJobs.remove(id,thisJob)`；`handleHttpStreamCancel` remove+cancel。`close()` 先 cancel 全部 streamJobs 再 cancel networkScope。
- 回调脚本传 chunk：`__rikka_stream_chunk(id, JsonPrimitive(data))` 直接作为字符串参数；`onOpen` 传 info JSON 字符串在 SHIM 里 JSON.parse。
- Dex：`PluginHttpStreamListener` 四个方法默认空实现；`fetchStream` 在 dex executor 上回调，同样每块等待回调完（背压）；`PluginHttpStreamInfo` 为 status/url/redirects/headers。

### 插件设置（settings）

- `plugin.json` 的 `settings` 是 `PluginSettingField` 数组（key/label/type/description/default/options），加载/导入时由 `PluginValidation.validateSettings` 检查（key 正则、去重、类型限定 string/boolean/number/select、select 必须有 options）。
- 当前值存 `plugin-data/<id>/settings.json`；读取时 `PluginManager.readSettings` / runtime `loadSettings()` 会用 manifest 默认值补齐；保存由插件页设置 sheet → `PluginsVM.saveSettings` → `PluginManager.saveSettings`（校验并原子写入，再 `runtime.updateSettings` 热更新）。
- JS API：`rikka.settings.get(key, fallback?)`、`rikka.settings.all()`；需要权限 `"settings"`；JS 无 set。修改后 runtime 立即读到新值。
- 卸载插件仍由 delete 删除整个 `plugin-data/<id>`（含 settings.json）。

### Storage

- `filesDir/plugin-data/<id>/kv.json`；JSON object 存任意 JSON 值。首次访问懒加载到内存 map；`storage_set/remove` 持久化到 `.kv.tmp` 再 rename（失败回滚旧值）。
- 权限必须含 `"storage"`，否则 `storage_get/set/remove` 返回 `{error}`（JS 侧 throw）；key 非空 ≤256；单值 JSON ≤256KiB；总量 ≤1MiB。
- JS 与 dex 共用 `PluginStorageService`（同一 `kv.json`）：dex 侧只暴露字符串 `get/set/remove`，值按 JSON 字符串存；JS 侧仍支持任意 JSON 值。
- 卸载：`PluginManager.delete(dirName)` 在删插件目录的同时删除受影响 runtime id 与 `_plugins` 里对应 id 的 `plugin-data/<id>`。

### 插件文件（files）

- 共用 `PluginFileService(context, manifest.id)`：目录 `filesDir/plugin-files/<id>/`；JS hostCall `files_save/files_begin/files_append/files_finish/files_cancel`，先查权限 `files`；dex `ContextImpl.files` 用同一服务。
- JS `rikka.files.save({name,mime?,text|base64})` 同步落盘并返回 `{type:"document", url:"content://...", fileName, mime, size, id}`；`begin` 返回 writer `{id,fileName,mime,appendBase64,appendText,finish,cancel}`。dex 用 `PluginFiles.save/saveText/begin`、`PluginFileWriter.append/appendText/appendBase64/finish/cancel`、`PluginFileInfo.toDocumentPart()`。
- 限制：`save` ≤32MB；单文件 ≤512MB；每插件 ≤1000 文件、合计 ≤2GB、同时 ≤8 个 open writer；文件名净化非法字符、唯一前缀；MIME 按参数/扩展名猜，默认 `application/octet-stream`。`close()` 会关闭并删除未 finish 的 writer 半成品；finish 后的文件保留（卸载插件不删）。
- URI：`FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)`；`file_paths.xml` 的 `<files-path path=".">` 覆盖 `filesDir`，故 FileCard/系统应用可按 `content://` 打开。
- 未实现删除文件 API；插件读回用 `rikka.files.list()` / `rikka.files.read(id)`（均异步 Promise，需 `files` 权限；read 单文件≤12MB）或把返回的 `url` 交给 `readAttachment`（还需 `media` 权限）。

### 会话信息（session，2026-12-24）

- 权限 `"session"`：JS hostCall `session_current/session_get/session_messages/session_message` 先查 manifest 权限；dex `PluginSession` 各方法 `requirePermission("session")`。只读，不写会话/不触发生成。
- JS SHIM：`window` 插件里的 `rikka.session.current()`、`get(conversationId?)`、`messages({conversationId?, offset?, limit?} | conversationId)`、`message(messageId, conversationId?)` 或 `message({messageId, conversationId?})`；异步 Promise 复用 `__rikka_async_request` → `__rikka_resolve`（`__rikka_fetch_resolvers`）。
- 上下文解析：`conversationId` 省略用 `activeCallContext?.conversationId`（工具/事件/transformer 上下文）；定时器/fetch 回调没有上下文会返回错误 `conversationId required outside tool/event context`。无效 UUID/找不到会话/找不到消息都通过 Promise reject 或 dex Failure 回调。
- `PluginSessionService.summaryJson`：会话基本信息 + 累计 usage（prompt/completion/cached/total/contextTokens/calls；`contextTokens` 取 `contextTokensFromUsage()`）+ 当前会话模型（`assistant.chatModelId ?: settings.chatModelId`，含 provider id/name，不含 apiKey）+ ACP 状态（`acpRuntime.loadState` 的 active/total blocks、compressedTokens 合计、stats、rules 数、turn、contextWindowTokens、contextCompressionEnabled；不调用重型 status）。
- `messagesJson`：只取每个 MessageNode 当前 selectIndex 选中的消息；默认 offset=0/limit=50，limit clamp 1..200；摘要含 id/nodeId/index/role/createdAt/finishedAt/modelId/usage/partCount/partTypes/toolNames/textLength/preview（纯 text 拼接截 200 字），分页字段 total/offset/limit/hasMore/nextOffset。
- `messageJson`：在整棵 messageNodes 里按 messageId 找消息，返回 nodeId、selected（是否为该节点当前选中分支）、完整规范化 parts（text/reasoning/tool/toolCall/toolResult/serverTool/image/video/audio/document/search；tool 输出递归规范化；data: 媒体只给 `dataUrl:true,urlLength`，不给 base64）；大文本/详情按插件按需调用取。
- dex API：`context.session` 的 `current/get/messages/message` 回调在 dex executor 执行，返回 `PluginSessionResult.Success(dataJson)`/`Failure(error)`；`PluginSessionMessagesRequest(conversationId?, offset=0, limit=50)`。
- 示例验证：runtime_lab 0.3.5 `lab_session`（无参用 `current()`，带 conversationId 用 `get(id)`；再接 `messages` 和最后一条的 `message` 详情）写入 `lastSession` 与 storage。已实测 870a4f2e9：无参 current → messages(0,10) total=144/hasMore=true/nextOffset=10，详情 reasoning+text；显式 conversationId + offset=140/limit=10 → 4 条/hasMore=false/nextOffset=null，详情含工具步骤正常。

### 插件 UI（页面与工具卡，2026-12-24）

- manifest：`PluginUiSpec(pages: List<PluginUiPage(id,title,entry)>, toolCards: List<PluginToolCard(tool,entry)>)`；`PluginManifest.ui` 默认空。`PluginValidation.validateUi`：page id `[a-zA-Z0-9_-]{1,32}` 唯一；toolCard tool 满足工具名正则且唯一；entry 必须匹配 `ui/[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*.html`。`PluginManager.loadDirLocked` 在 runtime 创建前校验 entry 文件存在且 canonical 位于 `pluginDir/ui/` 内；`PluginInfo.ui` 带出（成功/失败都有）。
- 静态资源：`WebViewLocalAssets.intercept` 识别 host `plugin.rikkahub.local`，路径 `/<pluginId>/ui/...`，canonical 限制在 `filesDir/plugins/<id>/ui/`，非 `ui/`/不存在返回 404；MIME 含 html/css/js/json/svg/图片/视频/音频/字体；HTML 读文本后 `PluginUiHtml.inject` 插入 bootstrap 到 `<head>`，其他文件直接 `FileInputStream`。资源只由 WebView 拦截提供，不经文件管理器。
- WebView 限制：`WebViewState.blockExternalRequests` 在 `MyWebViewClient.shouldInterceptRequest` 中把非 `rikkahub.local`/`plugin.rikkahub.local` 的 http(s) 请求直接 403；`onNavigate` 在 `shouldOverrideUrlLoading` 处理顶层导航（UI 里非本地链接走 `openPluginExternalUrl` 的 http/https/mailto）。页面/卡片均设 webView 透明背景（Scaffold/Surface 提供 Material 背景）。
- 桥/权限：`PluginUiBridge` 持有 `PluginManager`、pluginId、pageId?、toolDataJson?、`PluginUiTheme`、onResize。`PluginManager` 新增 `uiManifest/readUiStorage/writeUiStorage/removeUiStorage/readUiSettings/notifyUi`（runtime 必须存在且权限 `storage`/`settings`/`notify`，settings 复用 `readSettings(PluginInfo)` 默认值）；`PluginRuntime` 新增 `readStorageValue/writeStorageValue/removeStorageValue`，JS/dex 委托各自 `PluginStorageService`。bridge `call` 全部异常转 `{ok:false,error}`；`context` 含 pluginId/name/version/pageId/toolName/isToolCard/theme colors；`resize` 在主线程回调并 clamp 60..1400；`tool.data` 只有工具卡可用，由 `buildPluginToolCardData` 构造 `{toolName,toolCallId,input(解析后),output(JsonInstant parts)}`。
- 页面入口：`PluginsPage.PluginCard` 在 loaded 且 ui.pages 非空时显示 `PluginPageLinks(listOf(plugin))`；`AssistantExtensionsPage` 第 4 tab「插件」在 PluginsContent 上方显示 `PluginPageLinks(enabledPlugins=assistant.enabledPlugins)`；`Screen.PluginUi(pluginId,pageId="")` 路由在 `RouteActivity` 注册 → `PluginUiPage`（pageId 空取第一个 page；missing 显示提示+BackButton；顶栏 pageTitle 回退 page.title/plugin.name；刷新；Bash `BackHandler` 在 WebView 可后退时拦截返回键）。
- 工具卡：`ChatMessageTools.ChatMessageToolStep` 顶部 `rememberPluginToolCardTarget(tool.toolName)`，`hasExtraContent` 加 `pluginCardTarget != null && tool.isExecuted`，Column 开头渲染 `PluginToolCard`；点击行打开 `ToolCallPreviewSheet` 时传 `tool: UIMessagePart.Tool?`，sheet 第一分支对 tool card 用可滚动 Column 渲染卡片。`PluginToolCard` 默认高度 160dp，WebView bridge 注入 `__RikkaHost`，`onResize` 更新 heightDp，加载中显示 LinearProgressIndicator，外部请求 403。`plugin__<id>__<tool>` 解析必须与 plugin id/tool 名一致；找不到 loaded 插件或裸工具名不匹配则回退通用预览。
- 示例 `runtime_lab` 0.3.4：`ui/index.html` + `page.js`（读取 context/settings/storage、按钮写 note/notify）+ `style.css`；`ui/stats-card.html` + `stats-card.js` 从 `rikka.tool.output` 的 text part JSON 解析 events/note/config、调用 `rikka.resize(164/176)`、`rikka.log('stats-card loaded events=...')`。`plugin.json` 的 `ui.pages=[home/Runtime Lab/ui/index.html]`，`ui.toolCards=[lab_stats/ui/stats-card.html]`。logcat `PluginUi` 可验证。
- 验证注意：phone_use 不可用，页面入口需要用户在 UI 里点；工具卡会在当前消息流内自动加载，可看 `logcat -d -s PluginUi WebView` 的 `stats-card loaded`/JS error。

### 插件 UI v2 与模型/助手 API（2026-12-24，待 CI 验证）

- **UI 异步桥**：`PluginUiBridge` 新增 `evaluateJs: ((String)->Unit)?`，`scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)`，`asyncSeq`；`__RikkaHost.call` 对 `fetch`/`files.save`/`files.list`/`files.read`/`attachment.read` 校验权限后在 scope 启动异步请求，立即返回 `{ok:true,async:true,id}`，完成后 `evaluateJs` 调 `window.__rikkaUiResolve(id,ok,payload)`；`PluginUiHtml` bootstrap 生成 `uiResolvers`/`callAsync`，`rikka.fetch`/`readAttachment`/`files.save/list/read` 返回 Promise；`close()` 取消 scope 清 resolver。`PluginUiBridge` 的 `PluginManager.uiFetch` 复用 `PluginHttp`（权限/重定向/2MB），`uiSaveFile/uiListFiles/uiReadFile/requireUiMediaPermission` 复用 `PluginFileService`/附件读取与 manifest 权限。
- **原生 slot**：`PluginUiSpec` 增 `settingsEntries: List<String>`、`inputActions: List<String>`（校验引用已存在 page id、无重复）。`PluginUiComponents.kt` 的 `rememberPluginUiSlotEntries(enabledPlugins, settingsSlot)` 从 `PluginManager.plugins` 过滤 loaded/enabled，映射 pages；`PluginSettingsEntries` 在设置页 FlowRow 显示 `AssistChip`；`PluginInputActions` 在 ChatInput 工具行显示 Surface 快捷按钮（Puzzle 图标 + page.title 或 plugin.name），点击导航 `Screen.PluginUi(pluginId,pageId)`。`SettingPage.kt` 在 `generalSettings` 后插入 `PluginSettingsEntries`；`ChatInput.kt` 工具行在 ActionIconButton 前插入 `PluginInputActions`。
- **插件设置 model 类型**：`PluginManifest.SETTING_TYPES` 加 "model"；`PluginsPage.PluginSettingsSheet` 列已启用服务商的 `ModelType.CHAT` 模型（RadioButton，默认空=当前会话模型，存模型 UUID 字符串）；provider 模型来自 `settingsFlow`。
- **模型/助手 API**：新 `PluginAiService.kt` + `plugin-api` 的 `PluginAi`/`PluginAssistants`/`PluginAiChatRequest`/`PluginAiChatMessage`/`PluginAiResult`/`PluginAssistantsResult`；JS `rikka.ai.{listProviders,listModels,chat}`、`rikka.assistants.{list,current,get}`（Promise，权限 `ai`/`assistants`）；Dex `context.ai`/`context.assistants`（异步回调，与 JS 共用 `PluginAiService`）。`chat` 非流式、300s timeout、不写会话不触发工具，可覆盖 system/模型/参数，不泄露密钥；助手 systemPrompt 原样返回。`PluginManager` 构造加 aiServiceProvider，`AppModule` 注册 `PluginAiService(get(), get(), get())`。完整语义见 API.md。
- **内置资产**：`SkillManager.BUNDLED_SKILLS = grill-me / make-a-skill / rikkahub-plugin`，marker `.bundled-skills-v2`；`PluginManager.BUNDLED_PLUGINS = runtime_lab`，marker `.bundled-plugins-v1`；复制到 `getExternalFilesDir(null)/skills` / `filesDir/plugins`，已存在同名不覆盖（用户删后不会自动补）；不自动启用插件。提交前必须把 shared 技能与 `samples/plugins/runtime_lab/` 复制到 app assets。**已随 assets 打包（runtime_lab 0.5.0）；CI 验证中**。
- 示例 `runtime_lab` 0.5.0：`lab_ai`/`lab_ai_chat`/`lab_file_read`、UI 页异步按钮；`lab_ai_chat` 改为 `async execute` + `await rikka.ai.chat`，等回复后把文本/模型作为工具结果返回并写 lastAiChat；manifest ai/assistants 权限、model 设置项 `testModel`、`ui.settingsEntries/inputActions: ["home"]`。示例 dex `hello_dex` 1.3.0 新增 `dex_ai_chat`（`PluginAsyncTool` + `context.ai.chat`），manifest 加 `ai` 权限。
- 验证清单：CI 构建通过；安装后查应用文件 `.bundled-skills-v2`/`.bundled-plugins-v1` 与 `plugins/runtime_lab`、技能目录；runtime_lab 新工具 `lab_ai`、`lab_ai_chat`、`lab_file_read`；UI 页异步按钮（fetch/files）；设置页 chip、输入框快捷按钮（需用户手点）、设置 model 选择器（齿轮）。

### 启用状态与管理

- 只存在 `Assistant.enabledPlugins`（DataStore protobuf），默认空 = 全部关闭；没有全局开关。
- 管理页只做安装/重载/卸载；开关在助手的扩展管理 → 插件 tab 和聊天扩展选择器。
- `delete(dirName)`：在 `Mutex` 内校验路径位于 plugins 下，关 runtime、删 `plugin-data/<id>`、递归删目录，再从 Settings 里所有助手 `enabledPlugins` 移除该 id。
- 重载是 **全量 reloadAll**：关闭所有旧 context，再全盘重扫。正在进行的生成若持有旧工具对象，可能拿到已关闭 runtime（报错/空结果）。

### `_enabledAnywhere` 与定时器

- `PluginManager` 的 init 协程收集 `settingsFlow` 中所有助手 `enabledPlugins` 的并集到 `_enabledAnywhere: MutableStateFlow<Set<String>>`；每个 runtime 的 `isActive` lambda 查它。
- 只有至少一个助手启用时定时器才触发；工具/提示词/transformer/事件仍按**当前发起生成的助手**的 `enabledPlugins` 过滤。开关改变后下一个 timer tick 生效。

## 导入逻辑（宿主导入，不由插件执行）

- `importZip(uri)`：读入整个 zip（`ZipInputStream`），路径规范化（`/`、去 `.`、禁 `..`），500 文件上限、单文件 8MiB 上限。
- `importFolder(treeUri)`：DocumentsContract 递归读；同样限制。
- `importFromGitHub(url, token)`：解析 owner/repo/branch/path，无 branch 先 query repo 默认分支；GitHub Contents API 递归列文件 + `download_url` 下载（`Accept: application/vnd.github+json`、User-Agent、可选 token）；超时 connect 15s / read 60s；500 文件/8MiB 限制。
- `importEntriesLocked`：用 `groupPluginSets` 找出所有（任意深度）`plugin.json`，按最长匹配前缀分组 → 一个 zip/folder 可含多个插件（仓库根也可直接当插件包导入）。
- `installPluginFilesLocked`：校验 manifest（id/apiVersion/main 路径安全）与入口文件存在；写入 `plugins/.tmp-<id>-<ts>/`，关掉旧 id runtime，删除同 id 旧目录，再 rename/copy 到 `plugins/<id>`；最后 `scanLocked()` 重扫；失败清理 tmp。同 id 更新保留 `plugin-data`。
- 路径安全：`main` 与每个 entry 校验 canonical 位于临时/插件目录内；目录名不含 `/`、`..`。
- UI 导入入口：`PluginsPage` FAB sheet → ZIP（OpenDocument `*/*`）/文件夹（OpenDocumentTree + takePersistableUriPermission）/GitHub（AlertDialog URL）。VM 用 `launchOp` 防重入，toast 显示成功/失败原因。

## 手工安装 / 调试常用命令

```sh
# 设备（root 或 termux）看插件目录；uid 动态取，别写死
APP=$(stat -c %u /data/user/0/me.rerere.rikkahub)
ls -la /data/user/0/me.rerere.rikkahub/files/plugins
ls -la /data/user/0/me.rerere.rikkahub/files/plugin-data
logcat -d -s JsPluginRuntime DexPluginRuntime PluginManager PluginUi | tail -80

# 手工装一个目录（先把源文件放到 root 能读到的位置）
DST=/data/user/0/me.rerere.rikkahub/files/plugins/<id>
rm -rf "$DST" && cp -a <源目录> "$DST"
chown -R "$APP:$APP" "$DST"
chmod -R u+rwX,go+rX "$DST"
# 然后到 插件页 点刷新（或重启 app）
```

- 从 arch 容器写设备 app 目录：容器内看不到 `/data/user/0`，可先写共享存储暂存再由 root 拷；或直接 UI 导 ZIP。共享存储路径在容器里只能走 `/storage/emulated/0/...`。
- 日志 tag：`PluginManager`（加载汇总、失败）、`JsPluginRuntime`、`DexPluginRuntime`（`loaded`、`start failed`、`[id] <log>`、`transformers ... rejected/timed out`、`fetch ... failed`、`fetchStream ... done/failed`、`stream callback failed`）。
- 例：`node --check samples/plugins/<id>/index.js`；用 `TEMPLATE.md` 的 stub 在容器里先验逻辑再装设备。
- `runtime_lab` 验证：需要本地 HTTP 服务时在设备 root/termux 起 `python3 -m http.server 8765 --bind 127.0.0.1`（返回 /hello），插件已声明 `http:http://127.0.0.1:8765`。

## 排错表

| 症状 | 所在层 | 先查 |
|---|---|---|
| 插件页红字「缺少 plugin.json / plugin.json 无效 / id 非法 / apiVersion / 重复 id」 | manifest | 文件位置、JSON、正则、是否重复 |
| 红字「main script not found」/ `start failed` | 加载 | `main` 字段、入口文件、JS 顶层报错、`registerTool` 名字非法、`on` 事件名拼错 |
| dex 插件红字「dex file not found / 非法 entry 类名 / entry 未实现 RikkaPlugin」 | 加载 | `entry`、`dex`、插件目录中 `plugin.dex|jar|apk`；看 `DexPluginRuntime` 日志 |
| 工具数/prompt 数与预期不符 | 加载 | 注册是否在顶层同步执行；重名覆盖；空 content 被忽略；priority/事件计数看日志与 runtime_lab |
| 模块加载失败 `Cannot find module ... from ...` | 模块 | 只能相对路径（`./`/`../`）；检查入口/模块所在目录与扩展名、是否越出插件目录；看 logcat 的 `start failed` 具体模块错误 |
| 插件显示正常但模型不调用 | 启用 | 助手插件 tab 是否打开；是否酒馆模式（不发工具）；enabledPlugins 是否保存 |
| 收不到事件 | 事件 | 是否顶层 `rikka.on`、事件名是否六个之一、助手是否启用该插件；事件异步，看 logcat 而非 UI |
| 定时器不动 | 定时器 | 至少一个助手是否启用该插件（`_enabledAnywhere`）；setTimeout 回调是否报错（client_error） |
| fetch 立刻 reject permission denied | 权限 | manifest 是否声明 `http:<scheme://host[:port]>`，scheme/host/port 是否完全一致、path 是否前缀 |
| fetch 卡住/超时 | 网络 | timeoutMs、设备网络/代理；不跟随重定向（3xx 直接返回）；响应 >2MiB 会失败 |
| fetchStream 一直不结束/收不到 onEnd | 流式 | 是否自己 `cancel()`；服务端是否结束流；text/base64 回调；看 logcat `fetchStream ... done/failed`；流式无总超时/无大小上限，旧流不取消会一直占着 |
| fetchStream onError timeout waiting for response headers | 流式 | 只限每跳等响应头超时：timeoutMs 1~60s；头到了以后不会因总耗时报超时，长期无数据由服务端/取消控制 |
| storage 调用 throw | 存储 | manifest permissions 是否含 `storage`；key 长度、单值 256KiB/总量 1MiB；看 kv.json 是否可写 |
| 插件设置项不显示/值不对 | 设置 | `plugin.json` settings schema 校验是否通过、权限是否含 settings、插件页齿轮、settings.json/默认值 |
| notify 没反应 / toast 不出现 | 通知 | 权限是否含 `notify`；前台仅 Activity STARTED 时 toast；后台看系统通知权限/渠道 `plugin_notification` |
| injectMessage 报 conversationId required | 消息注入 | 定时器/fetch 回调没有上下文；显式传 conversationId；工具/事件/transformer 内用当前上下文或 `execute(args, ctx).conversationId` |
| 注入消息没显示/模型没收到 | 消息注入 | `persist`（落库显示）/`modelVisible`（发给模型）/`trigger`（空闲触发）组合；生成中入 step 队列；临时消息不落库；`hidden_from_model` 会过滤模型输入 |
| transformer 不生效 | transformer | 是否顶层注册；输入/输出时机（输出只在 onGenerationFinish）；返回必须 Array；5s 超时/异常会保留原消息并 log |
| 工具返回 `plugin <id>: ...` | execute | JS 异常、参数校验；通常仍能继续运行 |
| 返回 `ok` 但期望文本不对 | execute | `execute` 是否写成 `async`/返回 Promise；是否返回数组 `{type:"text"}` |
| 状态行看不到 🔧 插件 | UI | 插件执行太快，loading 行来不及显示；不是未走分支 |
| 插件页/助手 tab 没有页面入口 | UI | `ui.pages` 是否非空、插件 loaded 且无 error；入口是插件卡或助手「扩展管理→插件」tab 的 chip；`logcat -s PluginUi` 看页面 JS 是否加载 |
| 工具步骤没有自定义卡片 | 工具卡 | `plugin__<id>__<tool>` 与 manifest `ui.toolCards[].tool`（裸工具名）是否匹配、插件是否 loaded/error==null、工具是否已执行；`PluginUi` 日志看 `/ui/stats-card.html` 是否加载 |
| 卡片白屏/高度不对 | UI | JS 是否读 `rikka.tool.output`；`rikka.resize(dp)` 60..1400；看 `PluginUi` JS error/`Card` log 与 WebViewLocalAssets 404（页面 URL 应为 `https://plugin.rikkahub.local/<id>/ui/...`）；HTML 相对资源路径是否正确 |
| 页面里 fetch/XHR/外链失败 | UI 限制 | UI v1 禁止直接网络（非本地 http(s) 返回 403）；需要数据用插件工具/事件里的 `rikka.fetch` 写 storage 或作为工具输出给卡片；顶层链接用 `rikka.openUrl` |
| `permission denied: storage/settings/notify`（UI） | UI 桥 | manifest `permissions` 没声明对应权限；UI 桥每次调用都检查 runtime 与权限；settings 只读 |
| 热重载后旧生成异常 | 生命周期 | reload 全量关闭旧 runtime；重启会话/重新生成 |

## 修改宿主时的约束

- 新插件能力要分配新的 host_call 方法名 + SHIM 函数；`hostCall` 只应在插件线程调用（evaluate 期间/工具执行期间）。异步结果必须通过 `postToPlugin` 投回插件线程，不要在 IO 线程直接碰 QuickJSContext。
- 插件 API 保持 JS 侧薄、Kotlin 侧稳定；所有异步能力（fetch/timers）要有上限与 error log；QuickJS 无 interrupt，任何 JS 入口都不能在宿主线程同步死等无限时长（transformer 已做 5s withTimeoutOrNull）。
- 所有贡献给模型的输出（tools/prompt/transformers/events）都要按 `enabledPluginIds` 过滤；管理页/开关 UI 在 `ExtensionsPage`、`AssistantExtensionsPage`、`ExtensionSelector`。
- 定时器/网络生命周期跟随 runtime：`close()` 必须 cancel timers、networkScope，并在超时内 destroy ctx；重载/卸载/关闭都要保持失败隔离（单插件 load 失败不影响其他插件）。
- UI 插件（v1）：静态文件仅放 `filesDir/plugins/<id>/ui/`，由 `WebViewLocalAssets` 在 host `plugin.rikkahub.local` 提供；entry 必须在加载时用 canonical 限制在 ui 目录内；不要放开 UI 的远程请求（`blockExternalRequests` 保持 true）。新 UI bridge 方法须在 `PluginUiBridge` 声明、校验 manifest 权限、把异常转 JSON；HTML bootstrap（`PluginUiHtml`）与 API.md 必须同步。页面/卡片使用 `WebViewState` 的 `blockExternalRequests`/`onNavigate`；工具卡映射用裸工具名（`plugin__<id>__<tool>` 解析后）并且工具仍要正常注册。
- 改完更新 API.md / TEMPLATE.md / 示例，并走 rikkahub-plus 的 CI 与装包流程。
