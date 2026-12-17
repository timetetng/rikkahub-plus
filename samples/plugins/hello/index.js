rikka.log("hello plugin loaded");

rikka.registerTool({
  name: "ping",
  description: "Echo a greeting from the sample plugin.",
  parameters: {
    type: "object",
    properties: {
      who: { type: "string", description: "Who to greet" }
    },
    required: []
  },
  execute: function (args) {
    var who = (args && args.who) ? String(args.who) : "world";
    return [{ type: "text", text: "pong from hello plugin, " + who }];
  }
});

rikka.addSystemPromptSection({
  id: "hello",
  content: "A sample plugin named hello is loaded. Its ping tool returns a greeting."
});
