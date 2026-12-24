# API — 插件清单与 JS API

**以本文件为准**：截至 2026-12-24（v3.0.0 / main），插件 JS 可用：工具（text/image/document/video/audio 多 part）、CommonJS 多文件模块（`require`/`module.exports`）、提示词片段、事件（on/off；含 app/屏幕/会话/user.message 全局事件）、定时器、`rikka.fetch`（重定向/二进制）、`rikka.fetchStream`（流式响应）、`rikka.ws`（WebSocket 客户端）、`rikka.addUserMessageInterceptor`（接管用户消息、不触发模型回复）、storage、`rikka.settings`、输入/输出 transformer、`rikka.notify`、`rikka.injectMessage`（text 或 parts，role 支持 user/system/assistant）、`rikka.readAttachment`、`rikka.files`（落盘 + list/read）、`rikka.session`（只读会话）、`rikka.ai`（列模型/非流式 chat）、`rikka.assistants`（读助手卡）。另已接入 Kotlin/dex 插件（见第 7 节），能力与 JS 侧对齐：工具、提示词、事件、storage、settings、定时器、fetch/fetchStream、transformer、notify/injectMessage（user/system）、files、session、ai、assistants；**ws 与 user message 拦截目前只有 JS 侧**。UI 插件 v1/v2：`plugin.json` 的 `ui.pages` / `ui.toolCards` 在本地虚拟域加载 `ui/` 静态页/工具卡，`window.rikka` 同步桥 + 异步 `fetch`/`files`/`readAttachment`，并支持 `ui.settingsEntries`（设置页入口）与 `ui.inputActions`（输入框快捷按钮）原生 slot。未实现的能力见文末，别当现有 API 写。

## 1. 目录与 plugin.json

插件目录：`<app filesDir>/plugins/<目录>/`，至少两个文件：

```text
<plugin-dir>/
├── plugin.json
├── index.js
└── lib/helper.js        # 可选：require 引用的模块
```

`plugin.json`（字段大小写敏感；未知字段忽略）：

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `id` | string | 必填 | 插件唯一 id：`^[a-z0-9_-]{1,32}$`；决定工具前缀、启用键、存储目录 |
| `name` | string | `""` | 显示名；空则用 id / 目录名 |
| `version` | string | `""` | 仅显示 |
| `apiVersion` | int | `1` | 目前必须为 `1`，否则加载失败 |
| `description` | string | `""` | 显示在插件卡 |
| `main` | string | `"index.js"` | 入口 JS 的相对路径，必须位于插件目录内且存在（`entry` 非空时不需要） |
| `entry` | string | `""` | Kotlin/dex 插件入口类名；非空时改用 `DexPluginRuntime`，必须是 `RikkaPlugin` 实现且有无参构造 |
| `dex` | string | `""` | dex 文件名（相对插件目录）；空则自动找 `plugin.dex` / `plugin.jar` / `plugin.apk` |
| `permissions` | string[] | `[]` | 检查 `storage`、`settings`、`notify`、`message`、`media`、`files`、`session`、`ai`、`assistants` 与 `http:<origin>`、`ws:<origin>`（见下） |
| `settings` | object[] | `[]` | 可选，用户可在插件页编辑的配置项；字段 `key`（`^[a-zA-Z0-9_-]{1,48}$`）、`label`、`type`（string/boolean/number/select/model）、`description`、`default`、`options`（select 用 `{value,label}[]`） |
| `ui` | object | `{}` | 可选 UI：`pages`（`{id,title,entry}`）、`toolCards`（`{tool,entry}`）、`settingsEntries`（page id 列表，设置页入口）、`inputActions`（page id 列表，输入框快捷按钮）；entry 必须为 `ui/...html` 且文件存在（见下） |

权限格式：

- `"storage"` — 允许 `rikka.storage.get/set/remove`；没有它调用会 throw。
- `"settings"` — 允许 `rikka.settings.get/all`；没有它调用会 throw。
- `"notify"` — 允许 `rikka.notify` 发通知；没有它调用会 throw。
- `"message"` — 允许 `rikka.injectMessage` 注入消息；没有它调用会 throw。
- `"media"` — 允许 `rikka.readAttachment` 读附件内容；没有它调用会 throw。
- `"files"` — 允许 `rikka.files.save/begin` 生成文件并写入插件专属目录；没有它调用会 throw。
- `"session"` — 允许 `rikka.session.current/get/messages/message` 读取会话与消息（只读）；没有它 Promise 会被 reject `permission denied: session`。
- `"ai"` — 允许 `rikka.ai.listProviders/listModels/chat`；没有它 Promise 会被 reject `permission denied: ai`。
- `"assistants"` — 允许 `rikka.assistants.list/current/get`；没有它 Promise 会被 reject `permission denied: assistants`。
- `"http:<url>"` — 允许 `rikka.fetch` 访问该 origin。例：`"http:https://api.github.com"`、`"http:http://127.0.0.1:8765"`。规则：scheme、host、port 必须完全一致；路径是前缀（声明根 `/` 则整个 origin 都可访问；声明 `/v1` 则只允许 `/v1` 及 `/v1/...`）。
- `"ws:<url>"` — 允许 `rikka.ws.connect` 连接该 origin。例：`"ws:ws://127.0.0.1:18765"`。规则同 `http:<url>`：scheme（ws/wss）、host、port 必须一致，路径按前缀匹配。

其他：

- 导入时要求入口文件（`main`）在包里；手工装时同样要存在。
- 一个插件一个 `id`；导入同 id 会覆盖旧目录。
- 支持 CommonJS 多文件模块：入口和模块里用 `require("./path")`，导出用 `exports.x = ...` / `module.exports = ...`。
- `require` 只接受相对路径（`./`、`../`，以及 `.`/`..`）；自动补 `.js`/`.json`，目录会找 `index.js`；`.json` 模块导出解析后的值；同一模块只执行一次，循环 `require` 返回已创建的 `exports`。
- 禁止裸包名（如 `require("fs")`、`require("lodash")`）、绝对路径、`..` 越出插件目录、`.js/.json` 之外的文件；单模块文件上限 8 MiB（与导入单文件限制一致）。
- 每个模块有 `__filename`（插件内相对路径，如 `lib/helper.js`）和 `__dirname`（如 `lib`，入口为 `.`）；没有 ESM `import`/`export`，拆文件请用 CommonJS。
- 插件数据存在 `<app filesDir>/plugin-data/<id>/kv.json`，由宿主管理；卸载插件会删掉该目录。

Kotlin/dex 插件目录至少包含 `plugin.json` + dex 文件（`plugin.dex` / `plugin.jar` / `plugin.apk`，或 `dex` 指定）；`entry` 非空时不再要求 `index.js`。入口类必须实现 `me.rerere.rikkahub.plugin.api.RikkaPlugin`。

### UI 页面与工具卡（`ui` 字段）

```json
"ui": {
  "pages": [
    { "id": "home", "title": "Runtime Lab", "entry": "ui/index.html" }
  ],
  "toolCards": [
    { "tool": "lab_stats", "entry": "ui/stats-card.html" }
  ]
}
```

- 目录：所有 UI 文件放插件目录下 `ui/`，例如 `plugins/<id>/ui/index.html`、`style.css`、`page.js`、`stats-card.html`。加载时校验 entry 为 `ui/` 下的 `.html` 文件且存在/没有越出 `ui/`。
- 地址：页面/卡片由本地虚拟域提供，当前页面 URL 形如 `https://plugin.rikkahub.local/<pluginId>/ui/index.html`；HTML 里的 CSS/JS/图片用相对路径（`style.css`、`page.js`）即可。只允许 `ui/` 下的本地文件；非本地 http(s) 请求会被拦截为 403，顶层外链交给系统浏览器/邮件。
- `pages`：`id` 满足 `^[a-zA-Z0-9_-]{1,32}$` 且唯一；`title` 可空（入口按钮/顶栏回退用）；`entry` 是相对 `ui/...html`。页面入口由插件卡/助手「扩展管理 → 插件」tab 的 chip 打开（`Screen.PluginUi(pluginId,pageId)`）。
- `toolCards`：`tool` 写**裸工具名**（例如 `lab_stats`，不是 `plugin__runtime_lab__lab_stats`），每个 tool 至多一个；工具执行完成后，消息里的工具步骤和工具详情弹窗会渲染自定义卡片。**工具本身仍要正常用 `rikka.registerTool` / dex 注册**；卡片只是替代通用预览。
- `settingsEntries` / `inputActions`：page id 列表（不能重复，必须引用已声明的 `pages`）；`settingsEntries` 在应用设置页显示入口 chip，`inputActions` 在当前助手启用的插件对应页显示输入框工具行快捷按钮。仅当插件被当前助手启用时显示。
- 不需要为 `ui` 额外声明权限；`window.rikka` 里涉及 storage/settings/notify/http/files/media 的调用仍按 manifest `permissions` 逐个检查（缺权限会 throw / Promise reject，见第 3 节）。
- JS 与 Kotlin/dex 插件都可使用 `ui`（由宿主的静态文件代理 + WebView 提供，不改插件代码）。

## 2. JS 运行环境

- 引擎：QuickJS（wrapper `wang.harlon.quickjs:wrapper-android:3.2.3`，2024-02-14 快照），ES2020 级别：有 `JSON`、`Math`、`Date`、`RegExp`、`Promise`、`BigInt`、`Map/Set` 等。
- 每插件独立单线程（`plugin-<id>`）+ 独立 QuickJSContext；全局对象不共享；内存上限 64 MiB。
- 宿主注入的全局：`rikka.*`、`setTimeout`/`setInterval`/`clearTimeout`/`clearInterval`。
- 入口与每个模块被包在 CommonJS 函数里，参数为 `exports`、`module`、`require`、`__filename`、`__dirname`；顶层 `var`/`let`/`const` 是模块作用域（回调闭包可访问），不再是全局。
- 没有：`queueMicrotask`、全局 `fetch`、`structuredClone`、ESM `import`/`export`、全局 `require`/`module`、`console`、文件系统。用 `rikka.fetch`、`rikka.log`，拆文件用 CommonJS `require`。
- **注册类 API 要在顶层同步调用**（`registerTool`、`addSystemPromptSection`、`on`、`addInputTransformer`、`addOutputTransformer`、`addUserMessageInterceptor`）：启动 `evaluate` 结束时宿主会快照工具/提示词/事件/transformer/interceptor 列表；之后在回调里再注册不会进入工具/提示词列表。`setTimeout`/`setInterval` 可在顶层或回调里调用。
- 内部全局 `__host_call`、`__rikka_*` 是实现细节，别直接调用。

## 3. API

### `window.rikka`（UI 页面 / 工具卡）

UI HTML 由宿主自动注入基础 CSS 变量和 `window.rikka` 桥（调用 `__RikkaHost`）。storage/settings/notify/log/openUrl/resize/tool 是**同步返回**；`rikka.fetch`、`rikka.readAttachment`、`rikka.files.save/list/read` 返回 **Promise**（走宿主异步桥，结果通过 `window.__rikkaUiResolve` 回注；复用 manifest 的 http/files/media 权限与限额）。页面与工具卡结构相同，工具卡额外有 `rikka.tool`。

```js
var ctx = rikka.context;        // {pluginId,name,version,pageId,toolName,isToolCard,theme:{dark,...}}
rikka.log("hello from UI");    // logcat tag PluginUi，格式 [<id>] hello
rikka.storage.set("note", "hi");
var note = rikka.storage.get("note");
rikka.settings.all();          // 只读
rikka.notify("正文", "标题");  // 需 notify 权限
rikka.openUrl("https://example.com"); // 仅 http/https/mailto，交给系统
```

| 成员 | 说明 / 权限 |
|---|---|
| `rikka.context` | 静态对象：`pluginId`、`name`、`version`、`pageId`（页面时非空）、`toolName`（工具卡时非空）、`isToolCard`、`theme` |
| `rikka.storage.get(key)` / `set(key, value)` / `remove(key)` | 读写插件自己的 KV（同 `rikka.storage` 的 `kv.json`，值任意 JSON）；需 `storage` 权限，限制同 storage（key ≤256、单值 ≤256KiB、总量 ≤1MiB） |
| `rikka.settings.get(key)` / `all()` | 只读当前插件设置（manifest 默认值 + 已保存值）；需 `settings` 权限；**无 set**（由插件页齿轮编辑） |
| `rikka.notify(text, title?)` | 发通知（前台 toast/后台系统通知）；需 `notify` 权限；无当前会话上下文 |
| `rikka.log(message)` | 写到 logcat tag `PluginUi`，`[<pluginId>] <message>`；JS 的 `error`/`unhandledrejection` 也会自动转日志 |
| `rikka.resize(heightDp)` | 只对工具卡高度生效：传入 dp（数字），clamp 60..1400；页面忽略。工具卡默认 160dp |
| `rikka.openUrl(url)` | 仅 `http`/`https`/`mailto`；放到系统浏览器/邮件，拒绝其他 scheme |
| `rikka.tool` | 仅工具卡：`{toolName, toolCallId, input, output}`。`input` 是解析后的 JSON（解析失败则是原字符串）；`output` 是 part 数组（text/image/document/video/audio，同 `execute` 返回值）。页面为 `null` |
| `rikka.fetch(request)` | 返回 Promise；参数/权限/重定向规则与插件 JS 的 `rikka.fetch` 相同（需 manifest `http:<origin>`）；成功得到 `{status,url,redirects,headers,bodyText|bodyBase64}` |
| `rikka.readAttachment(url)` | 返回 Promise；需 `media` 权限；结果 `{mime,size,base64}`，≤12MB |
| `rikka.files.save(req)` | 返回 Promise；`{name,fileName?,mime?,text|base64}`（text/base64 互斥），需 `files` 权限；结果同 JS `rikka.files.save`（`{type:"document",id,url,fileName,mime,size}`） |
| `rikka.files.list()` | 返回 Promise；`{files:[{type:"document",id,url,fileName,mime,size}]}`；需 `files` 权限 |
| `rikka.files.read(id)` | 返回 Promise；`{type,id,url,fileName,mime,size,base64}`，单文件 ≤12MB；需 `files` 权限 |

- 宿主注入的 CSS 变量（由 Material 主题色实时给出）：`--rikka-surface`、`--rikka-surface-container`、`--rikka-surface-container-high`、`--rikka-on-surface`、`--rikka-on-surface-variant`、`--rikka-primary`、`--rikka-primary-container`、`--rikka-on-primary-container`、`--rikka-outline`、`--rikka-error`；同时设置 `html[data-rikka-theme="dark|light"]`。基础样式默认 `html/body` 透明、系统字体，可直接覆盖。
- 限制与注意：UI 运行在 WebView JS 环境，**不是** QuickJS 插件线程；`rikka.*` 同步桥调用回宿主校验权限/读写；异步调用经 `__rikkaUiResolve` 注入 Promise 结果，桥关闭（离开页面/卡片）后不投递。UI 仍无 `injectMessage`、`settings.set`；非本地 http(s) 子资源请求仍被 WebView 拦截（403），要访问网络请用 `rikka.fetch`，需要图片/附件先 `rikka.readAttachment` 再生成 blob/data URL。
- 原生入口：`ui.settingsEntries` 在设置页作为 chip；`ui.inputActions` 在输入框工具行作为快捷按钮；两者只在当前助手启用该插件时显示，并导航到对应 `Screen.PluginUi` 页面。
- 调试：`logcat -d -s PluginUi WebView | tail -80`；`rikka.log` 可直接看。错误会以 JS error 形式出现在 `PluginUi`。
- 工具卡生命周期：工具每执行完成后渲染；WebView 内 JS 应自己读取 `rikka.tool.output`。若输出超过卡片高度可调 `rikka.resize(...)`；卡片本身不要滥用高度（页面可滚动）。

### `rikka.registerTool(def)`

```js
rikka.registerTool({
  name: "roll_dice",                 // 必填，^[a-zA-Z0-9_-]{1,48}$
  description: "掷骰子",             // 可选，默认 ""
  parameters: {                      // 可选，必须是对象（JSON Schema）
    type: "object",
    properties: {
      sides: { type: "integer", description: "面数 2~1000", default: 6 },
      count: { type: "integer", description: "个数 1~20", default: 1 }
    },
    required: []
  },
  execute: function (args) {         // 必填：同步返回 part 数组，或返回 Promise（async function）
    // args 是模型传来的 JSON 参数（已 JSON.parse）
    return [{ type: "text", text: "1d6: [4]" }];
  }
});
```

- 返回工具名（string）；重名会在同一插件内覆盖旧定义；名字非法会 throw（导致插件加载失败）。
- 工具在模型侧 / code mode 中的名字：`plugin__<插件 id>__<tool 名>`（例：`plugin__dice__roll_dice`）。
- `parameters` 只把 `properties` 与 `required` 交给宿主 `InputSchema.Obj`；标准 JSON Schema 写法放在 `properties` 里即可。省略 `parameters` 时为空对象参数。
- `execute(args, ctx)` 可同步返回 part 数组，也可返回 Promise（如 `async function`）：
  - `{type:"text", text:"..."}`。
  - `{type:"image", url:"..."}` 或 `{type:"image", data:"<base64>", mimeType:"image/png"}`（`data` 上限 4,000,000 字符）。
  - `{type:"document", url:"...", fileName:"...", mime:"..."}`（`fileName` 必填或默认 `file`）。
  - `{type:"video", url:"..."}` / `{type:"audio", url:"..."}`（也支持 `data`+`mimeType`，`data` 上限 4,000,000 字符）；`url` 可为 http(s) 直链（应用内 ExoPlayer 播放）或本地文件；可选 `metadata: { headers: { "Referer": "..." } }` 给播放器的 HTTP 请求头。
  - 其他类型会被丢弃；没有任何有效 part 时宿主得到 `plugin <id>: empty parts`。
  - 同步返回 `undefined` 或 `null` → 结果为 `ok`。
  - **异步工具**：`execute` 返回 Promise 时，宿主挂起等待结果，最多 600 秒；Promise resolve 的 part 数组作为工具结果，reject/抛错 → `plugin <id>: <错误信息>`，超时 → `plugin <id>: tool <name> timed out after 600s`。等待期间插件线程可继续处理回调，可直接 `await rikka.fetch(...)`、`await rikka.ai.chat(...)`、`await rikka.files.list()` 等；Promise 继续执行时保留工具的调用上下文。
  - 抛异常/拒绝 → 工具结果为文本 `plugin <id>: <错误信息>`；插件保持加载，不会自动卸载。
  - 不检查参数类型：模型可能漏字段/传字符串；自己写默认值与范围钳制。
- 异步工具示例：

```js
rikka.registerTool({
  name: "ask_model",
  description: "调用一次模型并返回文本",
  parameters: { type: "object", properties: { prompt: { type: "string" } }, required: ["prompt"] },
  execute: async function (args) {
    var res = await rikka.ai.chat({ messages: [{ role: "user", content: String(args.prompt || "") }] });
    return [{ type: "text", text: res.text || "" }];
  }
});
```
- `needsApproval` 固定 false，不能自定义。

### `rikka.addSystemPromptSection(section)`

```js
rikka.addSystemPromptSection({
  id: "brief",            // 可选，仅标识，宿主不用于去重
  content: "插件 brief 已启用：……",
  priority: 100           // 可选，默认 100；越大越靠前
});
```

- `content` 必须是非空字符串（纯空白会被静默忽略）；重复调用会追加多段。
- 仅在插件所属助手启用该插件时注入；拼在 system prompt 的工具 prompt 之后（普通/酒馆/fallback 三处都走）。
- 排序：所有启用插件的 prompt 段按 `priority` 降序，再按插件 id、注册顺序升序；`priority` 会被限制在 ±1,000,000。
- 插件间启用状态按助手的 `enabledPlugins`；没有删除/替换 API，改内容要改代码并重载插件。

### `rikka.on(event, handler)`

```js
rikka.on("tool.after", function (payload) {
  rikka.log("tool " + payload.toolName + " ok=" + payload.ok);
});
```

- `event` 只能是以下之一：`generation.start`、`generation.end`、`step.start`、`step.end`、`tool.before`、`tool.after`；以及全局事件 `app.start`、`app.foreground`、`app.background`、`screen.on`、`screen.off`、`conversation.created`、`conversation.deleted`、`user.message`；写错会 throw（加载失败）。
- `handler(payload)` 在插件线程上异步执行；返回的 event id 可通过 `rikka.off(id)` 退订。
- 公共 payload 字段：`conversationId`（string 或 null）、`assistantId`（string）。
- 各事件额外字段：
  - `generation.start`：无（只含公共字段）
  - `generation.end`：`ok`（boolean）、`error`（仅在失败时存在）
  - `step.start` / `step.end`：`stepIndex`（integer）
  - `tool.before`：`stepIndex`、`toolName`、`toolCallId`、`inputPreview`（最多 2048 字符）
  - `tool.after`：`stepIndex`、`toolName`、`toolCallId`、`ok`、`durationMs`、`error`（失败时）
- 全局事件（app/屏幕/会话/user.message）的派发对象：**任意助手**的 `enabledPlugins` 并集里启用了该插件即收到；会话类事件仍按 payload 的 conversationId/assistantId 区分。
  - `app.start`：进程启动（插件加载完后）；`app.foreground` / `app.background`：进程前后台切换（ProcessLifecycleOwner）；`screen.on` / `screen.off`：屏幕亮灭广播。
  - `conversation.created` / `conversation.deleted`：`{conversationId, assistantId}`（随公共字段给出）。
  - `user.message`：用户发消息落库后触发，额外字段 `messageId`、`text`（纯文本拼接，可能为空串）、`parts`（数组：`{type:"text",text}`、`{type:"image"|"video"|"audio",url,mime?,size?}`、`{type:"document",url,fileName,mime,size?}`，媒体只给指针与元信息，要内容用 `rikka.readAttachment`）。每次用户发消息触发一次，只带该条内容；不阻塞发送、不能改消息（要改用 input transformer）。
- 只有助手启用该插件时才会收到事件；事件是异步派发，`handler` 抛错只会记 `client_error` 日志，不会卸载插件/中断生成。

### `addInputTransformer(fn)` / `addOutputTransformer(fn)`

```js
rikka.addInputTransformer(function (messages, ctx) {
  // messages: 消息数组；必须返回数组（通常是原 messages 或其修改副本）
  return messages;
});

rikka.addOutputTransformer(function (messages, ctx) {
  return messages;
});
```

- `messages` 是 `UIMessage` 的 JSON 数组（与宿主内 `@Serializable UIMessage` 结构一致：`role`、`parts` 等）；返回非数组会被判失败。
- `ctx`：`{ assistantId, assistantName, conversationId, modelId, generationType }`。
- 输入 transformer 在发送给模型前依次执行；输出 transformer 只在**一步生成结束**（`onGenerationFinish`）执行，不处理流式中间 chunk。
- 多个插件按插件 id 排序执行；同一插件内按注册顺序链式执行。任一插件 transformer 抛错/返回非数组/超时（5 秒），该插件此次变换失败，宿主保留原消息（不中断生成）。
- 5 秒超时只是协程等不到结果就放弃，QuickJS 没有 interrupt：同步死循环仍会占住插件线程；别写重计算。
- transformer 运行时可能仍用同一插件线程，千万不要在其中调用自己的工具/等待自身事件。

### `rikka.addUserMessageInterceptor(fn)`

```js
rikka.addUserMessageInterceptor(function (payload) {
  // payload：与 user.message 事件相同 {conversationId, assistantId, messageId, text, parts}
  if (payload.text.startsWith("cmd")) return true; // 接管：不触发模型回复
  return false; // 交回宿主，正常触发模型回复
});
```

- 在用户消息**已落库之后、触发生成之前**调用；返回 `true`（或 `{handled:true}`）表示该插件已接管这条消息，宿主跳过本次模型回复（不会调用 `handleMessageComplete`）。任一启用的插件返回 true 即接管；多个插件按 id 排序依次调用。
- `fn` 必须**同步返回**（QuickJS 不支持在宿主里 await Promise；返回 Promise 视为未命中）。可同步调用 `rikka.ws`/`rikka.injectMessage`/`rikka.storage` 等同步 API；单次最多等 3 秒（超时按未命中处理）。`fn` 抛错只记 `client_error`，不影响其它插件。
- payload 与 `user.message` 完全一致：`conversationId`、`assistantId`、`messageId`、`text`、`parts`（`{type:"text",text}`、`{type:"image"|"video"|"audio",url,mime?,size?}`、`{type:"document",url,fileName,mime?,size?}`）。
- 不会阻止 `user.message` 事件派发（事件照常异步发出）；要避免重复处理，只用一个入口即可。
- 注册要在顶层同步调用；宿主按助手的 `enabledPlugins` 过滤。

### `rikka.ws`（WebSocket 客户端）

```js
var sock = rikka.ws.connect({
  url: "ws://127.0.0.1:18765/ws/rikkahub?token=...", // 需要 permissions 含 "ws:<origin>"
  headers: { "X-Test": "1" },                     // 可选，最多 32 个
  onOpen: function () {},
  onMessage: function (data, binary) { /* data 是 UTF-8 字符串；binary=true 表示二进制帧 */ },
  onClose: function (code, reason) {},
  onError: function (err) {} // 出错后连接终止，不会随后再调 onClose
});
sock.send("文本帧");                 // 发送文本帧
sock.send("{\"a\":1}", true);       // 第二参 true = 二进制帧（UTF-8 编码）
sock.close(1000, "bye");            // 可选 code/reason
```

- 同步 `connect()` 立即返回 handle（`{id, send(data, binary?), close(code?, reason?)}`）；参数/权限错直接 throw；网络/握手失败/被关闭走 `onError`/`onClose`。
- 回调都在插件线程执行；`send` 同步进入 OkHttp 发送队列，返回 true；未连接/队列满 throw `ws.send: ...`。**没有自动重连**（插件自己 `onClose`/`onError` 里重连）。
- 连接使用独立 OkHttpClient：关掉读超时，30s ping；连接超时 15s。`onMessage` 对二进制帧按 UTF-8 解码成字符串（GScore 等二进制 JSON 协议直接可用）。
- `close()` 或卸载/重载插件、关闭 app 会关闭连接；关闭后不会再有回调。需在 `plugin.json` 的 `permissions` 声明 `ws:<origin>`。

### `rikka.off(id)` / `rikka.off(event, handler)`

```js
var id = rikka.on("tool.after", fn);
rikka.off(id);                 // 按 on() 返回的 id 退订
// 或 rikka.off("tool.after", fn); // 按 event + 同一个函数引用退订
```

- 返回 boolean（是否移除了至少一个处理器）；最后一个 handler 移除后宿主也不再收到该事件派发。
- 只能退订已注册的 handler；`on` 仍应在顶层注册，但可以在回调里 `off`。

### `rikka.fetch(req)`

```js
rikka.fetch({
  url: "https://api.github.com/zen",
  method: "GET",             // 默认 GET；支持 GET/POST/PUT/PATCH/DELETE/HEAD
  headers: { "Accept": "text/plain" },  // 可选，最多 64 个
  body: "..." ,              // 可选，仅字符串；也可用 bodyBase64 传二进制（二者不能同用）
  followRedirects: false,    // 可选，默认 false；true 时最多跟 maxRedirects 次
  maxRedirects: 5,           // 可选，0..10，默认 5
  responseType: "text",      // 可选，text（默认）或 base64
  timeoutMs: 20000           // 可选，1000..60000，默认 20000
}).then(function (resp) {
  // resp: { status: 200, url: "...", redirects: 0, headers: { ... }, bodyText: "..." }
  // responseType="base64" 时改为 bodyBase64: "..."
  rikka.log("status " + resp.status);
}).catch(function (err) {
  rikka.log("fetch failed: " + err.message);
});
```

- 返回 Promise；请求在宿主 IO 线程异步执行，响应回到插件线程再兑现 Promise。同步校验失败（无权限/URL 无效/参数不合法）直接 reject。
- 权限必须在 `plugin.json` 的 `permissions` 中声明 `http:<origin>`（scheme/host/port 精确，path 前缀，路径规则见上）；否则 reject `permission denied`。
- 默认不跟随重定向（3xx 直接作为响应返回）；`followRedirects:true` 时逐跳检查 `http:<origin>` 权限，最多 `maxRedirects` 次，跨 origin 会移除 Authorization/Cookie 等敏感头；301/302 POST 和 303 会改为 GET 并丢弃 body，307/308 保留方法与 body；超限或新地址无权限会 reject。
- 不自动重试；连接超时 15s、读 60s，另有 `timeoutMs` 总限时，超时 reject。请求体上限 2 MiB（文本或 base64 解码后）；`bodyBase64` 默认 `application/octet-stream`。
- 响应体最多 2 MiB：`responseType="text"` 解码为 `bodyText`，`responseType="base64"` 返回 `bodyBase64`；响应带 `url`（最终地址）与 `redirects`（跳转次数）。
- 请求头里的 `Host`、`Content-Length`、`Connection`、`Transfer-Encoding` 会被忽略；`Content-Type` 用作请求体 media type（默认 `text/plain; charset=utf-8`）；POST/PUT/PATCH 即使没给 body 也会发空 body。
- 只允许 http/https URL。

### `rikka.fetchStream(req, handlers)`

```js
var stream = rikka.fetchStream({
  url: "http://127.0.0.1:8766/sse",
  timeoutMs: 10000,      // 只限制等待响应头；1000..60000，默认 20000
  responseType: "text"    // text（默认）或 base64
}, {
  onOpen: function (info) { /* {status,url,redirects,headers} */ },
  onChunk: function (chunk) { /* text 字符串或独立 base64 块 */ },
  onEnd: function () {},
  onError: function (err) {}
});
stream.cancel(); // 主动中止；已结束/已取消返回 false
```

- 权限、方法、请求头/体、重定向与 `rikka.fetch` 同一套规则（`http:<origin>` 必填、请求体 ≤2 MiB、默认不跟随重定向）；**同步参数/权限错直接 throw**，网络/IO 错与超时走 `onError(err)`。
- 与 `rikka.fetch` 的关键差异：`timeoutMs` 只用于**连接及每一跳等待响应头**；收到响应头后不设总超时、不设总大小上限（`STREAM_HTTP_CLIENT` 关掉读超时），可接 SSE/长连接/大文件；必须自己 `cancel()`（或卸载/重载插件、关闭 app 结束），否则一直读到流结束。
- `onOpen` 先于任何 `onChunk` 调用一次，带上最终响应状态、地址、重定向次数与响应头；非 2xx 也会正常打开并读 body，不会自动当错误。
- `responseType:"text"`：按 UTF-8 字符流解码，`onChunk` 收到文本片段（每块最多约 4096 字符），不会截断多字节字符。`responseType:"base64"`：每块最多 8192 原始字节，**各块独立 base64 编码**（逐块 decode 后拼接；不要把 base64 字符串直接首尾相连再解）。
- 回调都在插件线程执行，且宿主**等回调返回后才继续读下一块**（天然背压：慢回调会暂停读 socket）；回调抛错只记 `client_error`，不终止流。回调里不要重循环/忙等（单线程，会卡住该插件）。
- 返回 `{id, cancel()}`，不是 Promise；`cancel()` 同步调用 host 中止读取；取消或插件关闭不再回调（不会再触发 `onError`）。正常读完依次 `onEnd`；网络中断在 `onOpen` 后触发 `onError`。

### `rikka.storage`

```js
var value = rikka.storage.get("note");   // 不存在返回 null；需要 permissions 含 "storage"
rikka.storage.set("note", { text: "hello", n: 3 }); // 值可 JSON 序列化；返回 true
rikka.storage.remove("note");            // 返回 true
```

- 需要 manifest `permissions` 含 `"storage"`；否则读写都 throw `permission denied: storage`。
- key：非空、≤256 字符；value 必须能 `JSON.stringify`（支持对象/数组/字符串/数字/布尔/null）。
- 单值 JSON 文本 ≤256 KiB；所有 key 合计 ≤1 MiB；超过会 throw 且不写入。
- 持久化到 `<app filesDir>/plugin-data/<id>/kv.json`，写临时文件再 rename；内存中缓存；失败回滚。
- 存储是插件私有的；卸载插件会删除整个 `plugin-data/<id>` 目录。

### `rikka.settings`

```js
var greeting = rikka.settings.get("greeting", "hello"); // 不存在返回 fallback（未传则 null）
var all = rikka.settings.all();                         // { greeting: "...", verbose: true, ... }
```

- 需要 manifest `permissions` 含 `"settings"`；否则 throw `permission denied: settings`。
- 字段在 `plugin.json` 的 `settings` 定义，用户在插件页齿轮打开设置面板修改；宿主存 `plugin-data/<id>/settings.json`，修改后运行时立即可读。
- 当前只有 `get`/`all`，插件 JS 不能直接写设置（要修改值让用户在面板里改）。
- 类型：string（字符串）、boolean（true/false）、number（数字）、select（只能选 options 里的 value）、model（插件页设置面板显示聊天模型选择器；存所选模型 UUID 字符串，留空=默认当前会话模型）。`model` 类型读取时同样通过 `rikka.settings.get("key")` 得到字符串/UUID 或空串。

### `rikka.notify(req)`

```js
rikka.notify({ title: "可选标题", text: "正文", conversationId: "可选会话 id" });
```

- 需要 manifest `permissions` 含 `"notify"`；否则 throw `permission denied: notify`。`text` 必填且不能为空白。
- 应用在前台时由 `RouteActivity` 弹应用内 toast（仅 Activity 处于 STARTED）；切到后台时由 `ChatNotificationManager` 发独立渠道 `plugin_notification` 的系统通知。
- 带 `conversationId` 时点击通知跳该会话；不带只打开 app。省略 `conversationId` 时会自动使用当前工具/事件/transformer 上下文里的会话，没有上下文则仅打开 app。
- 返回值恒为 `true`；宿主事件队列满会 throw `notification queue full`。

### `rikka.injectMessage(req)`

```js
rikka.injectMessage({
  text: "插件注入的消息",
  conversationId: "可选；省略时用当前工具/事件上下文",
  role: "user",       // "user"（默认）、"system" 或 "assistant"
  persist: true,      // 是否写入会话并显示
  modelVisible: true, // 是否发给模型
  trigger: true       // 空闲时是否触发一次回复
});
```

- 需要 manifest `permissions` 含 `"message"`；否则 throw `permission denied: message`。`text` 必填非空白，`role` 只能是 `user`/`system`/`assistant`（assistant 用于插件代机器人回消息）。
- `persist` 控制是否落库/显示；`modelVisible` 控制是否进入模型请求；`trigger` 控制空闲时是否自动开始生成。三者由插件自己组合，宿主只做封装：
  - 空闲且 `persist=true`：立即追加到会话并保存；`trigger=true` 再触发回复。
  - 空闲且 `persist=false`、`modelVisible=true`：挂到下一次生成的临时消息（不落库/不显示）；`trigger=true` 立即用这些消息开始生成，`trigger=false` 等下次生成。
  - `persist=false` 的消息带 `plugin_ephemeral` 注解，UI 与落库都过滤，不保留；`modelVisible=false` 的消息带 `plugin_hidden_from_model` 注解，会落库/显示但发送模型前过滤（之后的生成也不会看到它）。
  - 生成进行中调用：消息排队到下一个 step 边界追加（等同插话时机）；若生成结束前没到边界，`persist=true` 的非临时消息由 `onCompletion` 补进会话，`persist=false` 的临时消息丢弃。生成中 `persist=false && modelVisible=false` 为 no-op。
- `conversationId` 省略时用当前工具 `execute(args, ctx)` 第二参数或事件/transformer 上下文里的 `conversationId`；没有上下文（例如定时器/fetch 回调）时必须显式传，否则 throw `conversationId required outside tool/event context`。
- 也支持 parts 形式：`rikka.injectMessage({ parts: [ {type:"text", text:"..."}, {type:"image", url:"..."}, {type:"video", url:"..."} ], ... })`（同工具 part 格式：text/image/document/video/audio，`parts` 与 `text` 二选一，`parts` 空会报错；其余选项同上）。
- 工具 `execute(args, ctx)` 的第二个参数为 `{ conversationId?, assistantId? }`（工具由某会话生成调用时才有值）；插件可直接用它来注入或再传给 `injectMessage`。返回值恒为 `true`；队列满会 throw `message queue full`。

### `rikka.readAttachment(url)`

```js
rikka.readAttachment("file:///data/.../photo.jpg")   // 或 data:image/png;base64,...、content://...、绝对路径
  .then(function (att) { att.mime; att.size; att.base64; })
  .catch(function (e) { rikka.log(e.message); });
```

- 需要 manifest `permissions` 含 `"media"`（否则 Promise 被 reject `permission denied: media`）。
- 支持 `data:<mime>;base64,...`、`content://`、`file://`、绝对文件路径；读不到/超 12MB 会 reject 错误信息。
- 返回 `{ mime, size, base64 }`（base64 无 data URL 前缀；文件 mime 按扩展名猜，content 取 resolver 类型）；典型用法是读 `user.message` 的 parts url 或把本地图片转 base64 再注入/返回图片 part。
- 异步 Promise，同 `rikka.fetch`；不要在回调里做长同步循环。

### `rikka.files.save(req)` / `begin(req)` / `list()` / `read(id)`

```js
// 一次性落盘（≤32MB；text 与 base64 二选一）
var part = rikka.files.save({ name: "report.txt", text: "hello", mime: "text/plain" });
// part = {type:"document", url:"content://...", fileName:"report.txt", mime:"text/plain", size:5, id:"f..."}
// 直接 return [part] 就是可点击打开的文件卡片

// 流式落盘（单文件 ≤512MB；适合 fetchStream 边下边写）
var w = rikka.files.begin({ name: "video.mp4", mime: "video/mp4" });
w.appendBase64(base64Chunk);   // 返回当前累计字节数
w.appendText("一行文本\n");      // UTF-8 追加
var part2 = w.finish();        // 返回同样的 document part；w.cancel() 删除半成品
```

- 需要 manifest `permissions` 含 `"files"`；否则 throw `permission denied: files`。
- **只能写插件自己的目录** `filesDir/plugin-files/<插件 id>/`，不接受路径；文件名会去掉路径/控制字符，重名由宿主自动分配唯一前缀。
- 返回对象可直接当 document part 返回/注入；`url` 是 app `FileProvider` 的 `content://`（FileCard/系统应用可打开）；插件被卸载不会删除已生成文件。
- 限制：单次 `save` 最多 32MB；writer 单文件最多 512MB；每插件最多 1000 个文件、合计 2GB、同时最多 8 个 open writer；超限 throw。`begin` 的 writer 用完必须 `finish()`/`cancel()`，插件关闭/重载会清理未 finish 的半成品。
- `files.save` 是同步调用；`files.begin` 返回 writer（同步 `appendBase64/appendText/finish/cancel`）；`rikka.files.list()` / `read(id)` 是异步 Promise：list 返回 `{files:[...]}`（同保存结果字段），read 返回 `{type:"document",id,url,fileName,mime,size,base64}`（单文件上限 12MB），均需 `"files"` 权限。`mime` 省略时按扩展名猜，猜不到用 `application/octet-stream`。

### `rikka.session`（只读会话信息）

```js
// 当前工具/事件上下文所在会话；没上下文时 get 需显式传 conversationId
rikka.session.current().then(function (s) {
  // s.id / s.title / s.assistantId / s.assistantName / s.messageCount / s.nodeCount / s.pinned
  // s.usage.{promptTokens,completionTokens,cachedTokens,totalTokens,contextTokens,calls}
  // s.model.{id,modelId,displayName,type,providerId,providerName}
  // s.acp.{enabled,windowTokens,activeBlocks,totalBlocks,compressedTokens,compressionCount,tokensCompressed,rules,turn}
});

rikka.session.get("conversation-uuid").then(...);       // 不传则用当前上下文
rikka.session.messages({ offset: 0, limit: 50 }).then(function (page) {
  // page = { conversationId, total, offset, limit, hasMore, nextOffset, messages: [...] }
  // 每条：id,nodeId,index,role,createdAt,finishedAt,modelId,usage,partCount,partTypes,toolNames,textLength,preview
});
rikka.session.messages({ conversationId: "...", offset: 50, limit: 50 });
rikka.session.message(messageId, conversationId).then(function (detail) {
  // detail = { conversationId, nodeId, id, role, selected, createdAt, finishedAt, modelId, model, usage, partCount, parts: [...] }
  // parts 是规范化详情：text/reasoning/tool/toolCall/toolResult/serverTool/image/video/audio/document/search
  // data: URL 只返回 dataUrl:true + urlLength，不展开 base64；要内容用 rikka.readAttachment(url)
});
rikka.session.message({ messageId: "...", conversationId: "..." }); // 也支持对象形式
```

- 需要 manifest `permissions` 含 `"session"`；缺权限 Promise reject `permission denied: session`。
- 只读现有数据（不触发生成 / ACP pipeline / 不写会话）；`messages` 只返回当前选中分支的消息摘要，默认 `offset=0`、`limit=50`，`limit` 上限 200；`message` 可在整棵分支节点里按 `messageId` 查到消息（含 `selected` 标记，`selected:false` 表示在非选中分支）。
- 时间字段为会话/消息自身的本地时间字符串（同 `UIMessage.createdAt/finishedAt.toString()`），会话 `createdAt/updatedAt` 为 Instant ISO 字符串；思考/工具耗时当前没有专门字段。
- 权限在工具/事件上下文中可省略 `conversationId`；定时器/fetch 回调里没有上下文，必须显式传。

### `rikka.ai`（模型 API）

```js
rikka.ai.listProviders().then(function (res) {
  // res.providers = [{id,name,enabled,type,models:[{id,modelId,displayName,type,abilities,inputModalities,outputModalities,providerId,providerName}]}]
  // 不包含 apiKey/baseUrl/customHeaders
});
rikka.ai.listModels(providerId).then(function (res) { /* res.models = [...]；providerId 可省略列全部 */ });
rikka.ai.chat({
  messages: [{ role: "user", content: "用一句话打个招呼" }],
  system: "可选；省略时用 assistantId 对应助手的原样 systemPrompt",
  assistantId: "可选助手 UUID",
  providerId: "可选服务商 UUID",
  modelId: "可选模型 UUID 或远端 modelId",
  temperature: 0.7, topP: 1, maxTokens: 256, reasoningLevel: "off"
}).then(function (res) {
  // res = {id, model:{...}, text, reasoning, parts:[{type:"text",text}|{type:"reasoning",reasoning}], finishReason, usage}
});
```

- 需要 manifest `permissions` 含 `"ai"`；三个方法均返回 Promise。`chat` 是非流式单次调用（超时 300s），**不写入会话、不触发工具**；`messages` 必填 1~128 条、单条 ≤200000 字符、总量 ≤1000000 字符、`system` ≤200000 字符；`role` 支持 `system`/`user`/`assistant`。`chat` 也可直接传字符串，等价于一条 user 消息。
- 模型解析顺序：显式 `providerId`（可选 `modelId`，否则取该服务商首个 CHAT 模型）→ 仅 `modelId`（UUID 或远端 id，优先已启用服务商）→ `assistant.chatModelId` → 当前会话/上下文助手 → `settings.chatModelId`；仅允许 `ModelType.CHAT`。
- `temperature` 0~2、`topP` 0~1、`maxTokens` 1~1000000、`reasoningLevel` 用 `ReasoningLevel` 名称（off/auto/low/medium/high/xhigh）；不传时取助手默认或 OFF。结果不包含任何密钥/请求头。

### `rikka.assistants`（助手卡 API）

```js
rikka.assistants.list().then(function (res) { /* res.assistants = [...] */ });
rikka.assistants.current().then(function (a) { /* 当前工具/事件上下文助手，无上下文取全局当前助手 */ });
rikka.assistants.get(assistantId).then(function (a) { /* 不传则等同 current */ });
// a = {id,name,systemPrompt(原样，不做变量替换),chatModelId,model,temperature,topP,maxTokens,reasoningLevel,enabledPlugins}
```

- 需要 manifest `permissions` 含 `"assistants"`；三个方法均返回 Promise。只读，不修改助手。

### 定时器

```js
var t = setTimeout(function () { rikka.log("tick"); }, 1500);
var iv = setInterval(function () { ... }, 5000);
clearTimeout(t);
clearInterval(iv);
```

- 参数 `(fn, delayMs)`；`delay` 会被限制在 0..24 小时；`setInterval` 最小间隔 10ms。
- 回调在插件线程异步执行；只有**至少一个助手启用该插件**时才会真正触发；一次性定时器若到点时没有助手启用会直接丢弃（不会补发）。`clearTimeout(id)` / `clearInterval(id)` 通用。
- 回调抛错只记 `client_error`；定时器不会自动停止，重载插件/关闭 runtime 会清掉全部定时器。

### `rikka.log(msg)` / `rikka.log(level, msg)`

- 任意值转 string；写到 logcat tag `JsPluginRuntime`，格式 `[<插件 id>] <msg>`；两参时拼成 `level: msg`。
- 调试：`logcat -d -s JsPluginRuntime | tail -80`。

## 4. 返回结果与错误对照

| 情况 | 宿主拿到的工具结果（`UIMessagePart.Text`） |
|---|---|
| `execute` 返回 `[{type:"text", text:"hi"}]` | 文本 `hi` |
| 异步 `execute` resolve `[{type:"text", text:"hi"}]` | 文本 `hi`（宿主等到 resolve 后返回） |
| 返回 `image` / `document` part | 保留为对应 UIMessagePart（图片可传 data/base64 或 url） |
| `execute` 抛错 / Promise reject | `plugin <id>: <message>` |
| 异步 `execute` 超过 600 秒未 resolve | `plugin <id>: tool <name> timed out after 600s` |
| 同步返回对象而非数组 | `ok`（或空结果，不要依赖） |
| 同步返回 `undefined` / `null` | `ok` |
| 返回 `[]` 或只有非 text part | `plugin <id>: empty parts` |
| runtime 未启动 | `plugin <id> is not running` |
| 宿主 evaluate 自身异常 | `plugin <id> error: ...` |

加载期错误（插件卡红字 / `PluginManager` 日志）：`缺少 plugin.json`、`plugin.json 无效: ...`、`插件 id 非法: ...`、`不支持的 apiVersion: ...`、`重复的插件 id: ...`、`main script not found: ...`、`registerTool: invalid tool name`、`on: unknown event...`、JS 顶层异常信息。

## 5. 限制与陷阱

- **无超时/中断**：QuickJS 没有 interrupt API；死循环会永久占住该插件的单线程（后续工具、事件、定时器、fetch 回调都排队），只能改代码/重载关闭 context。不要在 `execute`、事件回调、transformer 里做重循环/大计算/忙等。
- **单线程串行**：同一插件同时只跑一个任务（工具、事件、定时器回调、transformer、fetch resolve 共用 `plugin-<id>` 线程）；每插件内存 64 MiB。
- **热重载是全局的**：管理页刷新/重载会关闭所有插件的 context 再重扫；生成过程中重载可能让当前工具调用失败。改 JS 后重载 + 重开会话即可。
- **提示词/工具快照**：生成开始后启用/禁用/重载不会改变本次生成的工具或 prompt 段；工具列表在每次生成取当前启用插件。
- **酒馆模式**：不发工具给模型（插件工具不可用），但已启用插件的 prompt sections 仍注入（走酒馆分支）；事件与 transformer 是否走由 ChatService 调用路径决定（插件按传入 enabledPlugins 过滤）。
- **输出 transformer 时机**：只在一「步」生成结束调用，不是流式逐 chunk。
- **事件异步**：`tool.after` 等回调可能在工具结果已返回后才执行；不要试图在事件回调里改本次生成。
- **流式回调**：`rikka.fetchStream` 的每个 chunk 都排队到插件单线程执行；`onChunk` 返回前不会读下一块（背压），长时间不返回会阻塞该流但不阻塞宿主生成；`onError` 只在流已打开/等待响应头阶段出错时触发，取消后不回调。
- **导入限制**：ZIP/文件夹/GitHub 导入最多 500 个文件、单文件 8 MiB；禁 `..` 路径；zip/folder 支持包含多个插件（任意层级的 `plugin.json`），每个插件根目录内必须有清单与入口。
- **插件目录名**：UI 导入固定为 `id`；手工装可以不同名，但删除/重载按目录名管理；重复 id 只加载目录名排序在前的一个。
- **日志状态**：`describeTool` 显示 `🔧 插件 → 正在执行...` 只在 execute 期间且 UI 刷新得到才看得到；毫秒级工具几乎看不到，属正常。
- **权限执行**：检查 `storage`、`settings`、`notify`、`message`、`media`、`files`、`session`、`ai`、`assistants` 和 `http:` 权限；其他未知权限名忽略。
- **工具 part**：支持 text/image/document；图片 base64 data 上限 4,000,000 字符；其他 part 丢弃。
- **UI 限制（v2）**：页面/工具卡本地 `ui/` 静态文件；可用 `rikka.fetch`（需 `http:<origin>`）、`rikka.readAttachment`（需 `media`）、`rikka.files.save/list/read`（需 `files`）及 storage/settings；仍无 `injectMessage`、`settings.set`；非本地 http(s) 子资源请求 403。`rikka.resize` 仅工具卡；`rikka.tool` 仅工具卡。同步桥错误转成 `rikka.* failed: ...`；异步 API 返回 Promise。原生入口支持 `ui.settingsEntries`（设置页）与 `ui.inputActions`（输入框工具行）。

## 6. 未实现（禁止当现有 API）

- Compose 原生自定义页面/任意布局（当前只有 WebView UI 页面、工具卡、设置页入口与输入框快捷按钮 slot）。
- `rikka.registerTool` 的 `systemPrompt` / `needsApproval` 等扩展字段。
- ES Module 的 `import`/`export`（当前只有 CommonJS `require`）。
- 自定义事件、注册类的运行期热添加（顶层外的注册不进快照）。
- fetch 流式请求上传（请求体仍是 2 MiB 一次性发出；响应流式已支持 `rikka.fetchStream`）。
- 插件 JS 直接用 `rikka.settings.set` 写设置。
- Websocket 只在 JS 侧支持（dex 插件暂无 `ws`；`addUserMessageInterceptor` 也仅 JS）。
- 全局或跨助手 storage、插件间共享存储。
- 插件文件删除 API（已支持 `save/begin` 写入、`list()` 列表、`read(id)` 读取；删除需卸载插件或手工清理）。
- 模型 API 流式/embed/图片/TTS；UI 页面内 `injectMessage`、`settings.set`、文件选择器。
- 现在可以做的插件能力以第 3 节和第 7 节为准；需要新能力先改宿主（走 [REFERENCE.md](REFERENCE.md) 的改动流程）再更新本文件。

## 7. Kotlin/dex 插件（与 JS 对齐的能力）

源码模块：`plugin-api/`（package `me.rerere.rikkahub.plugin.api`），宿主运行时 `DexPluginRuntime.kt`。插件编译时 `compileOnly(project(":plugin-api"))`，运行时 `plugin-api` 类由宿主 app 的 classloader 提供，**不要**打进插件包里。

```kotlin
import me.rerere.rikkahub.plugin.api.*

class HelloPlugin : RikkaPlugin {
    override fun activate(context: PluginContext) {
        context.log("activated")
        context.addSystemPromptSection("提示词片段", id = "hello", priority = 100)
        context.registerTool(
            PluginTool(
                name = "ping",
                description = "...",
                parametersJson = """{"type":"object","properties":{"who":{"type":"string"}},"required":[]}""",
                execute = { argsJson -> listOf(PluginPart.Text("hi")) },
            )
        )
        val id = context.on(PluginEventNames.TOOL_AFTER) { payloadJson ->
            context.log("tool.after: $payloadJson")
        }
        // context.off(id)
    }
}
```

- `plugin.json`：`"entry": "包名.HelloPlugin"`；dex 文件放 `plugin.apk`（或 `plugin.dex`/`plugin.jar`），`main` 可省略。
- UI：`manifest.ui` 同样适用于 dex 插件（由宿主 WebView 加载本地 `ui/` 文件，`window.rikka` 桥对 JS/dex 插件一视同仁）；不需要在 `plugin-api` 里加 UI 接口。
- `PluginContext`：`pluginId`、`apiVersion`（当前 1）、`registerTool(PluginTool)`、`registerTool(PluginAsyncTool)`、`addSystemPromptSection(content, id = "main", priority = 100)`、`on(event, handler: (String) -> Unit): String`、`off(id): Boolean`、`log(message)`，以及与 JS 对齐的以下能力：
  - `storage: PluginStorage`：`get(key): String?`、`set(key, value: String)`、`remove(key)`；需要 manifest `permissions` 含 `"storage"`。与 JS 共用 `files/plugin-data/<id>/kv.json`（Kotlin 侧值按 JSON 字符串存；键 ≤256、单值 ≤256KiB、总量 ≤1MiB）。
  - `settings: PluginSettings`：`get(key): String?`、`getBoolean(key, defaultValue = false)`、`getInt(key, defaultValue = 0)`、`all(): Map<String, String>`；需要 manifest `permissions` 含 `"settings"`。默认值来自 manifest.settings schema，插件页修改后会即时生效（`updateSettings` 已接通）。
  - `setTimeout(delayMs: Long, callback: () -> Unit): String`、`setInterval(delayMs: Long, callback: () -> Unit): String`、`clearTimer(id)`；只有至少一个助手启用该插件时才会触发（与 JS 一致）；repeat 最小 10ms、delay 上限 24h；回调在 dex 单线程 executor 上执行。
  - `addInputTransformer(PluginTransformer): Boolean`、`addOutputTransformer(PluginTransformer): Boolean`；`PluginTransformer.transform(messagesJson: String, contextJson: String): String` 收到与 JS transformer 相同的 messages/ctx JSON 字符串，必须返回 messages JSON 数组字符串；5 秒超时、非数组或异常回退原 messages。
  - `notify(text: String, title: String? = null, conversationId: String? = null)`：发通知（`permissions` 需 `"notify"`）；`conversationId` 省略用当前工具/事件上下文。
  - `injectMessage(text: String, conversationId: String? = null, role: String = "user", persist: Boolean = true, modelVisible: Boolean = true, trigger: Boolean = true)` 与重载 `injectMessage(parts: List<PluginPart>, ...)`：注入消息（`permissions` 需 `"message"`）；语义同 JS；`conversationId` 省略用当前工具/事件/transformer 上下文，无上下文需显式传。
  - `readAttachment(url: String, callback: (PluginAttachmentResult) -> Unit)`：读附件（`permissions` 需 `"media"`），回调在 dex 线程执行；`PluginAttachmentResult.Success(PluginAttachment(mime, size, base64))` 或 `Failure(error)`；支持 `data:<mime>;base64,...`、`content://`、`file://`、绝对路径，超 12MB 报错。
  - `files: PluginFiles`：`save(name, bytes, mime?)`、`saveText(name, text, mime?)`、`begin(name, mime?): PluginFileWriter`，writer 支持 `append(bytes)`、`appendText`、`appendBase64`、`finish(): PluginFileInfo`、`cancel()`；需要 `permissions` 含 `"files"`。返回的 `PluginFileInfo.toDocumentPart()` 可直接放进工具返回的 `PluginPart` 列表；目录/限额与 JS 相同。dex 工具的 `PluginTool.execute(argsJson)` 不接收第二个参数，上下文由运行时在工具/事件回调期间自动提供。
  - `session: PluginSession`：`current(callback)`、`get(conversationId? = null, callback)`、`messages(request: PluginSessionMessagesRequest = ..., callback)`、`message(messageId, conversationId? = null, callback)`；需要 `permissions` 含 `"session"`。异步结果经回调返回 `PluginSessionResult.Success(dataJson)` 或 `PluginSessionResult.Failure(error)`；`dataJson` 的字段/结构与 JS `rikka.session` 完全相同（见第 3 节）。`conversationId` 省略时用当前工具/事件上下文，无上下文则同步抛错；回调在 dex 插件线程执行。
  - `ai: PluginAi`：`listProviders(callback)`、`listModels(providerId? = null, callback)`、`chat(request: PluginAiChatRequest, callback)`；需要 `"ai"` 权限。`PluginAiChatRequest(messages: List<PluginAiChatMessage(role, content)>, system? = null, assistantId? = null, providerId? = null, modelId? = null, temperature? = null, topP? = null, maxTokens? = null, reasoningLevel? = null)`；异步回调 `PluginAiResult.Success(dataJson)` / `Failure(error)`；结果 JSON 结构与 JS `rikka.ai` 一致，不写会话不触发工具。
  - `assistants: PluginAssistants`：`list(callback)`、`current(callback)`、`get(assistantId? = null, callback)`；需要 `"assistants"` 权限；回调 `PluginAssistantsResult.Success(dataJson)` / `Failure(error)`；JSON 结构同 JS `rikka.assistants`（systemPrompt 原样）。
  - `fetch(request: PluginHttpRequest, callback: (PluginHttpResult) -> Unit)`；需要 `permissions` 包含 `http:<origin>`（格式同 JS）；`PluginHttpRequest(url, method="GET", headers, body?, bodyBase64?, followRedirects=false, maxRedirects=5, responseType="text", timeoutMs=20000)`；回调在 dex executor 上执行，结果为 `PluginHttpResult.Success(PluginHttpResponse(status, url, redirects, headers, bodyText?, bodyBase64?))` 或 `PluginHttpResult.Failure(error)`；重定向/2MB 限制/权限校验与 JS 共用同一套实现。
  - `fetchStream(request: PluginHttpRequest, listener: PluginHttpStreamListener): PluginHttpStreamHandle`：与 JS `rikka.fetchStream` 同语义；同步校验错误直接抛（`IllegalArgumentException`），异步错误/超时调 `listener.onError(message)`。`PluginHttpStreamListener` 默认空实现：`onOpen(PluginHttpStreamInfo(status, url, redirects, headers))`、`onChunk(chunk: String)`、`onEnd()`、`onError(error: String)`；`PluginHttpStreamHandle.cancel()` 中止读取。`timeoutMs` 只限制等待响应头，打开后无总超时/总大小上限；回调在 dex 插件线程执行并形成背压（每次回调返回前不读下一块）；responseType base64 时每块独立 base64。
- `PluginTool(name, description, parametersJson, execute: (argsJson: String) -> List<PluginPart>?)`：名字规则同 JS；`parametersJson` 是 JSON Schema 对象字符串；`execute` 同步返回 `PluginPart` 数组；暴露给模型的工具名仍为 `plugin__<id>__<name>`。
- `PluginAsyncTool(name, description, parametersJson, execute: (argsJson: String, callback: (List<PluginPart>?, String?) -> Unit) -> Unit)`：异步工具；`callback(parts, null)` 成功，`callback(null, error)` 失败，`callback` 只取第一次调用（可在任意线程调用）；宿主最多等 600 秒，超时/插件关闭返回工具错误。适合调用 `context.ai.chat`/`context.fetch` 等回调式 API 后再交回结果；注册后工具名/映射同 `PluginTool`。示例见 `samples/dex-plugin` 的 `dex_ai_chat`。
- `PluginPart`：`Text(text)`、`Image(url?, data?, mimeType)`、`Document(url, fileName, mime)`、`Video(url?, data?, mimeType, headers)`、`Audio(url?, data?, mimeType, headers)`；与 JS 多 part 映射一致（headers → part.metadata.headers，播放器用）。
- `PluginEventNames` 与 JS 同：六种会话事件 + app.start/app.foreground/app.background/screen.on/screen.off/conversation.created/conversation.deleted/user.message（ALL）；handler 收到 payload JSON 字符串，在 dex 插件的单线程 executor 上异步执行，异常只写 log；`off` 按 id 取消。
- 当前限制：卸载/重载只关闭 executor 和定时器/网络任务，JVM 类加载器不会被卸载；transformer 是 JSON 字符串 API（不是类型化 message 对象）。`DexClassLoader` 把 dex 放到 `cacheDir/plugin-dex/<id>/` 并设为只读（Android 14+ 动态代码加载要求）；APK/JAR 里的 `classes*.dex` 会全部解出（支持 multidex）。
- 宿主 release 开了 R8 optimization，`me.rerere.rikkahub.plugin.api.**` 由 `app/src/main/keepRules/plugin-api.keep` 保留原始类名；同时保留 `kotlin.jvm.internal.DefaultConstructorMarker` 与 `kotlin.jvm.functions.Function0/1/2`，否则使用默认参数的 dex 插件构造 `PluginHttpRequest(...)` 等会因描述符被混淆而报 `No direct method <init>`。新增插件 API 类时继续放在该包下即可自动保留。
- 示例：`samples/dex-plugin/`（`HelloDexPlugin`，含 `dex_ai_chat` 异步工具）→ CI 构建 `:sample-dex-plugin:assembleDebug` 并上传 artifact `sample-dex-plugin`；手工安装把该 apk 改名为 `plugin.apk`，与 `samples/plugins/hello_dex/plugin.json` 一起放到 `files/plugins/hello_dex/`，chown app uid 后刷新/重启，并在助手的插件开关中启用 `hello_dex`。
