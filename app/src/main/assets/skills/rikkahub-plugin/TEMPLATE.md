# TEMPLATE — 插件骨架与本地自测

> 本模板是 JS 插件。Kotlin/dex 插件看 [API.md](API.md) 第 7 节与 `samples/dex-plugin/`。

## 1. plugin.json

```json
{
  "id": "example_tools",
  "name": "Example Tools",
  "version": "0.1.0",
  "apiVersion": 1,
  "description": "示例：一个工具 + 一个提示词片段",
  "main": "index.js",
  "permissions": []
}
```

需要存储、设置或网络时：

```json
"permissions": ["storage", "settings", "notify", "message", "files", "http:https://api.github.com"]
```

需要用户配置项时加 `settings`（string / boolean / number / select）：

```json
"settings": [
  { "key": "greeting", "label": "问候语", "type": "string", "default": "hello" },
  { "key": "verbose", "label": "详细日志", "type": "boolean", "default": "true" }
]
```

## 2. index.js（多工具 + 提示词）

```js
rikka.addSystemPromptSection({
  id: "example",
  content: "Example Tools 已启用：需要示例功能时调用 example_echo。",
  priority: 100
});

function clampInt(v, lo, hi, fallback) {
  var n = Number(v);
  if (!isFinite(n)) return fallback;
  n = Math.floor(n);
  return Math.max(lo, Math.min(hi, n));
}

rikka.registerTool({
  name: "example_echo",
  description: "回显文本；可选重复次数",
  parameters: {
    type: "object",
    properties: {
      text: { type: "string", description: "要回显的文本" },
      times: { type: "integer", description: "重复次数 1~5", default: 1 }
    },
    required: ["text"]
  },
  execute: async function (args) {
    var text = args && typeof args.text === "string" ? args.text : "";
    if (!text) return [{ type: "text", text: "缺少 text" }];
    var times = clampInt(args && args.times, 1, 5, 1);
    var out = [];
    for (var i = 0; i < times; i++) out.push(text);
    return [{ type: "text", text: out.join("\n") }];
  }
});
```

提示词-only 插件：删掉 `registerTool`，只留 `addSystemPromptSection`（参考 `samples/plugins/brief/`）。

多文件（CommonJS）：

```js
// index.js
var helper = require("./lib/helper");   // 自动补 .js；目录找 index.js
var cfg = require("./config.json");    // JSON 导出解析后的值
console.log(helper.describe(), cfg.label);
```

```js
// lib/helper.js
exports.describe = function () { return "helper ok"; };
```

只允许相对路径、必须在插件目录内；不支持裸包名和 ESM `import/export`。

异步工具：`execute` 可以是 `async` 函数或返回 Promise；宿主等到 resolve 后把 part 数组交给模型（最多 600 秒，reject/超时转工具错误）。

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

## 3. v1 API 片段

```js
// 事件（顶层注册；payload 见 API.md；off 可退订）
var offId = rikka.on("tool.after", function (p) {
  rikka.log("tool " + p.toolName + " ok=" + p.ok + " " + p.durationMs + "ms");
});
// rikka.off(offId);

// 定时器（需要定时器触发时至少一个助手启用本插件）
var t = setTimeout(function () {
  rikka.log("1500ms later");
}, 1500);
// clearTimeout(t);

// 存储（manifest 必须 permissions: ["storage"]）
var last = rikka.storage.get("last") || "";
rikka.storage.set("last", "hello");

// 网络（manifest 必须 permissions: ["http:https://api.github.com"]）
rikka.fetch({ url: "https://api.github.com/zen", timeoutMs: 5000 })
  .then(function (r) { rikka.log("status " + r.status + " body=" + r.bodyText.slice(0, 80)); })
  .catch(function (e) { rikka.log("fetch failed: " + e.message); });

// 流式响应（SSE/长连接/大文件；timeoutMs 只限等待响应头；用完记得 cancel）
var stream = rikka.fetchStream(
  { url: "http://127.0.0.1:8766/sse", timeoutMs: 10000, responseType: "text" },
  {
    onOpen: function (info) { rikka.log("open " + info.status + " redirects=" + info.redirects); },
    onChunk: function (chunk) { rikka.log("chunk " + chunk.length); },
    onEnd: function () { rikka.log("stream ended"); },
    onError: function (e) { rikka.log("stream error: " + e.message); }
  }
);
// stream.cancel();

// 设置（manifest 需要 permissions 含 "settings" 和 settings schema；用户面板里改）
var greeting = rikka.settings.get("greeting", "hello");
var allSettings = rikka.settings.all();

// 通知 / 注入消息（manifest 必须 permissions 含 "notify" / "message"）
rikka.notify({ title: "提示", text: "插件通知" });          // 前台 toast / 后台系统通知
rikka.injectMessage({ text: "插件注入", trigger: false }); // 可选 conversationId/role/persist/modelVisible

// transformer（顶层注册；必须返回 messages 数组；失败/超时宿主保留原消息）
rikka.addInputTransformer(function (messages, ctx) {
  rikka.log("input: " + messages.length + " msgs");
  return messages;
});
rikka.addOutputTransformer(function (messages, ctx) {
  rikka.log("output: " + messages.length + " msgs");
  return messages;
});
```

完整可运行示例见 `samples/plugins/runtime_lab/`（事件计数、timer、fetch/fetchStream、storage、priority、transformer、notify/injectMessage 一体）。

## 4. 本地校验与 stub 测试

```sh
node --check index.js
python3 -m json.tool plugin.json >/dev/null

# 用最小 stub 跑 execute（在 index.js 所在目录执行）
node -e '
const fs = require("fs"), vm = require("vm");
const tools = {};
const { createRequire } = require("module");
const rikka = {
  registerTool(def) { tools[def.name] = def; return def.name; },
  addSystemPromptSection(s) { console.log("prompt:", s.content); },
  on() {}, addInputTransformer() {}, addOutputTransformer() {},
  fetch() { return Promise.resolve({}); }, log(m) { console.log("log:", m); },
  fetchStream() { return { id: "s0", cancel() { return true; } }; },
  off() { return true; },
  notify() {}, injectMessage() {},
  settings: { get(k, d) { return d === undefined ? null : d; }, all() { return {}; } },
  storage: { get() { return null; }, set() {}, remove() {} }
};
const req = createRequire(process.cwd() + "/index.js");
vm.runInNewContext(fs.readFileSync("index.js", "utf8"), {
  rikka, Math, JSON, Date, Number, isFinite,
  require: req, module: { exports: {} }, exports: {},
  __filename: "index.js", __dirname: ".",
  setTimeout() { return 0; }, setInterval() { return 0; },
  clearTimeout() {}, clearInterval() {}
});
console.log(tools.example_echo.execute({ text: "hi", times: 2 }, { conversationId: null, assistantId: null }));
'
```

## 5. 打包导入

```sh
# zip 里带不带外层目录都行：导入会找任意层级的 plugin.json（最多 500 文件、单文件 8MiB）
zip -r example_tools.zip example_tools/
```

UI：扩展管理 → 插件 → FAB → ZIP/文件夹/GitHub 导入 → 助手扩展管理 → 插件 tab 打开开关。

## 6. 手工安装（root/termux）

```sh
APP=$(stat -c %u /data/user/0/me.rerere.rikkahub)
DST=/data/user/0/me.rerere.rikkahub/files/plugins/example_tools
rm -rf "$DST" && cp -a ./example_tools "$DST"
chown -R "$APP:$APP" "$DST"
chmod -R u+rwX,go+rX "$DST"
# 回 app 插件页点刷新
```

## 7. 测试清单

- [ ] `node --check`（含被 require 的子模块）与 JSON 校验通过
- [ ] stub 测试正常返回 `[{type:"text",...}]`（不是 Promise）
- [ ] 插件页卡片无红字、工具/提示词计数正确
- [ ] 助手插件开关打开
- [ ] 会话里调用 `plugin__<id>__<tool>` 返回预期文本
- [ ] 事件/定时器/transformer 在 logcat `JsPluginRuntime` 出现日志（若使用）
- [ ] fetch/fetchStream 权限声明匹配 URL（若使用）；storage 权限含 `storage`（若使用）；`notify`/`message`/`session` 权限按需声明；流式用完要 cancel
- [ ] 若用消息/通知：前台能看到 toast/后台能看到通知；注入符合 persist/modelVisible/trigger 预期；无上下文调用 injectMessage 时显式传 conversationId
- [ ] logcat 无 `start failed`


## 2026-12-24 补充：全局事件与 readAttachment（最小片段）

```js
// plugin.json permissions 加 "media"
rikka.on("user.message", function (payload) {
  // payload.parts: text/image/video/audio/document 指针+元信息
  // rikka.readAttachment(payload.parts[0].url).then(function (att) { att.mime; att.size; att.base64; });
});
rikka.on("app.start", function () {});
// 也支持 app.foreground/app.background/screen.on/screen.off/conversation.created/conversation.deleted

// 多 part 注入
rikka.injectMessage({ parts: [{ type: "text", text: "hi" }, { type: "image", url: "file:///..." }] });

// 视频/音频直链（播放器用 metadata.headers）
return [{ type: "video", url: "https://cdn.example/v.mp4", metadata: { headers: { "Referer": "https://example.com" } } }];
```

## 2026-12-24 补充：会话信息 session（最小片段）

```js
// plugin.json permissions 加 "session"
rikka.session.current().then(function (s) {
  rikka.log("session " + s.id + " msgs=" + s.messageCount);
  return rikka.session.messages({ offset: 0, limit: 20 });
}).then(function (page) {
  if (!page.messages.length) return;
  return rikka.session.message(page.messages[page.messages.length - 1].id);
}).then(function (detail) {
  if (detail) rikka.log("detail parts=" + detail.parts.length);
}).catch(function (e) { rikka.log(e.message); });
// 其他会话显式传 conversationId；工具 execute 同步返回，Promise 结果用 storage 暂存或后续工具查看。
```

## 2026-12-24 补充：UI 页面 / 工具卡（最小片段）

`plugin.json`（片段）：

```json
"ui": {
  "pages": [{ "id": "home", "title": "My Plugin", "entry": "ui/index.html" }],
  "toolCards": [{ "tool": "stats", "entry": "ui/stats-card.html" }]
}
```

目录：

```text
ui/index.html
ui/style.css
ui/page.js
ui/stats-card.html
ui/stats-card.js
```

`ui/index.html`（HTML 会被宿主注入 `window.rikka`，相对路径引用）：

```html
<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><link rel="stylesheet" href="style.css"><title>My Plugin</title></head><body>
<h1 id="title">My Plugin</h1><div id="note"></div><button id="save">Save</button>
<script src="page.js"></script></body></html>
```

`ui/page.js`：

```js
rikka.log('page loaded');
document.getElementById('title').textContent = rikka.context.name;
document.getElementById('note').textContent = String(rikka.storage.get('note') || '(empty)');
document.getElementById('save').addEventListener('click', function () {
  rikka.storage.set('note', new Date().toLocaleString());
  document.getElementById('note').textContent = rikka.storage.get('note');
});
```

`ui/stats-card.html` + `stats-card.js`（工具 `stats` 的卡片，output 首 part 是 JSON 文本）：

```html
<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="style.css"></head><body>
<span id="count">-</span><script src="stats-card.js"></script></body></html>
```

```js
// 若工具返回 [{type:"text",text:"{\\"count\\":3}"}]：
var out = (rikka.tool && rikka.tool.output) || [];
var first = out.filter(function (p) { return p.type === 'text'; }).map(function (p) { return p.text; }).join('\n');
var data = {};
try { data = JSON.parse(first || '{}'); } catch (e) { rikka.log('bad card data: ' + e.message); }
document.getElementById('count').textContent = String(data.count || 0);
rikka.resize(120); // dp，clamp 60..1400，只对工具卡有效
```

- 工具卡的 `tool` 用裸名（如 `stats`），不要写 `plugin__<id>__stats`。
- 页面/卡片无 fetch 网络；数据来自 storage/settings 或工具输出；`rikka.settings` 只读；`rikka.openUrl` 只允许 http/https/mailto。
- 测试补充：`node --check ui/page.js ui/stats-card.js`；进插件卡/助手插件 tab 打开页面确认无 `PluginUi` JS error；调用工具确认消息流和详情弹窗都出现卡片、高度正常；看 `logcat -d -s PluginUi WebView`。
