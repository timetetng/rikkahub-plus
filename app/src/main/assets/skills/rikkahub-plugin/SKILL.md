---
name: rikkahub-plugin
description: rikkahub 插件系统的架构、现有 API、写插件、导入/启用/卸载、排错与改宿主前必读。当用户说「写插件」「装插件」「插件不生效」「改插件系统」「插件 API」时用它。
---

# rikkahub-plugin — 插件系统说明与操作

一句话：**写插件看 [API.md](API.md)，改宿主看 [REFERENCE.md](REFERENCE.md)**。截至 2026-12-24（v3.0.0 / main）：已实现 JS 工具（text/image/document/video/audio 多 part，同步或 Promise 异步 execute）、CommonJS 多文件模块、提示词片段、事件钩子（on/off；14 种，含 app/屏幕/会话/user.message 全局事件）、定时器、`rikka.fetch`、`rikka.fetchStream`、`rikka.ws`（WebSocket 客户端，ws 权限）、`rikka.addUserMessageInterceptor`（接管用户消息、不触发模型回复）、`rikka.readAttachment`（读附件→base64，media 权限）、`rikka.files`（`save/begin` 落盘、`list()/read()` 读取，files 权限）、`rikka.session`（只读会话摘要/消息摘要分页/单条详情，session 权限）、`rikka.ai`（列服务商/模型、非流式 chat）、`rikka.assistants`（只读助手卡），storage、插件设置（含 model 类型）、输入/输出 transformer、消息注入（text 或 parts，role 支持 user/system/assistant）与通知、按助手启用与插件管理页、直链视频/音频（part.metadata.headers）；另已接入 Kotlin/dex 插件（与 JS 对齐：工具/异步工具/提示词/事件/日志/storage/settings/定时器/fetch/fetchStream/transformer/notify/injectMessage/files/session/ai/assistants，示例 `hello_dex` 1.3.0）。UI 插件 v1/v2：`ui.pages`/`ui.toolCards` 本地静态页与工具卡（虚拟域 `https://plugin.rikkahub.local/<id>/ui/...` + `window.rikka` 同步桥 + 异步 Promise `fetch/readAttachment/files`）；新增原生入口 `ui.settingsEntries`（设置页入口）、`ui.inputActions`（输入框快捷按钮）。首次启动内置技能（grill-me/make-a-skill/rikkahub-plugin）与示例插件 `runtime_lab`（0.5.0）会在包内自动释放到 app 共享技能目录/插件目录（不自动启用）。

## 按需读

- [REFERENCE.md](REFERENCE.md) — 架构、源码地图、加载/启用/导入/事件/定时器/网络/存储流程、排错
- [API.md](API.md) — `plugin.json`、全部 JS API、权限、易错行为、硬限制、未实现
- [TEMPLATE.md](TEMPLATE.md) — 可直接抄的插件骨架 + 本地测试片段

## 步骤

### A. 写 / 改插件

1. 读 API.md，在 `samples/plugins/<id>/`（仓库 `/root/ws/rikkahub-plus/samples/plugins/`）或新目录按 TEMPLATE.md 写 `plugin.json` + `index.js`；拆文件用 CommonJS `require("./lib/x")`，相对插件目录、支持 `.js`/`.json` 与目录 `index.js`。
2. 本地校验：`node --check index.js`（有子模块也逐个 check）、`python3 -m json.tool plugin.json`，并用 TEMPLATE.md 的 node stub 实际跑 execute。Kotlin/dex 插件改用 `plugin-api` 编译成 APK（参考 `samples/dex-plugin/`），`plugin.json` 写 `entry`/`dex`；能力范围与限制见 API.md 第 7 节。
   **完成判据**：校验命令 0 退出，样例输入返回预期文本数组。
3. 安装：优先 UI（扩展管理 → 插件 → FAB 导入 ZIP/文件夹/GitHub）；手工装则把目录拷到 `/data/user/0/me.rerere.rikkahub/files/plugins/<id>` 并 `chown` 为 app uid，再到插件页点刷新。
   **完成判据**：插件卡出现、无红字错误、工具/提示词数与代码一致。
4. 到该助手的「扩展管理 → 插件」tab 打开开关（启用按助手存 `enabledPlugins`，默认关），然后在会话里调用/让模型调用工具。
   **完成判据**：开关为开；`plugin__<id>__<name>` 调用返回预期内容；事件/定时器/transformer 可在 logcat 看到日志。
5. 若插件带 `ui`：页面/工具卡文件放插件目录 `ui/` 下，`ui.pages[].entry` / `ui.toolCards[].entry` 写成 `ui/...html`（工具卡的 `tool` 用裸工具名）；`ui.settingsEntries` / `ui.inputActions` 列 page id（设置页 chip/输入框快捷按钮）。页面入口仍在插件卡和助手插件 tab；工具卡显示在工具步骤与详情弹窗。UI 调试看 `logcat -d -s PluginUi WebView | tail -80`。
   **完成判据**：页面/卡片加载正常且无 `PluginUi` JS error；`window.rikka.context` 字段正确。

### B. 导入 / 更新 / 卸载

- 同 id 重新导入 = 覆盖更新；旧 runtime/目录替换，助手的 enabled 与 `plugin-data/<id>` 保留。改完磁盘文件后到插件页点顶部刷新（全量重载，不用重启 app）。
- 卸载走插件卡删除：关闭 runtime、删插件目录与 `files/plugin-data/<id>`，并从所有助手的 `enabledPlugins` 移除。
- GitHub 导入用设置里的 `githubToken`；支持 `github.com/o/r`、`/tree/<branch>/<path>`、`/blob/...`、`raw.githubusercontent.com`；可一个仓库/子目录导入多个插件。
  **完成判据**：插件页条目与 `/data/user/0/me.rerere.rikkahub/files/plugins/` 一致；日志无 `start failed`。

### C. 改插件系统本体

1. 先读 REFERENCE.md 的源码地图；改代码流程（commit → push main → CI → 下载 apk → 后台装包）走技能 `rikkahub-plus`。
2. 新能力必须同时改：Kotlin 宿主（经 `PluginManager`/`PluginRuntime` 实现，按 `enabledPlugins` 过滤）、API.md、TEMPLATE/示例；能加单测就加。JS 与 Kotlin/dex 的入口分别是 `JsPluginRuntime`、`DexPluginRuntime`；纯 JS 示例不跑 CI。
   **完成判据**：CI 单测与 release 构建通过；新 API 在 API.md 有对应说明且示例可用。

### D. 排错

1. 先看插件页红字 + `logcat -d -s JsPluginRuntime DexPluginRuntime PluginManager ChatService | tail -80`，按 REFERENCE.md「排错」表定位层（manifest / 加载 / 启用 / execute / 事件 / fetch / storage / notify / inject）。
2. 常见：没启用、`plugin.json` 缺字段、id/tool 名不合正则、JS 顶层抛错、异步工具 Promise reject/超时（日志 `plugin <id>: ...`）、async `execute` 超过 600 秒未 resolve、fetch 没在 manifest 里声明 `http:<origin>`、storage 没声明 `storage`。
   **完成判据**：能说出卡在哪一层，并用修正后的插件复测通过。

## 规则

1. 写文档/示例以 `JsPluginRuntime.kt`/`DexPluginRuntime.kt`/`PluginManager.kt` 的实际代码为准；未实现的只放 API.md「未实现」。
2. 插件 JS 在每插件独立单线程 QuickJS 里执行：`registerTool` 的 `execute` 可同步返回 part 数组（text/image/document/video/audio），也可 `async`/返回 Promise（宿主等待 resolve 的数组，最多 600 秒；reject/超时转工具错误，等待期间上下文由宿主保留）；`rikka.fetch/fetchStream`、`rikka.session.*`、`rikka.ai.*`、`rikka.assistants.*`、`rikka.files.list/read` 返回 Promise，可在异步 `execute` 里直接 `await`。事件/定时器回调异步执行。别在回调里做长同步循环（会卡住该插件线程，QuickJS 无 interrupt）。
3. 工具/提示词/事件/transformer 注册必须在顶层同步执行（启动结束时快照）；`setTimeout`/`setInterval` 可在顶层或回调里调用。输出 transformer 只在一步生成结束（`onGenerationFinish`）调用，不是每个流式 chunk。
4. 插件文件只放 app 的 `files/plugins/` 或通过 UI 导入；Download 是禁区。手工安装必须 chown 成 app 的 uid（动态 `stat -c %u`，别硬编码）。插件存储由宿主写在 `files/plugin-data/<id>/kv.json`（设置写 `settings.json`），插件 JS 不能直接碰文件。
5. 网络是 `rikka.fetch` 和 `rikka.fetchStream`，且要在 `plugin.json` 的 `permissions` 显式声明 `http:<scheme://host[:port][/path]>`；默认不跟随重定向（`followRedirects:true` 逐跳检查权限），不自动重试；普通 fetch 请求/响应上限 2 MiB；流式 fetchStream 返回 `{id,cancel()}`，timeoutMs 只限等待响应头，打开后无总超时/大小上限，回调 `onOpen/onChunk/onEnd/onError` 在插件线程执行且有背压，用完记得 cancel；二进制用 `bodyBase64`/`responseType:"base64"`（流式每块独立 base64）。
6. 定时器只在「至少一个助手启用该插件」时触发；卸载插件会删除它的 storage 数据。
7. 新建/修改后按 make-a-skill 的流程同步私有副本并报告；新技能要用户在「助手扩展管理 → Agent Skills」勾选后才能 `use_skill`。
8. Kotlin/dex 插件：`plugin-api` 是 app 的 `implementation` + 插件 `compileOnly`，不要把 API 打进插件 APK；入口类需有无参构造并实现 `RikkaPlugin`；`DexPluginRuntime` 已补齐工具/提示词/事件/日志、storage/settings/定时器/fetch/fetchStream/transformer/notify/injectMessage/files/session/ai/assistants（与 JS 对齐），但 transformer 传入/返回 JSON 字符串，JVM 类加载器不会被卸载；`context.ai` 非流式 chat（`ai` 权限）、`context.assistants` 只读助手卡（`assistants` 权限）。
9. 消息/通知 API：`rikka.notify` 需 `notify` 权限（前台 toast/后台系统通知），`rikka.injectMessage` 需 `message` 权限；工具 `execute(args, ctx)` 有 `{conversationId, assistantId}` 上下文，事件/transformer 也有；定时器/fetch 回调没有上下文，必须显式传 `conversationId`。`persist`/`modelVisible`/`trigger` 分别控制落库显示、发给模型、空闲触发；生成中注入排队到下一个 step 边界。详见 API.md。
10. UI 插件 v2（2026-12-24）：manifest 顶层 `ui`，静态文件只放插件目录 `ui/`；页面/工具卡都是本地 WebView 页面（`https://plugin.rikkahub.local/<pluginId>/ui/...`），宿主自动注入基础 CSS 变量和 `window.rikka` 桥。storage/settings/notify/log/openUrl/resize/tool 同步；`rikka.fetch`（需 `http:` 权限）、`rikka.readAttachment`（需 `media`）、`rikka.files.save/list/read`（需 `files`）返回 Promise（宿主异步桥 `__RikkaUiResolve`）；仍无 `injectMessage`/`settings.set`，非本地 http(s) 子资源请求仍 403。工具卡用 `rikka.tool`；`rikka.resize(dp)` 仅工具卡（60..1400）。`ui.settingsEntries` 在设置页、`ui.inputActions` 在输入框工具行显示快捷按钮；改 UI 宿主见 REFERENCE.md「插件 UI v2」。
