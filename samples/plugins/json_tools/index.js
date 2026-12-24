rikka.log("json_tools plugin loaded");

function query(value, path) {
  if (!path) return value;
  var parts = String(path).replace(/\[(\d+)\]/g, ".$1").split(".").filter(function (p) { return p !== ""; });
  var cur = value;
  for (var i = 0; i < parts.length; i++) {
    if (cur === null || cur === undefined) return undefined;
    cur = cur[parts[i]];
  }
  return cur;
}

rikka.registerTool({
  name: "json_pretty",
  description: "把一段 JSON 文本格式化（缩进 2 空格）。",
  parameters: {
    type: "object",
    properties: {
      json: { type: "string", description: "JSON 文本" }
    },
    required: ["json"]
  },
  execute: function (args) {
    var raw = args && args.json != null ? String(args.json) : "";
    try {
      var obj = JSON.parse(raw);
      return [{ type: "text", text: JSON.stringify(obj, null, 2) }];
    } catch (e) {
      return [{ type: "text", text: "JSON 解析失败: " + String(e && e.message || e) }];
    }
  }
});

rikka.registerTool({
  name: "json_query",
  description: "按路径读取 JSON 中的值，路径用点号分隔，例如 data.items.0.name。",
  parameters: {
    type: "object",
    properties: {
      json: { type: "string", description: "JSON 文本" },
      path: { type: "string", description: "路径，如 data.items.0.name" }
    },
    required: ["json"]
  },
  execute: function (args) {
    var raw = args && args.json != null ? String(args.json) : "";
    try {
      var obj = JSON.parse(raw);
      var value = query(obj, args && args.path);
      if (value === undefined) return [{ type: "text", text: "(未找到)" }];
      return [{ type: "text", text: typeof value === "string" ? value : JSON.stringify(value) }];
    } catch (e) {
      return [{ type: "text", text: "JSON 解析失败: " + String(e && e.message || e) }];
    }
  }
});
