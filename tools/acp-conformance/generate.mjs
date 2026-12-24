import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  addRule,
  createCore,
  createInitialState,
  defaultConfig,
  formatRulesList,
  listRules,
} from "acp-kernel";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, "../..");
const scenarioDir = path.join(__dirname, "scenarios");
const expectedDir = path.join(root, "acp/src/test/resources/acp-conformance/expected");
const scenarioResourceDir = path.join(root, "acp/src/test/resources/acp-conformance/scenarios");
const check = process.argv.includes("--check");

const core = createCore();

function buildConfig(scenario) {
  const limit = scenario.config?.modelContextLimit ?? 200000;
  const overrides = { ...(scenario.config ?? {}) };
  delete overrides.modelContextLimit;
  return defaultConfig(limit, overrides);
}

/**
 * Normalize non-behavioral output so the Kotlin port can compare against it.
 * Raw core ids are replaced by stable sequence ids; refs and block ids stay.
 */
function normalize(result, scenario) {
  const idMap = new Map();
  const ordered = [];
  for (const message of scenario.messages ?? []) {
    if (!idMap.has(message.id)) {
      idMap.set(message.id, `id${idMap.size + 1}`);
      ordered.push(message.id);
    }
  }
  const walk = (value) => {
    if (Array.isArray(value)) return value.map(walk);
    if (value && typeof value === "object") {
      const out = {};
      for (const [key, child] of Object.entries(value)) {
        if (["createdAt", "runId", "durationMs", "nextRunId"].includes(key)) continue;
        out[key] = walk(child);
      }
      return out;
    }
    if (typeof value === "string" && idMap.has(value)) return idMap.get(value);
    return value;
  };
  const normalized = walk(result);
  if (Array.isArray(normalized)) {
    return normalized.map((item) => {
      if (item && typeof item === "object" && item.blocks) {
        item.blocks = [...item.blocks].sort((a, b) => String(a.blockId).localeCompare(String(b.blockId)));
      }
      return item;
    });
  }
  if (normalized && typeof normalized === "object" && normalized.blocks) {
    normalized.blocks = [...normalized.blocks].sort((a, b) =>
      String(a.blockId).localeCompare(String(b.blockId)),
    );
  }
  return normalized;
}

function runScenario(scenario) {
  let state = createInitialState();
  if (scenario.state) state = { ...state, ...scenario.state };
  const config = buildConfig(scenario);
  const results = [];
  for (const step of scenario.steps) {
    if (step.op === "processTurn") {
      const turn = core.processTurn({
        messages: scenario.messages,
        state,
        config,
        tokenCount: step.tokenCount ?? scenario.tokenCount ?? 0,
        renderTags: step.renderTags ?? "all",
      });
      state = turn.state;
      results.push({ op: "processTurn", messages: turn.messages, state: turn.state, nudge: turn.nudge });
    } else if (step.op === "applyCompression") {
      const applied = core.applyCompression({
        messages: scenario.messages,
        state,
        config,
        ranges: step.ranges,
      });
      state = applied.state;
      results.push({ op: "applyCompression", result: applied });
    } else if (step.op === "rule") {
      const added = addRule(state, step.text);
      state = added.state ?? state;
      results.push({
        op: "rule",
        added,
        rules: listRules(state),
        formatted: formatRulesList(listRules(state)),
      });
    } else {
      throw new Error(`unknown op: ${step.op}`);
    }
  }
  return results;
}

function stable(value) {
  return JSON.stringify(value, null, 2) + "\n";
}

fs.mkdirSync(expectedDir, { recursive: true });
fs.mkdirSync(scenarioResourceDir, { recursive: true });
const scenarios = fs
  .readdirSync(scenarioDir)
  .filter((file) => file.endsWith(".json"))
  .sort();

let failed = 0;
for (const file of scenarios) {
  const scenarioText = fs.readFileSync(path.join(scenarioDir, file), "utf8");
  const scenario = JSON.parse(scenarioText);
  const resourceDest = path.join(scenarioResourceDir, file);
  if (check) {
    const prevScenario = fs.existsSync(resourceDest) ? fs.readFileSync(resourceDest, "utf8") : "";
    if (prevScenario !== scenarioText) {
      console.error(`DIFF ${file}: scenario resource is stale`);
      failed++;
    }
  } else {
    fs.writeFileSync(resourceDest, scenarioText);
  }
  let output;
  try {
    output = normalize(runScenario(scenario), scenario);
  } catch (error) {
    console.error(`FAIL ${file}: ${error.stack ?? error}`);
    failed++;
    continue;
  }
  const dest = path.join(expectedDir, file);
  const next = stable(output);
  if (check) {
    const prev = fs.existsSync(dest) ? fs.readFileSync(dest, "utf8") : "";
    if (prev !== next) {
      console.error(`DIFF ${file}: golden fixture is stale`);
      failed++;
    } else {
      console.log(`ok   ${file}`);
    }
  } else {
    fs.writeFileSync(dest, next);
    console.log(`wrote ${file}`);
  }
}

if (failed > 0) process.exit(1);
