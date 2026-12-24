rikka.log("runtime_lab loaded");

var helper = require("./lib/helper");
var config = require("./config.json");

var counts = {
  generationStart: 0,
  stepStart: 0,
  toolBefore: 0,
  toolAfter: 0,
  appStart: 0,
  appForeground: 0,
  appBackground: 0,
  screenOn: 0,
  screenOff: 0,
  conversationCreated: 0,
  conversationDeleted: 0,
  userMessage: 0
};
var lastUserMessage = null;
var lastAttachment = "none";
var timerFired = 0;
var lastFetch = "none";
var lastNotify = "none";
var lastInject = "none";
var lastFile = "none";
var lastSession = "none";
var lastAi = "none";
var lastAssistants = "none";
var lastAiChat = "none";
var lastFileRead = "none";
var streamState = {
  state: "none",
  status: 0,
  url: "",
  chunks: 0,
  received: 0,
  preview: "",
  error: ""
};
var lastStreamHandle = null;

rikka.addSystemPromptSection({
  id: "lab-priority-high",
  content: "插件 runtime_lab 测试片段（priority=200）：回复保持自然。",
  priority: 200
});
rikka.addSystemPromptSection({
  id: "lab-priority-low",
  content: "插件 runtime_lab 低优先级测试片段（priority=50）。",
  priority: 50
});

rikka.on("generation.start", function (payload) {
  counts.generationStart++;
});
rikka.on("step.start", function (payload) {
  counts.stepStart++;
});
rikka.on("tool.before", function (payload) {
  counts.toolBefore++;
});
rikka.on("tool.after", function (payload) {
  counts.toolAfter++;
});
rikka.on("app.start", function () { counts.appStart++; });
rikka.on("app.foreground", function () { counts.appForeground++; });
rikka.on("app.background", function () { counts.appBackground++; });
rikka.on("screen.on", function () { counts.screenOn++; });
rikka.on("screen.off", function () { counts.screenOff++; });
rikka.on("conversation.created", function () { counts.conversationCreated++; });
rikka.on("conversation.deleted", function () { counts.conversationDeleted++; });
rikka.on("user.message", function (payload) {
  counts.userMessage++;
  lastUserMessage = payload;
});

rikka.addInputTransformer(function (messages, ctx) {
  rikka.log("input transformer: " + messages.length + " msgs, assistant=" + ctx.assistantName);
  return messages;
});

rikka.addOutputTransformer(function (messages, ctx) {
  rikka.log("output transformer: " + messages.length + " msgs");
  return messages;
});

rikka.registerTool({
  name: "lab_stats",
  description: "查看插件事件计数、存储内容、定时器与最近一次 fetch 结果。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    return [{
      type: "text",
      text: JSON.stringify({
        counts: counts,
        timerFired: timerFired,
        lastFetch: lastFetch,
        lastNotify: lastNotify,
        lastInject: lastInject,
        lastStream: streamState,
        lastUserMessage: lastUserMessage,
        lastAttachment: lastAttachment,
        lastSession: lastSession,
        lastAi: lastAi,
        lastAssistants: lastAssistants,
        lastAiChat: lastAiChat,
        lastFileRead: lastFileRead,
        testModel: rikka.settings.get("testModel"),
        note: rikka.storage.get("note"),
        module: helper.describe(),
        config: config.label
      })
    }];
  }
});

rikka.registerTool({
  name: "lab_note",
  description: "把一段文本写入插件存储（key 默认 note）。",
  parameters: {
    type: "object",
    properties: {
      key: { type: "string", description: "存储键，默认 note" },
      value: { type: "string", description: "要保存的文本" }
    },
    required: ["value"]
  },
  execute: function (args) {
    var key = (args && args.key) || "note";
    rikka.storage.set(key, String(args && args.value));
    return [{ type: "text", text: "saved " + key }];
  }
});

rikka.registerTool({
  name: "lab_timer",
  description: "启动一个 1.5 秒的一次性定时器，之后可用 lab_stats 查看 timerFired。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    timerFired = 0;
    setTimeout(function () {
      timerFired++;
      rikka.log("lab timer fired");
    }, 1500);
    return [{ type: "text", text: "timer scheduled (1500ms)" }];
  }
});

rikka.registerTool({
  name: "lab_fetch",
  description: "用 rikka.fetch 发起异步请求，支持 followRedirects/responseType，结果写入 lastFetch。",
  parameters: {
    type: "object",
    properties: {
      url: { type: "string", description: "目标 URL，默认 http://127.0.0.1:8765/hello" },
      followRedirects: { type: "boolean", description: "是否自动跟随重定向，默认 false" },
      responseType: { type: "string", description: "text 或 base64，默认 text" }
    },
    required: []
  },
  execute: function (args) {
    var url = (args && args.url) || "http://127.0.0.1:8765/hello";
    var request = { url: url, timeoutMs: 5000 };
    if (args && args.followRedirects !== undefined) request.followRedirects = !!args.followRedirects;
    if (args && args.responseType) request.responseType = String(args.responseType);
    lastFetch = "pending";
    rikka.fetch(request).then(function (r) {
      var body;
      if (r.bodyText !== undefined) {
        body = r.bodyText.slice(0, 120);
      } else {
        body = "base64:" + (r.bodyBase64 || "").length;
      }
      lastFetch = r.status + " redirects=" + r.redirects + " " + r.url + ": " + body;
      rikka.log("lab fetch " + r.status);
    }).catch(function (e) {
      lastFetch = "error: " + e.message;
      rikka.log("lab fetch failed: " + e.message);
    });
    return [{ type: "text", text: "fetch started: " + url }];
  }
});

rikka.registerTool({
  name: "lab_stream",
  description: "用 rikka.fetchStream 流式请求，累计状态到 lastStream（SSE/长连接/大文件测试）。",
  parameters: {
    type: "object",
    properties: {
      url: { type: "string", description: "目标 URL，默认 http://127.0.0.1:8766/sse" },
      responseType: { type: "string", description: "text 或 base64，默认 text" },
      followRedirects: { type: "boolean", description: "是否自动跟随重定向，默认 false" }
    },
    required: []
  },
  execute: function (args) {
    if (lastStreamHandle) {
      try { lastStreamHandle.cancel(); } catch (e) {}
      lastStreamHandle = null;
    }
    var url = (args && args.url) || "http://127.0.0.1:8766/sse";
    var request = { url: url, timeoutMs: 10000 };
    if (args && args.responseType) request.responseType = String(args.responseType);
    if (args && args.followRedirects !== undefined) request.followRedirects = !!args.followRedirects;
    streamState = { state: "starting", status: 0, url: url, chunks: 0, received: 0, preview: "", error: "" };
    try {
      lastStreamHandle = rikka.fetchStream(request, {
        onOpen: function (info) {
          streamState.state = "open";
          streamState.status = info.status;
          streamState.url = info.url;
          rikka.log("lab stream open " + info.status + " redirects=" + info.redirects);
        },
        onChunk: function (chunk) {
          streamState.chunks++;
          streamState.received += chunk.length;
          if (streamState.preview.length < 240) {
            streamState.preview += chunk.slice(0, 240 - streamState.preview.length);
          }
        },
        onEnd: function () {
          streamState.state = "ended";
          lastStreamHandle = null;
          rikka.log("lab stream end chunks=" + streamState.chunks);
        },
        onError: function (err) {
          streamState.state = "error";
          streamState.error = String(err && err.message || err);
          lastStreamHandle = null;
          rikka.log("lab stream error: " + streamState.error);
        }
      });
    } catch (e) {
      streamState.state = "error";
      streamState.error = String(e && e.message || e);
      return [{ type: "text", text: "stream failed: " + streamState.error }];
    }
    return [{ type: "text", text: "stream started: " + url }];
  }
});

rikka.registerTool({
  name: "lab_stream_cancel",
  description: "取消 lab_stream 启动的当前流。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    if (!lastStreamHandle) return [{ type: "text", text: "no active stream" }];
    var cancelled = lastStreamHandle.cancel();
    lastStreamHandle = null;
    streamState.state = "cancelled";
    return [{ type: "text", text: "cancelled=" + cancelled }];
  }
});

rikka.registerTool({
  name: "lab_settings",
  description: "查看插件设置项当前值（验证 rikka.settings）。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    return [{
      type: "text",
      text: JSON.stringify(rikka.settings.all())
    }];
  }
});

rikka.registerTool({
  name: "lab_multi",
  description: "返回 text + image 两个 part，验证工具多 part 返回。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    return [
      { type: "text", text: "multi-part ok" },
      {
        type: "image",
        mimeType: "image/png",
        data: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAFgwJ/lkXcPQAAAABJRU5ErkJggg=="
      }
    ];
  }
});

rikka.registerTool({
  name: "lab_off",
  description: "注册一个临时事件处理器并立即 off，返回是否移除成功。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    var id = rikka.on("step.start", function () {});
    var removed = rikka.off(id);
    return [{ type: "text", text: "off=" + removed }];
  }
});

rikka.registerTool({
  name: "lab_notify",
  description: "发送插件通知（前台 toast / 后台系统通知），可指定会话点击跳转。",
  parameters: {
    type: "object",
    properties: {
      text: { type: "string", description: "通知正文" },
      title: { type: "string", description: "可选标题" },
      conversationId: { type: "string", description: "可选会话 id；省略用当前上下文" }
    },
    required: ["text"]
  },
  execute: function (args, ctx) {
    var req = { text: String(args.text) };
    if (args.title) req.title = String(args.title);
    if (args.conversationId) req.conversationId = String(args.conversationId);
    rikka.notify(req);
    lastNotify = "sent context=" + JSON.stringify(ctx || {});
    return [{ type: "text", text: lastNotify }];
  }
});

rikka.registerTool({
  name: "lab_inject",
  description: "向会话注入消息，可控制落库/显示、模型可见与空闲触发回复。",
  parameters: {
    type: "object",
    properties: {
      text: { type: "string", description: "消息文本" },
      conversationId: { type: "string", description: "可选会话 id；省略用当前上下文" },
      role: { type: "string", description: "user 或 system，默认 user" },
      persist: { type: "boolean", description: "是否写入会话/显示，默认 true" },
      modelVisible: { type: "boolean", description: "是否发给模型，默认 true" },
      trigger: { type: "boolean", description: "空闲时是否触发回复，默认 true" }
    },
    required: ["text"]
  },
  execute: function (args, ctx) {
    var req = { text: String(args.text) };
    if (args.conversationId) req.conversationId = String(args.conversationId);
    if (args.role) req.role = String(args.role);
    if (args.persist !== undefined) req.persist = !!args.persist;
    if (args.modelVisible !== undefined) req.modelVisible = !!args.modelVisible;
    if (args.trigger !== undefined) req.trigger = !!args.trigger;
    rikka.injectMessage(req);
    lastInject = "queued context=" + JSON.stringify(ctx || {});
    return [{ type: "text", text: lastInject }];
  }
});

rikka.registerTool({
  name: "lab_read_attachment",
  description: "用 rikka.readAttachment 读附件（data:base64 / content:// / 文件路径），结果写入 lastAttachment；也可作为工具输出返回图片。",
  parameters: {
    type: "object",
    properties: {
      url: { type: "string", description: "附件 url（如 user.message parts 里的 url）" }
    },
    required: ["url"]
  },
  execute: function (args) {
    var url = String((args && args.url) || "");
    lastAttachment = "pending";
    rikka.readAttachment(url).then(function (att) {
      lastAttachment = { mime: att.mime, size: att.size, base64Length: (att.base64 || "").length };
      rikka.log("lab readAttachment " + att.mime + " " + att.size);
    }).catch(function (e) {
      lastAttachment = "error: " + (e && e.message || e);
      rikka.log("lab readAttachment failed: " + lastAttachment);
    });
    return [{ type: "text", text: "readAttachment started" }];
  }
});

rikka.registerTool({
  name: "lab_inject_parts",
  description: "用 parts 形式 injectMessage 注入多 part 消息（text + 可选 image url）。",
  parameters: {
    type: "object",
    properties: {
      text: { type: "string", description: "文本内容" },
      imageUrl: { type: "string", description: "可选图片 url" },
      conversationId: { type: "string", description: "可选会话 id" },
      trigger: { type: "boolean", description: "空闲时是否触发回复，默认 false" }
    },
    required: ["text"]
  },
  execute: function (args) {
    var parts = [{ type: "text", text: String(args.text) }];
    if (args.imageUrl) parts.push({ type: "image", url: String(args.imageUrl) });
    var req = { parts: parts, trigger: args.trigger === undefined ? false : !!args.trigger };
    if (args.conversationId) req.conversationId = String(args.conversationId);
    rikka.injectMessage(req);
    lastInject = "parts queued";
    return [{ type: "text", text: lastInject }];
  }
});

rikka.registerTool({
  name: "lab_document",
  description: "返回 document 文件 part，用于测试文件卡片。",
  parameters: {
    type: "object",
    properties: {
      url: { type: "string", description: "文件 url（file:// 或绝对路径或 content://）" },
      fileName: { type: "string", description: "文件名" },
      mime: { type: "string", description: "可选 MIME" }
    },
    required: ["url"]
  },
  execute: function (args) {
    var part = {
      type: "document",
      url: String(args.url),
      fileName: String((args && args.fileName) || "file.bin")
    };
    if (args.mime) part.mime = String(args.mime);
    return [part];
  }
});

rikka.registerTool({
  name: "lab_media",
  description: "返回 video/audio part（可带 http 请求头），用于测试应用内直链播放。",
  parameters: {
    type: "object",
    properties: {
      url: { type: "string", description: "媒体直链（http/https/data）" },
      kind: { type: "string", description: "video 或 audio，默认 video" },
      referer: { type: "string", description: "可选 Referer 请求头" },
      userAgent: { type: "string", description: "可选 User-Agent 请求头" }
    },
    required: ["url"]
  },
  execute: function (args) {
    var kind = String((args && args.kind) || "video") === "audio" ? "audio" : "video";
    var part = { type: kind, url: String(args.url) };
    var headers = {};
    if (args.referer) headers["Referer"] = String(args.referer);
    if (args.userAgent) headers["User-Agent"] = String(args.userAgent);
    if (Object.keys(headers).length > 0) part.metadata = { headers: headers };
    return [part];
  }
});

rikka.registerTool({
  name: "lab_session",
  description: "测试 rikka.session：current/get + messages 分页摘要 + message 详情，结果写入 lastSession。",
  parameters: {
    type: "object",
    properties: {
      conversationId: { type: "string", description: "可选会话 id；省略用当前会话（测试 current）" },
      offset: { type: "integer", description: "可选分页 offset，默认 0" },
      limit: { type: "integer", description: "可选分页 limit，默认 10" }
    },
    required: []
  },
  execute: function (args) {
    var cid = args && args.conversationId ? String(args.conversationId) : null;
    var offset = parseInt((args && args.offset) || 0, 10);
    if (!(offset >= 0)) offset = 0;
    var limit = parseInt((args && args.limit) || 10, 10);
    if (!(limit >= 1)) limit = 10;
    lastSession = "pending";
    var summaryPromise = cid ? rikka.session.get(cid) : rikka.session.current();
    summaryPromise.then(function (summary) {
      var useCid = cid || summary.id;
      return rikka.session.messages({ conversationId: useCid, offset: offset, limit: limit }).then(function (page) {
        var items = page.messages || [];
        var target = items.length ? items[items.length - 1] : null;
        if (!target) return { summary: summary, page: page, detail: null, useCid: useCid };
        return rikka.session.message(target.id, useCid).then(function (detail) {
          return { summary: summary, page: page, detail: detail, target: target, useCid: useCid };
        });
      });
    }).then(function (res) {
      var s = res.summary;
      var d = res.detail;
      lastSession = {
        ok: true,
        summary: {
          id: s.id, title: s.title, assistantName: s.assistantName, messageCount: s.messageCount,
          nodeCount: s.nodeCount, pinned: s.pinned, usage: s.usage, model: s.model, acp: s.acp,
          lastMessageRole: s.lastMessageRole
        },
        page: {
          conversationId: res.page.conversationId, total: res.page.total, offset: res.page.offset,
          limit: res.page.limit, hasMore: res.page.hasMore, nextOffset: res.page.nextOffset,
          returned: (res.page.messages || []).length,
          target: res.target ? { id: res.target.id, index: res.target.index, role: res.target.role, partTypes: res.target.partTypes, toolNames: res.target.toolNames, preview: res.target.preview, usage: res.target.usage } : null
        },
        detail: d ? { id: d.id, role: d.role, selected: d.selected, partCount: d.partCount, parts: (d.parts || []).map(function (p) { return p.type; }), model: d.model, usage: d.usage } : null
      };
      rikka.storage.set("lastSession", lastSession);
      rikka.log("lab session ok: " + s.id + " msgs=" + res.page.total);
    }).catch(function (e) {
      lastSession = "error: " + (e && e.message || e);
      rikka.storage.set("lastSession", lastSession);
      rikka.log("lab session failed: " + lastSession);
    });
    return [{ type: "text", text: "session request started" }];
  }
});

rikka.registerTool({
  name: "lab_file_save",
  description: "用 rikka.files.save 把文本落盘为文件，返回可直接渲染 document 卡片的结果。",
  parameters: {
    type: "object",
    properties: {
      name: { type: "string", description: "文件名，默认 runtime_lab-note.txt" },
      text: { type: "string", description: "文件内容，默认一段测试文本" },
      mime: { type: "string", description: "可选 MIME，默认 text/plain" }
    },
    required: []
  },
  execute: function (args) {
    var name = String((args && args.name) || "runtime_lab-note.txt");
    var text = (args && args.text !== undefined) ? String(args.text) : "hello from runtime_lab files\n";
    var part = rikka.files.save({ name: name, text: text, mime: (args && args.mime) || "text/plain" });
    lastFile = { id: part.id, url: part.url, fileName: part.fileName, mime: part.mime, size: part.size };
    rikka.storage.set("lastFile", lastFile);
    return [part, { type: "text", text: "已落盘 " + part.fileName + " (" + part.size + " B)" }];
  }
});

rikka.registerTool({
  name: "lab_file_stream",
  description: "用 rikka.files.begin 流式写入文本文件（先写一段 base64，再逐行 appendText），用于验证 writer。",
  parameters: {
    type: "object",
    properties: {
      name: { type: "string", description: "文件名，默认 runtime_lab-stream.txt" },
      lines: { type: "integer", description: "追加的行数 1~200，默认 3" }
    },
    required: []
  },
  execute: function (args) {
    var name = String((args && args.name) || "runtime_lab-stream.txt");
    var lines = parseInt((args && args.lines) || 3, 10);
    if (!(lines >= 1)) lines = 3;
    if (lines > 200) lines = 200;
    var w = rikka.files.begin({ name: name, mime: "text/plain" });
    var size = w.appendBase64("aGVsbG8gYmFzZTY0Cg==");
    for (var i = 1; i <= lines; i++) size = w.appendText("line " + i + "\n");
    var part = w.finish();
    lastFile = { id: part.id, url: part.url, fileName: part.fileName, mime: part.mime, size: part.size };
    rikka.storage.set("lastFile", lastFile);
    return [part, { type: "text", text: "流式落盘 " + part.fileName + " (" + part.size + " B)" }];
  }
});

rikka.registerTool({
  name: "lab_ai",
  description: "测试 rikka.ai / rikka.assistants：列服务商、模型、助手与当前助手，结果写入 lastAi/lastAssistants。",
  parameters: {
    type: "object",
    properties: {
      providerId: { type: "string", description: "可选服务商 UUID，测试 listModels(providerId)" },
      assistantId: { type: "string", description: "可选助手 UUID，测试 assistants.get" }
    },
    required: []
  },
  execute: function (args) {
    args = args || {};
    var pid = args.providerId ? String(args.providerId) : null;
    var aid = args.assistantId ? String(args.assistantId) : null;
    lastAi = "pending";
    lastAssistants = "pending";
    var modelsPromise = pid ? rikka.ai.listModels(pid) : rikka.ai.listModels();
    var getPromise = aid ? rikka.assistants.get(aid) : Promise.resolve(null);
    Promise.all([
      rikka.ai.listProviders(),
      modelsPromise,
      rikka.assistants.list(),
      rikka.assistants.current(),
      getPromise
    ]).then(function (values) {
      var providers = values[0].providers || [];
      var models = values[1].models || [];
      var assistants = values[2].assistants || [];
      var current = values[3];
      var one = values[4];
      lastAi = {
        providers: providers.length,
        providerNames: providers.map(function (p) { return p.name + (p.enabled ? "*" : ""); }),
        models: models.length,
        sampleModels: models.slice(0, 3).map(function (m) { return m.displayName + " @ " + m.providerName; }),
        current: current ? { id: current.id, name: current.name, model: current.model } : null
      };
      lastAssistants = {
        count: assistants.length,
        assistants: assistants.slice(0, 4).map(function (a) { return { id: a.id, name: a.name, systemPromptLength: (a.systemPrompt || "").length }; }),
        got: one ? { id: one.id, name: one.name, systemPromptLength: (one.systemPrompt || "").length, enabledPlugins: one.enabledPlugins } : null
      };
      rikka.storage.set("lastAi", lastAi);
      rikka.log("lab ai ok providers=" + providers.length + " models=" + models.length);
    }).catch(function (e) {
      lastAi = "error: " + (e && e.message || e);
      lastAssistants = lastAi;
      rikka.log("lab ai failed: " + lastAi);
    });
    return [{ type: "text", text: "ai/assistants request started" }];
  }
});

rikka.registerTool({
  name: "lab_ai_chat",
  description: "用 rikka.ai.chat 发起一次非流式模型调用（不写入会话），execute 返回 Promise，等待回复并写入 lastAiChat 后把文本作为工具结果返回。",
  parameters: {
    type: "object",
    properties: {
      prompt: { type: "string", description: "用户消息，默认「用一句话打个招呼」" },
      system: { type: "string", description: "可选 system 提示词" },
      providerId: { type: "string", description: "可选服务商 UUID" },
      modelId: { type: "string", description: "可选模型 UUID 或远端 modelId" },
      assistantId: { type: "string", description: "可选助手 UUID，用其 systemPrompt 与默认参数" },
      maxTokens: { type: "integer", description: "可选最大输出 token" }
    },
    required: []
  },
  execute: async function (args) {
    args = args || {};
    var req = {
      messages: [{ role: "user", content: args.prompt ? String(args.prompt) : "用一句话打个招呼" }]
    };
    if (args.system) req.system = String(args.system);
    if (args.providerId) req.providerId = String(args.providerId);
    if (args.modelId) req.modelId = String(args.modelId);
    if (args.assistantId) req.assistantId = String(args.assistantId);
    if (args.maxTokens) req.maxTokens = parseInt(args.maxTokens, 10);
    lastAiChat = "pending";
    try {
      var res = await rikka.ai.chat(req);
      lastAiChat = {
        id: res.id,
        model: res.model,
        finishReason: res.finishReason,
        text: (res.text || "").slice(0, 200),
        reasoning: (res.reasoning || "").slice(0, 100),
        parts: (res.parts || []).map(function (p) { return p.type; }),
        usage: res.usage
      };
      rikka.storage.set("lastAiChat", lastAiChat);
      rikka.log("lab ai chat ok model=" + res.model);
      return [
        { type: "text", text: "AI: " + (res.text || "") },
        { type: "text", text: "model=" + ((res.model && res.model.modelId) || "") + " finish=" + (res.finishReason || "") }
      ];
    } catch (e) {
      lastAiChat = "error: " + (e && e.message || e);
      rikka.log("lab ai chat failed: " + lastAiChat);
      throw e;
    }
  }
});

rikka.registerTool({
  name: "lab_file_read",
  description: "用 rikka.files.list/read 列出插件文件并读第一个（或指定 id），结果写入 lastFileRead。",
  parameters: {
    type: "object",
    properties: {
      id: { type: "string", description: "可选文件 id（f + 12hex）" }
    },
    required: []
  },
  execute: function (args) {
    var wanted = args && args.id ? String(args.id) : null;
    lastFileRead = "pending";
    rikka.files.list().then(function (res) {
      var files = res.files || [];
      if (!files.length && !wanted) throw new Error("no files yet");
      var id = wanted || files[0].id;
      return rikka.files.read(id).then(function (data) {
        lastFileRead = {
          count: files.length,
          names: files.slice(0, 5).map(function (f) { return f.fileName; }),
          read: { id: data.id, fileName: data.fileName, mime: data.mime, size: data.size, base64Length: (data.base64 || "").length }
        };
        rikka.storage.set("lastFileRead", lastFileRead);
        rikka.log("lab file read ok " + data.fileName);
      });
    }).catch(function (e) {
      lastFileRead = "error: " + (e && e.message || e);
      rikka.log("lab file read failed: " + lastFileRead);
    });
    return [{ type: "text", text: "file list/read started" }];
  }
});
