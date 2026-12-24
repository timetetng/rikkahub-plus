// GScore 适配器：rikkahub 当 GScore 的 ws 客户端（适配器）。
// 命中前缀（ww/core...）的用户消息 → MessageReceive（二进制帧 JSON）→ GScore；
// GScore 下发的每条 MessageSend（可能多条）→ 逐条注入当前会话的 assistant 消息。

var DEFAULT_WS_URL = "ws://127.0.0.1:18765/ws/rikkahub?token=lsb//332211";
var DEFAULT_PREFIXES = "ww,core";
var DEFAULT_USER_ID = "1481273488";
var DEFAULT_BOT_ID = "rikkahub";

var sock = null;
var connecting = false;
var connected = false;
var pending = [];
var reconnectTimer = null;
var msgSeq = 0;
var lastConv = null;

function setting(key, fallback) {
  try {
    var v = rikka.settings.get(key, fallback);
    if (v === null || v === undefined || v === "") return fallback;
    return v;
  } catch (e) {
    return fallback;
  }
}

function wsUrl() { return String(setting("wsUrl", DEFAULT_WS_URL)); }
function userId() { return String(setting("userId", DEFAULT_USER_ID)); }
function botId() { return String(setting("botId", DEFAULT_BOT_ID)); }
function userPm() {
  var n = Number(setting("userPm", 6));
  if (!isFinite(n)) return 6;
  return Math.floor(n);
}
function prefixes() {
  var raw = String(setting("prefixes", DEFAULT_PREFIXES));
  return raw.split(",").map(function (s) { return s.trim().toLowerCase(); })
    .filter(function (s) { return s.length > 0; });
}

function log(msg) {
  try { rikka.log("gscore: " + msg); } catch (e) {}
}

function scheduleReconnect() {
  if (reconnectTimer) return;
  reconnectTimer = setTimeout(function () {
    reconnectTimer = null;
    ensureConnected();
  }, 3000);
}

function clearReconnectTimer() {
  if (reconnectTimer) {
    try { clearTimeout(reconnectTimer); } catch (e) {}
    reconnectTimer = null;
  }
}

function ensureConnected() {
  if (connected || connecting) return;
  clearReconnectTimer();
  connecting = true;
  try {
    sock = rikka.ws.connect({
      url: wsUrl(),
      onOpen: function () {
        connecting = false;
        connected = true;
        clearReconnectTimer();
        log("connected");
        flushPending();
      },
      onMessage: function (data, binary) {
        handleGScoreMessage(data);
      },
      onClose: function (code, reason) {
        connecting = false;
        connected = false;
        sock = null;
        log("closed " + code + " " + (reason || ""));
        scheduleReconnect();
      },
      onError: function (err) {
        connecting = false;
        connected = false;
        sock = null;
        log("error " + String(err && err.message || err));
        scheduleReconnect();
      }
    });
  } catch (e) {
    connecting = false;
    connected = false;
    sock = null;
    log("connect failed " + String(e && e.message || e));
    scheduleReconnect();
  }
}

function sendRaw(text) {
  var payload = String(text);
  if (connected && sock) {
    try {
      sock.send(payload, true); // GScore 要求二进制帧（UTF-8 JSON）
      return true;
    } catch (e) {
      log("send failed " + String(e && e.message || e));
      connected = false;
      sock = null;
      scheduleReconnect();
    }
  }
  pending.push(payload);
  ensureConnected();
  return false;
}

function flushPending() {
  if (!connected || !sock) return;
  while (pending.length) {
    var payload = pending.shift();
    try {
      sock.send(payload, true);
    } catch (e) {
      log("flush failed " + String(e && e.message || e));
      pending.unshift(payload);
      connected = false;
      sock = null;
      scheduleReconnect();
      return;
    }
  }
}

function buildReceive(text, imageBase64) {
  var uid = userId();
  var content = [{ type: "text", data: text }];
  for (var i = 0; i < imageBase64.length; i++) {
    content.push({ type: "image", data: "base64://" + imageBase64[i] });
  }
  return {
    bot_id: botId(),
    bot_self_id: botId(),
    msg_id: "rk-" + Date.now() + "-" + (++msgSeq),
    user_type: "direct",
    group_id: null,
    user_id: uid,
    sender: { user_id: uid, nickname: "行简" },
    user_pm: userPm(),
    content: content
  };
}

function guessImageMime(b64) {
  if (b64.indexOf("/9j/") === 0) return "image/jpeg";
  if (b64.indexOf("iVBOR") === 0) return "image/png";
  if (b64.indexOf("R0lGOD") === 0) return "image/gif";
  if (b64.indexOf("UklGR") === 0) return "image/webp";
  return "image/png";
}

function imageUrl(data) {
  var s = String(data === null || data === undefined ? "" : data);
  if (!s) return "";
  if (s.indexOf("link://") === 0) return s.slice(7);
  if (s.indexOf("http://") === 0 || s.indexOf("https://") === 0) return s;
  if (s.indexOf("data:image/") === 0) return s;
  if (s.indexOf("base64://") === 0) {
    var b64 = s.slice(9);
    return "data:" + guessImageMime(b64) + ";base64," + b64;
  }
  return "";
}

function contentToParts(content) {
  var parts = [];
  for (var i = 0; i < content.length; i++) {
    var item = content[i] || {};
    var type = item.type;
    var data = item.data;
    if (type === "text") {
      if (data !== null && data !== undefined && String(data).length > 0) {
        parts.push({ type: "text", text: String(data) });
      }
    } else if (type === "image") {
      var url = imageUrl(data);
      if (url) parts.push({ type: "image", url: url });
    }
    // 其他类型（at/group/reply/log_*/excute_*/recall_message_id 等）忽略
  }
  return parts;
}

function isForMe(msg) {
  // GScore 的定时/广播任务会把每条推送挨个塞给所有在线适配器，这里只收发给自己的私聊。
  var b = msg.bot_id;
  if (b !== undefined && b !== null && String(b) !== "" && String(b) !== botId()) return false;
  if (String(msg.target_type || "") !== "direct") return false;
  var tid = msg.target_id;
  if (tid !== undefined && tid !== null && String(tid) !== "") {
    if (String(tid) !== userId()) return false;
  }
  return true;
}

function handleGScoreMessage(raw) {
  var msg;
  try {
    msg = JSON.parse(String(raw));
  } catch (e) {
    log("bad json from gscore");
    return;
  }
  if (!msg || !Array.isArray(msg.content) || msg.content.length === 0) return;
  var firstType = String((msg.content[0] && msg.content[0].type) || "");
  if (firstType.indexOf("log_") === 0) return;
  if (firstType.indexOf("excute_") === 0) return;
  if (firstType === "recall_message_id") return;
  if (!isForMe(msg)) return;
  var parts = contentToParts(msg.content);
  if (!parts.length) return;

  var conv = lastConv;
  if (!conv) {
    try { conv = rikka.storage.get("lastConversationId"); } catch (e) { conv = null; }
  }
  if (!conv) {
    log("no conversation to inject into");
    return;
  }
  try {
    rikka.injectMessage({
      parts: parts,
      conversationId: String(conv),
      role: "assistant",
      persist: true,
      modelVisible: false,
      trigger: false
    });
  } catch (e) {
    log("inject failed " + String(e && e.message || e));
  }
}

function matchesPrefix(text) {
  var lower = text.toLowerCase();
  var list = prefixes();
  for (var i = 0; i < list.length; i++) {
    if (lower.indexOf(list[i]) === 0) return true;
  }
  return false;
}

rikka.addUserMessageInterceptor(function (payload) {
  if (!payload || typeof payload.text !== "string") return false;
  var text = payload.text.trim();
  if (!text) return false;
  if (!matchesPrefix(text)) return false;
  if (payload.conversationId) {
    lastConv = String(payload.conversationId);
    try { rikka.storage.set("lastConversationId", lastConv); } catch (e) {}
  }
  var imageUrls = [];
  var parts = Array.isArray(payload.parts) ? payload.parts : [];
  for (var i = 0; i < parts.length; i++) {
    var p = parts[i] || {};
    if (p.type === "image" && p.url) imageUrls.push(String(p.url));
  }
  if (imageUrls.length === 0) {
    sendRaw(JSON.stringify(buildReceive(text, [])));
    return true;
  }
  // 用户图片是 content:// 等本地引用，interceptor 要同步返回 true；
  // 异步读附件后再发，不阻塞拦截，不影响不触发模型回复。
  var jobs = imageUrls.map(function (url) {
    return rikka.readAttachment(url).then(function (att) {
      return att && att.base64 ? String(att.base64) : "";
    }).catch(function (e) {
      log("read image failed " + String(e && e.message || e));
      return "";
    });
  });
  Promise.all(jobs).then(function (list) {
    var base64s = list.filter(function (b) { return b.length > 0; });
    sendRaw(JSON.stringify(buildReceive(text, base64s)));
  }).catch(function (e) {
    log("image batch failed " + String(e && e.message || e));
    sendRaw(JSON.stringify(buildReceive(text, [])));
  });
  return true;
});

rikka.on("app.start", function () {
  ensureConnected();
});

log("loaded");
