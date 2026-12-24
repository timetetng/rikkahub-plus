rikka.log("textstat plugin loaded");

var CJK_RE = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]/g;

function countCjk(text) {
  var m = text.match(CJK_RE);
  return m ? m.length : 0;
}

rikka.registerTool({
  name: "text_stats",
  description: "统计一段文本的字符数、词数（英文按单词、中文按字）、行数和预计朗读时间。",
  parameters: {
    type: "object",
    properties: {
      text: { type: "string", description: "要统计的文本" }
    },
    required: ["text"]
  },
  execute: function (args) {
    var text = args && args.text != null ? String(args.text) : "";
    if (!text) return [{ type: "text", text: "text 不能为空" }];
    var chars = text.length;
    var noSpaces = text.replace(/\s/g, "").length;
    var lines = text.split(/\r?\n/).length;
    var cjk = countCjk(text);
    var latin = text.replace(CJK_RE, " ").match(/[A-Za-z0-9]+/g);
    var latinCount = latin ? latin.length : 0;
    var words = cjk + latinCount;
    var minutes = Math.max(1, Math.round(cjk / 300 + latinCount / 200));
    return [{
      type: "text",
      text: "字符 " + chars + "（不含空白 " + noSpaces + "），词/字 " + words + "，行 " + lines + "，预计朗读约 " + minutes + " 分钟"
    }];
  }
});
