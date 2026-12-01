# RikkaHub+ 上下文压缩 · 与 billion-context-pi 等价实现方案（v2）

> 状态：2026-12-02 调研完成，待实施
> 取代 2026-12-01 的 v1（v1 把“简化版”写成了目标，不作为交付标准）
> 行为基线：`billion-context-pi` 0.1.83 + `acp-kernel` 0.0.98
> 本地参考：`/root/ws/billion-context-pi`、`/root/ws/rikkahub-plus`
> 目标仓库：`timetetng/rikkahub-plus`

---

## 0. 结论先说

当前 RikkaHub+ 的压缩实现是“能跑的自研简化版”，**不是** pi 扩展的等价实现。主要不等价点：

1. 没有逐条消息的 `<acp ...>m00001</acp>` ref 注入，模型无法直接点名区间。
2. 没有完整管线：只做了 `applyView + selectRanges`，缺 `sync-blocks`、`prune` 的摘要重建、`hide calls`、`recommend`、增长式 `nudge`、工具输出型 `emergency truncate`。
3. 压缩块是“消息 id 区间”，pi 是 `directMessageIds / effectiveMessageIds / directBlockIds` 的块图层，支持 T1→T2→T3 蒸馏与存活计数。
4. 摘要消息是 USER 角色 + 自定义头；pi 是 SYSTEM 角色 + `[Compressed conversation section]`。
5. 默认参数不同：pi 是 75% 软阈值 / 95% 紧急 / 保留最近 5 条 + 5K tokens；当前是 80% / 50% / 20 条 + 20K。
6. 当前有“App 自动摘要” (`maybeAutoCompress`)；pi 默认是**模型驱动**：只注入 nudge，由模型调用 `compress`，App 不做自动摘要（紧急时只做机械截断）。
7. 工具名不同：pi 是 `compress` / `decompress` / `search_context` / `acp_status` / `acp_rule`；当前是 `ctx_*`。
8. 没有状态重建、usage/headroom 校准、overflow self-heal、reasoning drop、protected tools 等 host 层行为。

本方案按“可验证的行为等价”重做，并用 **acp-kernel 作为参考 oracle** 建标准一致性测试。

---

## 1. 等价范围（先定边界）

### 1.1 纳入等价

上下文压缩相关的全部模型可见行为：

- ref 分配与 `<acp>` 标签渲染
- 8 段管线：assign refs → sync blocks → prune → filter → hide calls → recommend → nudge → emergency truncate
- T1/T2/T3 块、存活计数、自动提升、解压/复原
- 压缩工具：`compress` / `decompress` / `search_context` / `acp_status` / `acp_rule`
- 保护规则：最近消息/token、最后 USER、protectedTools、protectedLatestTools、媒体消息
- nudge 文本与注入时机（不落库、不显示）
- emergency truncate（工具输出/文本消息）
- 状态侧车、原子写、重启后恢复、会话日志重建
- token 计数（ACP 决策口径）与 usage 下限
- output headroom、overflow self-heal、reasoning drop

### 1.2 不纳入（agent 框架差异）

- `acp_delegate*` 子代理：属于宿主 agent 能力，不是上下文压缩本体（用户已拍板不搬）。
- 宿主消息 DTO、系统提示词拼装、provider 传输、UI 展示。
- 多宿主/session manager/Fleet 等 Pi 专属设施。
- 默认关闭的可选子系统：absorb / crush / CCR / image compression / stripImages。它们默认不启用；如以后要开，另立方案。
- throttleRetry / repetitionGuard / degenerationGuard：属于请求/输出护栏，不是压缩行为；可后续按需搬。

### 1.3 等价判定

- **核心管线**：给定同一组 CoreMessage、同一初始 state、同一 config、同一 tokenCount，Kotlin `processTurn` 的输出（messages / state / nudge / effects）与 acp-kernel 逐字段一致（忽略时间、runId、duration 等非行为字段）。
- **工具**：同一输入下 `compress/decompress/search/status/rule` 的结果文本与副作用一致（允许本地化文案差异，但语义字段一致）。
- **宿主集成**：nudge 不落库、不显示；请求视图带 ref；原始消息永不删；没有 App 自动摘要。

---

## 2. 目标架构

新增纯 Kotlin、无 Android 依赖的 `acp` 内核层，RikkaHub 只做适配：

```
app/src/main/java/me/rerere/rikkahub/acp/
  core/
    AcpCoreMessage.kt          // 对应 acp-kernel CoreMessage
    AcpMessageKind.kt          // text/tool-call/tool-result/reasoning
    AcpRefs.kt                 // m00001 分配、byRaw/byRef、BLOCKED
    AcpTokenizer.kt            // 精确移植 defaultCountTokens
    AcpConfig.kt               // 默认值 + 覆盖
    AcpState.kt                // blocks/refs/nudge/stats/rules/tokenSnapshot...
    AcpBlock.kt                // direct/effective/directBlockIds/tier/survival
    AcpPipeline.kt             // 节点编排 + processTurn
    nodes/                     // AssignRefs/SyncBlocks/Prune/Filter/HideCalls/Recommend/Nudge/Emergency/RenderRefs
    AcpCompression.kt          // applyCompression / T1-T3 / 边界调整
    AcpSearch.kt               // 关键词评分
    AcpTruncate.kt             // 工具输出/文本截断
    AcpStateRebuild.kt         // 从消息日志重建 state
  host/
    UIMessageAcpAdapter.kt     // UIMessage <-> CoreMessage 投影/还原
    AcpRequestView.kt          // 请求前：processTurn + nudge 注入
    AcpUsageMeter.kt           // provider usage 锚点、headroom、overflow
  tools/
    AcpTools.kt                // 5 个工具的 Kotlin 实现
  store/
    AcpStateStore.kt           // sidecar JSON v2 + v1 迁移
```

关键原则：**内核层不引用 `UIMessage`**；adapter 负责两边转换。这样才能直接和 acp-kernel 做一致性测试。

---

## 3. 数据模型（对齐 acp-kernel）

### 3.1 CoreMessage

RikkaHub 的 `UIMessage` 是“一条消息带多个 part”，acp-kernel 是“每个 part 一条 core”。适配规则：

- 文本 part：core id = `message.id`
- reasoning part：core id = `message.id#r<i>`
- tool part：拆成 `tool-call` 与 `tool-result` 两条 core，id 都用 `message.id#t<toolCallId>`
- 同一 base id 的 core 在还原时合并回一个 `UIMessage`
- 图片/附件：core 文本记占位符，token 另计；含媒体的消息默认不可压

`baseIdOf(id)` = `#` 前部分；`syncBlocks` 用 base id 判断消息是否还在。

### 3.2 Block（对齐 schema bcp-block-v1）

```kotlin
data class AcpBlock(
  val blockId: String,                 // b1, b2...
  val runId: String,
  val tier: Int,                       // 1..3
  val topic: String = "",
  val summary: String,
  val directMessageIds: List<String>,  // 本块直接压掉的 core id
  val effectiveMessageIds: List<String>,// 含被嵌套子块的全部原始 id
  val directBlockIds: List<String>,    // 被本块吃掉的子块
  val compressedTokens: Int,
  val createdAt: Long,
  val survivedCount: Int,
  val generation: String,              // young/old
  val active: Boolean,
  val expanded: Boolean = false,
  val restoredInline: Boolean = false,
  val compressCallId: String? = null,
  val startRef: String? = null,
  val endRef: String? = null,
)
```

不变的：

- 活跃块不能重叠；被父块吃掉的子块 `active=false`
- 原始消息永不删；块只改发送视图
- ref 只增不改；`BLOCKED` 表示硬保护不可压

### 3.3 State

```kotlin
data class AcpState(
  val schemaVersion: Int = 1,
  val blocks: List<AcpBlock> = emptyList(),
  val messageRefs: RefMap = RefMap(),
  val tokenSnapshot: Map<String, Int> = emptyMap(),
  val nudge: NudgeState = NudgeState(),
  val stats: Stats = Stats(),
  val rules: List<RuleRecord> = emptyList(),
  val nextRuleId: Int = 1,
  val nextBlockId: Int = 1,
  val nextRunId: Int = 1,
  val terminalStreak: Int = 0,
  val lastPassIds: List<String> = emptyList(),
  val hiddenOrphanRefs: List<String> = emptyList(),
)
```

侧车：`filesDir/compression/<conversationId>.json`，原子写。v1 旧文件迁移：`startMessageId..endMessageId` 展开成 direct/effective ids；消息不存在的块置 `active=false`；其余字段补默认。

---

## 4. 管线规格（必须逐节点对齐）

### 4.1 assign-refs

- `m00001` 起，宽度 5，最大 99999。
- 遍历 core messages，按当前顺序给未分配过的 raw id 分配 ref。
- 含媒体、或命中 `protectedTools/protectedLatestTools` 的消息分配 `BLOCKED`，不分配 m 号。
- `shouldSkip`：检索注入等临时消息不占 ref。
- 已存在的 ref 永远保留（重启后稳定）。

### 4.2 sync-blocks

- 计算 present base ids。
- 被 `directBlockIds` 吃掉的块、`expanded=true` 的块 → inactive。
- 其余块：`effectiveMessageIds` 任一 base id 还在，或摘要消息还在 → active；否则 inactive。
- 每次 sync 后 `advanceSurvival`：存活一圈 `survivedCount++`；达到 `promotionThreshold=5` 从 young 变 old。
- tokenSnapshot 只保留 live ref。

### 4.3 prune

- 对每个 active block，在发送视图中：删除其 `effectiveMessageIds` 覆盖的消息，在最早被删消息的位置插入一条 **SYSTEM** 摘要消息：
  `[Compressed conversation section]`（有主题时 `— 主题`）+ 换行 + summary。
- 第一条 USER 消息永远保留。
- 摘要插入点要做 tool-pair 安全对齐：不能把 tool-call 和 tool-result 拆开。
- 删除孤立的 reasoning / tool-result / tool-call。

### 4.4 filter

- 保留扩展点 `MessageFilter`；RikkaHub 第一版不注册任何 filter，但管线节点存在，行为等价于 no-op。

### 4.5 hide calls

- 已被消费的 `compress` 工具调用/结果从发送视图隐藏，避免自我指涉。
- 活跃块对应的 compress 调用保留（并压缩其文本），最近 `KEEP_LAST_ORPHANED` 个孤立 compress 调用保留。
- `acp_rule` 调用/结果永远保留。

### 4.6 recommend

- 计算 protected zone：
  - 最近 `preserveRecentMessages=5` 条 visible message
  - 最近 `preserveRecentTokens=5000` tokens
  - 最后一条 USER
  - protectedTools / protectedLatestTools
  - 媒体消息
- 剩余消息按“可压段”切分：
  - USER 消息作为段边界：一段最多含 3 条 user 消息
  - 遇到保护消息/空洞就断段
  - 工具调用/结果必须成对；区间边界自动扩到 tool pair 完整
- 过滤掉 token 为 0 的段；每段给出 refs、tokens、chars、toolPct、userMsgs。
- `mergeRangesToThreshold(minCompressRange=5000 chars)`：不足 5000 字符的相邻段合并，避免碎片摘要。

### 4.7 nudge

默认参数：

- 软阈值 `maxContextLimitPct=0.75`
- 最低触发 `minContextLimitPct=0.45`
- 紧急阈值 `emergencyThresholdPct=0.95`
- 增长步长 `growthFloor=growthCap=50000`
- 增长下限 `minGrowthFloor=20000`，`minGrowthRatio=0.45`
- `tier2GrowthMultiplier=1.5`
- T2/T3 触发块数：`tier2Trigger=1000`、`tier3Trigger=2000`（注意是“可用块计数”，不是 token）

决策：

- usage ≥ 75% 或 ≥95%：按 T1/T2/T3 的 pending 选最大者；pending 必须 ≥ `minPressureBenefit` 才注入，否则抑制并给原因。
- 未过阈值：按增长量 `tokenCount - lastNudgeShownTokens ≥ growthFloor` 触发；第一次看到大量可压内容也有 `firstSightMassReady`。
- 同一 turn 内普通 nudge 去重；emergency nudge 允许重复。
- nudge 文本用 pi 的 `renderNudgeText` 模板（可中文化，但语义/数字必须一致）。
- nudge 作为 USER 消息只进发送视图，不落库、不显示。

### 4.8 emergency truncate

- usage ≥ 95% 时执行，只改发送视图：
  1. 从最大工具输出/文本消息开始截断（保留最近 `preserveRecentMessages` 条）
  2. 截断单位是 token 预算，不是简单丢整条
  3. 记录 `truncatedCount` / `savedTokens`
- 连续 3 次“无可压缩收益 + 无可截断内容” → `terminalEscape` 信号，UI 提示一次，不无限重试。

### 4.9 render-refs

- 请求视图最后一步，给每条有 ref 的 core message 文本前加：
  `<acp tokens="2.1K" type="tool:bash">m00175</acp>\n`
- token 数用 `defaultCountTokens`（CJK 1 字 = 1 token，其他 4 字符 = 1 token），加 thinking tokens。
- 已存在的 own tag 先去掉再加，防止重复。
- 标签只存在于发送视图，不写 DB、不在 UI 显示。

---

## 5. 工具规格

工具名必须与 pi 一致：

| 工具 | 行为 |
|---|---|
| `compress` | 输入 `ranges: [{start,end,topic,summary}]`；支持 `m00001`/`m00001..m00005`/`b1..b2`；校验边界、保护、重叠；写 block；返回每个 range 的结果 |
| `decompress` | 按 blockId 解压；`active=false` 且 `expanded=true`；返回原文（截断 30K chars） |
| `search_context` | 在 active block 摘要 + 可见消息中做 BM25/关键词搜索；返回 block id/ref + 预览 |
| `acp_status` | 用量、窗口、blocks、可压段（带 ref）、protected 段、nudge 原因 |
| `acp_rule` | 记录/列出规则；50 条 × 300 字；硬保护 |

`compress` 输入解析要宽容：接受 JSON 数组、`{ranges:[...]}`、`start/end` 或 `startRef/endRef` 别名；错误返回原因，不静默改。

---

## 6. 默认配置（与 pi 对齐）

| 项 | 值 |
|---|---|
| 软阈值 | 75% |
| 紧急阈值 | 95% |
| 保留最近消息 | 5 条 |
| 保留最近 token | 5000 |
| 最小压缩段 | 5000 字符 |
| 摘要最大长度 | 20000 字符 |
| 摘要最小长度 | 50 字符 |
| T2/T3 | 启用；1000 / 2000 块触发 |
| 存活提升 | 5 轮 |
| nudge 增长 | 50000 tokens |
| output headroom | 窗口的 25% 上限 |
| reasoning drop | 开；阈值 2048 |
| rule | 开（用户要求；pi 默认关，作为本项目显式差异） |
| 自动摘要 | **关**（pi 没有 App 自动摘要） |

RikkaHub 的设置项保留，但默认值改成上表；`立即压缩`按钮保留为宿主 UI 扩展，不属于自动行为。

---

## 7. 标准一致性测试（核心交付物）

### 7.1 目的

把“和 pi 一致”变成 CI 可重复验证的事实，而不是口头承诺。

### 7.2 结构

```
tools/acp-conformance/
  package.json                 // devDependency: acp-kernel@0.0.98
  package-lock.json
  generate.mjs                 // 跑 oracle，生成/校验 golden
  scenarios/*.json             // 场景输入
app/src/test/resources/acp-conformance/
  scenarios/*.json             // 与上面同一份（或由脚本复制）
  expected/*.json              // 固定输出
app/src/test/java/.../AcpConformanceTest.kt
```

### 7.3 场景格式

```json
{
  "name": "t1-basic",
  "config": {"modelContextLimit": 200000, "preserveRecentMessages": 5, "preserveRecentTokens": 5000},
  "tokenCount": 120000,
  "state": { "...": "seed state" },
  "messages": [{"id":"u1","role":"user","contentType":"text","text":"..."}],
  "op": "processTurn"   // 或 compress/decompress/search/status/rule
}
```

### 7.4 oracle 生成

`generate.mjs` 直接 import `acp-kernel`：

```js
import { processTurn, createInitialState, defaultConfig } from "acp-kernel";
```

输出前做归一化：

- core id 按出现顺序映射成 `id1,id2...`，同时保留 ref 编号
- 忽略 `createdAt`、`runId`、`durationMs`、`nextRunId`
- block 按 blockId 排序
- summary 文本精确比较
- 浮点/百分比按 JSON 原值比较

### 7.5 Kotlin 测试

`AcpConformanceTest`：

1. 遍历 `scenarios/*.json`
2. 用 Kotlin 内核跑同一场景
3. 归一化后与 `expected/*.json` 做 JSON diff
4. 失败时打印第一处差异路径

另加 adapter 测试：

- `UIMessage -> CoreMessage -> UIMessage` 往返（文本/工具/推理/图片）
- tool-call 与 tool-result 拆分/合并
- 空消息、多 part、同一消息多个工具调用的边界

### 7.6 必测场景（第一批 20 个）

1. assign refs：顺序、BLOCKED、已有 ref 不重发
2. sync：块失效、父块吃子块、expanded 不复活
3. prune：摘要插入位置、第一条 USER 保留、SYSTEM 角色
4. 摘要文本精确匹配 `[Compressed conversation section]`
5. tool pair：区间边界自动扩到完整 pair
6. protected：最近 5 条 / 5000 tokens / 最后 USER
7. protectedTools / protectedLatestTools
8. recommend：分段、user 边界、碎片合并 5000 chars
9. nudge：75% 首次、增长 50K、去重、emergency 重复
10. nudge：T2/T3 触发条件
11. applyCompression：T1 基本
12. T2：吃多个 T1，tier=2，子块 inactive
13. T3：吃 T2，tier=3
14. 解压：恢复原文、expanded 不复活
15. 重叠/越界/保护区间拒绝
16. emergency truncate：大工具输出、文本、无可截断
17. terminalEscape：连续 3 次
18. search：关键词/中文/CJK 评分
19. rule：记录/列出/重复/上限/硬保护
20. state rebuild：从消息日志恢复 blocks/refs

### 7.7 CI

新增 `.github/workflows/acp-conformance.yml`：

- Node 22：`npm ci` + `node generate.mjs --check`（golden 过期即失败）
- JDK 21：`./gradlew :app:testDebugUnitTest --tests '*AcpConformanceTest*'`
- 只跑单测，不出 APK

APK 仍走现有 `build.yml`。

---

## 8. 实施阶段

### M0 一致性测试骨架（先做）

- 建 `tools/acp-conformance`，锁定 acp-kernel 0.0.98
- 写 3 个最小场景（refs/prune/nudge）跑通 oracle
- 建 Kotlin 测试骨架与 JSON diff
- **验收：oracle 可重复生成，CI job 能跑**

### M1 内核数据层

- CoreMessage / refs / tokenizer / state / block / config
- UIMessage adapter
- state store v2 + v1 迁移
- **验收：adapter 往返测试 + 3 个 conformance 场景**

### M2 管线

- assign/sync/prune/filter/hide/recommend/nudge/emergency/render
- **验收：20 个 conformance 场景全绿**

### M3 工具与分层

- compress/decompress/search_context/acp_status/acp_rule
- T1/T2/T3、边界调整、保护校验
- **验收：工具级 conformance + 单测**

### M4 宿主接入

- `GenerationHandler` 请求前跑 processTurn；nudge 隐藏注入
- 删除 App 自动摘要；保留手动“立即压缩”按钮（走 compress 工具）
- usage 锚点 + output headroom + 工具输出预算
- UI：圆环、压缩面板、规则列表
- **验收：真机长会话；原始消息不丢；nudge 不显示**

### M5 边角与收尾

- state rebuild、overflow self-heal、reasoning drop、protected tools 设置
- 旧侧车迁移
- 全量 conformance + APK + handoff

---

## 9. 验收标准

1. `AcpConformanceTest` 全部场景通过，且 `generate.mjs --check` 无 diff。
2. 默认配置与第 6 节一致。
3. 发送视图与 acp-kernel 对同一输入的结果一致（归一化后逐字段）。
4. 原始 `messageNodes` 永不删除；解压可恢复。
5. nudge 不落库、不在 UI 显示。
6. 没有 App 自动摘要；只有模型调用 `compress` 或用户点“立即压缩”。
7. 真机：长会话超过 75% 出现 nudge；模型压缩后圆环下降；95% 有机械截断。

---

## 10. 风险

| 风险 | 处理 |
|---|---|
| UIMessage 多 part 与 CoreMessage 投影丢失结构 | adapter 独立单测 + 往返测试；工具结果合并回同一 UIMessage |
| pi 版本升级导致行为漂移 | acp-kernel 版本锁定；`generate.mjs --check` 在 CI 报警；升级需重新审计 diff |
| token 计数不一致导致 nudge 时机不同 | 精确移植 `defaultCountTokens`；场景里固定 tokenCount |
| 删自动摘要后用户体验变化 | 保留 nudge + 手动按钮；真机验证模型会主动 compress |
| 旧侧车块失效 | v1 迁移 + syncBlocks 自动失效，不删原文 |
| 实现量大 | M0 先锁 oracle；每个节点独立测试；不一次性重写 |

---

## 11. 参考

- `billion-context-pi` 0.1.83：`src/index.ts`、`src/tokenize.ts`、`src/state.ts`、`src/messages.ts`、`src/overflow-selfheal.ts`、`src/reasoning-drop.ts`
- `acp-kernel` 0.0.98：`src/refs.ts`、`src/sync.ts`、`src/prune.ts`、`src/recommend.ts`、`src/nudge.ts`、`src/truncate.ts`、`src/compress.ts`、`src/search.ts`、`src/rules.ts`、`src/tokenize.ts`
- `billion-context-pi/schema/bcp-block-v1.json`
- `CONFIGURATION.zh-CN.md`
