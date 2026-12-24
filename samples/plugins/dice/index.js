rikka.log("dice plugin loaded");

function randInt(n) {
  return Math.floor(Math.random() * n) + 1;
}

rikka.registerTool({
  name: "roll_dice",
  description: "掷骰子。sides 为面数（默认 6），count 为个数（默认 1，最多 20）。",
  parameters: {
    type: "object",
    properties: {
      sides: { type: "integer", description: "骰子面数，2~1000，默认 6" },
      count: { type: "integer", description: "骰子个数，1~20，默认 1" }
    },
    required: []
  },
  execute: function (args) {
    var sides = Math.floor(Number(args && args.sides));
    if (!isFinite(sides) || sides < 2) sides = 6;
    if (sides > 1000) sides = 1000;
    var count = Math.floor(Number(args && args.count));
    if (!isFinite(count) || count < 1) count = 1;
    if (count > 20) count = 20;
    var rolls = [];
    var sum = 0;
    for (var i = 0; i < count; i++) {
      var v = randInt(sides);
      rolls.push(v);
      sum += v;
    }
    var detail = count > 1 ? " = " + sum : "";
    return [{ type: "text", text: count + "d" + sides + ": [" + rolls.join(", ") + "]" + detail }];
  }
});

rikka.registerTool({
  name: "flip_coin",
  description: "抛硬币，返回正面或反面。",
  parameters: { type: "object", properties: {}, required: [] },
  execute: function () {
    return [{ type: "text", text: Math.random() < 0.5 ? "正面" : "反面" }];
  }
});
