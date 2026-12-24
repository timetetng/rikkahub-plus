# Rikka+ · RikkaHub Plus

> 跑在 Android 上的原生 LLM 聊天与 Agent 客户端（Kotlin + Jetpack Compose + Material You），支持多模型对话、酒馆兼容层、本地工具与执行环境、可编程插件、技能与记忆、上下文压缩。

当前版本：`3.0.0`（`versionCode 231`）

| | |
|---|---|
| 包名 / 应用名 | `me.rerere.rikkahub` / Rikka+ |
| 技术栈 | Kotlin、Jetpack Compose、Material 3、ObjectBox、Chaquopy、QuickJS |
| 最低版本 | Android 8.0（API 26），`compileSdk 37` |
| 许可 | AGPL-3.0 |

## 1. 功能总览

### 1.1 对话与模型

- 多提供商：OpenAI / Anthropic / Google 协议，以及任意兼容接口的自定义 provider（base URL、headers、body、模型列表）
- 流式输出、思考链（reasoning）展示与推理等级控制、多模型收藏与快速切换
- 对话分支、重新生成、消息编辑 / 删除 / 翻译、预设消息
- 全文搜索：会话与消息检索（中文分词）
- 多模态输入：图片、文件附件；图片生成调用
- 更新检查：读取 GitHub Releases 最新正式版，自动提示新版本并可下载安装；可在设置-通知中暂停
- 消息内的 `<<<MSG>>>` 多气泡拆分与 `<<<SILENT>>>` 静默回复
- `ask_user` 交互卡片，支持选项与自由填写

### 1.2 酒馆（SillyTavern）兼容层

- 角色卡：V2/V3 JSON（PNG 内嵌）导入，保留示例对话、备选开场白、作者备注、历史后指令、深度提示、内嵌世界书等字段；支持 PNG / JSON 无损导出与字段编辑
- 世界书（Lorebook）：关键词逻辑、整词 / 正则 / 大小写、扫描深度、常驻、跨书分组与权重、概率、粘性 / 冷却、延迟激活、递归控制、token 预算等
- 宏引擎：变量（`{{getvar::}}`、`/setvar` 等）、条件、随机、对话感知（`{{lastUserMessage}}`、`{{idleDuration}}` 等）
- 斜杠命令：输入框直接执行内置命令（`/impersonate`、`/continue`、`/sysgen`、`/reroll-pick`、`/char-update`、`/persona` 等）
- 人设（Persona）：多档注入位置、按角色绑定、独立 SYSTEM 消息
- 导演备注（Author's Note）：注入深度与角色
- 群聊：多角色同场，独立提示词 / 人设 / 模型，多种选人策略与自动接话

### 1.3 助手、技能与记忆

- 助手（Assistant）：system prompt、上下文模板、正则输入 / 输出替换、预设与快捷消息、世界书 / 模式注入绑定
- 技能（Skills）：目录 + `SKILL.md`，支持按需加载、关键词自动触发、外部技能目录、GitHub 安装与更新检测
- 内置技能：`grill-me`、`make-a-skill`、`rikkahub-plugin`，首次启动释放到共享技能目录（不自动启用）
- 记忆：长期记忆（`MEMORY.md`）、每日日志、scratchpad，按助手隔离或全局共享；支持自动摘要与 `memory_*` 工具
- 上下文压缩：ACP 压缩协议、token 估算与压缩节点管理
- 生成主循环：步数上限（默认 96）、跨步重复工具调用拦截、工具读写锁、文本退化检测、长任务进度提醒

### 1.4 插件系统

- 双运行时：JS 插件使用 QuickJS；Kotlin/dex 插件通过 `DexClassLoader` 加载 APK / JAR / dex
- 能力：工具（同步或 Promise / 回调异步）、提示词片段、事件钩子、定时器、HTTP `fetch` / `fetchStream`、storage、settings、输入 / 输出 transformer、通知、消息注入、附件读取、插件文件落盘、只读会话 API、模型 API、助手卡 API
- UI 插件：`ui.pages` / `ui.toolCards` 本地 WebView 页面（虚拟域 + `window.rikka` 同步 / 异步桥），以及设置页入口 `ui.settingsEntries`、输入框快捷按钮 `ui.inputActions`
- 管理：插件页支持 ZIP / 文件夹 / GitHub 导入、独立开关、热重载、卸载与设置编辑；按助手启用 `enabledPlugins`
- 示例与文档：内置 `runtime_lab 0.5.0`（首次启动释放）、示例 `hello_dex 1.3.0` 与 `samples/plugins/*`；完整 API 文档随内置技能 `rikkahub-plugin` 提供（源码在 `app/src/main/assets/skills/rikkahub-plugin/`）

### 1.5 消息与文件展示

- 文件卡片（`FileCard`）：聊天中的 Document part 与工具产物统一显示为文件卡片；点击按 MIME / 扩展名交给对应应用打开（APK 走安装器，并处理未知来源安装权限；本地 `file://` 自动转 FileProvider）
- 长按菜单：打开、选择打开方式、修改默认打开方式（`file_open_defaults` 按扩展名 / 文件名保存）、转发分享、复制路径
- 视频 / 音频卡片：工具输出的 Video / Audio part 直接显示在消息流；视频显示 16:9 预览帧与时长，音频为紧凑卡片；点击在应用内 ExoPlayer 弹窗播放，支持 part 自带的请求头（如 Referer / User-Agent）

### 1.6 AI 工具集

模型可调用的本地能力，在助手设置里逐项开关：

| 工具 | 说明 |
|---|---|
| `file_read/write/list/search/copy/move/delete`、`execute_command`、`execute_python`、`eval_javascript` | 应用沙箱文件操作、shell、Chaquopy Python 3.12 常驻解释器、QuickJS 持久上下文 |
| `codemode` | 用同步 JavaScript 编排多次工具调用，减少来回轮次 |
| `calculator`、`database_query` | 计算器；SQLite 只读查询 |
| `task_*`、`memory_*`、`use_skill`、`acp_*` | 任务待办、长期记忆、技能加载、ACP 上下文规则 |
| `get_time`、`clipboard`、`text_to_speech`、`ask_user`、`present_file`、`screen_time`、`calendar_*`、`phone_use` | 时间、剪贴板、语音、用户交互、文件展示、屏幕时间、日历、无障碍设备操作 |
| `web_fetch`、`search_*` | 任意 URL 请求；18 种搜索后端（Brave / Bing / Exa / Tavily / SearXNG / Serper / Jina / Firecrawl / Perplexity / 智谱 / Bocha / Metaso / LinkUp / Ollama / Grok / Tinyfish / RikkaHub / 自定义 JS） |
| `workspace_*` | 工作区（proot 沙箱）文件读写与 shell |
| `conversation_*`、`worker_*`、`teammate_*`、`send_message` | 跨会话与多智能体协作 |
| `env_*` | 容器 / 真机 / Termux / SSH 执行环境，见第 2 节 |
| `plugin__<插件 id>__<工具名>` | 由已启用插件注册的工具，含同步与异步工具 |
| MCP | 接入 MCP 服务器，工具自动发现并并入工具表 |

### 1.7 文档、多媒体、语音、数据与 Web

- **文档**：PDF / DOCX / PPTX / EPUB 解析；Markdown / 代码高亮；Mermaid 渲染
- **语音**：ASR（DashScope、StepFun、OpenAI Realtime、MiMo、火山引擎等）与多提供商 TTS，可被 `text_to_speech` 工具调用
- **数据**：备份 / 恢复（本地文件、S3、WebDAV）；助手与设置导入 / 导出；会话导出（Markdown / JSON 等）
- **Web 与附带模块**：`web/` 内置 Ktor 服务端托管 `web-ui/`（React + TypeScript + pnpm）前端；另有 `trace-cli/`、`locale-tui/`、`search/`、`speech/`、`document/`、`ai/` 等独立模块

## 2. 执行环境工具（`env_*`）

让模型直接在本机的容器、真机全局命名空间、Termux 或远程主机里执行命令、读写文件，不必手写多层 `su -c` 转义。

| 工具 | 参数 | 行为 |
|---|---|---|
| `env_exec` | `command`, `target?`, `cwd?`, `timeout_sec?` | 在指定环境执行命令，返回 `exit_code / stdout / stderr`；超时会 kill 进程树 |
| `env_read_file` | `path`, `target?`, `offset?`, `limit?` | 按行读取文本；大文件需指定范围 |
| `env_write_file` | `path`, `content`, `target?` | 写入文本（base64 管道，自动建父目录） |
| `env_edit_file` | `path`, `old_string`, `new_string`, `replace_all?`, `target?` | 精确替换，不依赖目标环境有 Python；支持 `edits[]` 一次改多处 |
| `env_list` | `target?` | 运行中的容器、各环境后台任务、容器内进程概览 |
| `env_bg` | `name`, `command`, `target?`, `notify?` | 提交后台长任务，立即返回；容器内交给 systemd，root / Termux 使用 `setsid` + 日志 |
| `env_log` | `name`, `lines?`, `target?` | 查询后台任务状态和日志尾部 |

**`target` 取值**（省略时使用助手配置的默认环境）：

| 值 | 含义 |
|---|---|
| `arch` | 默认 droidspaces 容器（可在助手设置中换默认容器） |
| `ct:<名字>` | 指定名字的另一个 droidspaces 容器 |
| `root` | 真机全局 mount namespace（可访问 `/data/user/0`、`/data/adb` 等） |
| `termux` | ZeroTermux 环境 |
| `ssh:<别名>` | 远程主机；使用容器内 `~/.ssh/config` 的别名、密钥与端口 |

- **路径自动翻译**：容器内宿主目录常见于 `/mnt/hostlocal`、`/mnt/media0` 等，工具按宿主视角传入路径并在结果中返回 `path_mapped`
- **执行通道**：命令经 `su` 与设备侧执行器 `/data/local/exec-tool.sh <mode> <容器名>` 送入目标环境，命令体走 stdin，引号、反引号、`$()` 和内嵌 heredoc 不需额外转义
- **助手级默认值**：默认环境、默认工作目录；单次调用参数可覆盖
- **注意事项**：`env_bg` 后台任务不继承执行器的环境变量；单次 `env_read_file` / `env_write_file` 上限 2 MB；工具不自动配置挂载，挂载变更需改容器配置后重启容器
- **依赖设备侧配置**：执行器脚本与容器配置属于设备侧，不在仓库内；未配置时核心聊天功能不受影响，仅 `env_*` 工具不可用

## 3. 目录结构

```text
app/                         Android 主模块：UI / ViewModel / 数据层 / 工具 / 插件运行时
├── src/main/java/.../data/ai/        生成循环、工具、transformer、提示词
├── src/main/java/.../plugin/         插件管理、JS/Dex 运行时、插件服务与 UI 桥
├── src/main/java/.../ui/             Compose 界面与页面
├── src/main/assets/plugins/runtime_lab/     内置示例插件
└── src/main/assets/skills/           内置技能文档
plugin-api/                  Kotlin/dex 插件编译期 API
samples/dex-plugin/          Kotlin/dex 示例插件（hello_dex）
samples/plugins/             JS 示例插件（dice / textstat / brief / runtime_lab 等）
acp/                         ACP 上下文压缩协议（纯 Kotlin/JVM）
ai/                          AI SDK 抽象：Provider 适配、消息与流式处理
search/                      搜索后端实现
speech/                      ASR / TTS
document/                    PDF / DOCX / PPTX / EPUB 解析
workspace/                   proot 工作区沙箱
web/ + web-ui/               内置 Ktor 服务端与 React 前端
highlight/ material3/ common/ 高亮、主题与通用组件
build-logic/                 Gradle 约定插件
```

## 4. 运行前提

- **基础运行**：Android 8.0+（arm64-v8a）；普通聊天、模型与插件 JS 运行不依赖 root
- **`env_*` 执行环境**（按需）：
  - KernelSU / 可用的 `su`（用于进入真机 root 或调用容器执行器）
  - **droidspaces** 及容器（默认容器名 `arch`，可在助手设置里修改）
  - 设备侧执行器 `/data/local/exec-tool.sh` 与相应工作目录
  - 可选：ZeroTermux；远程 SSH 主机（别名写在容器 `~/.ssh/config`）
- 没有配置这些设备侧组件时，核心对话、模型 API、插件与内置工具仍可使用，`env_*` 会不可用

## 5. 构建、测试与发布

### CI

工作流位于 `.github/workflows/build.yml`：

| 触发 | 行为 |
|---|---|
| 推送 `v*` tag | 运行测试与构建，上传产物并自动创建 GitHub Release |
| 手动 `workflow_dispatch` | 运行测试与构建，只上传 artifact，不创建 Release |

CI 流程：

1. 安装 JDK 21、Node 22、pnpm 11、Python 3.12 与 web-ui 依赖
2. 运行 `:ai` 模型注册表测试
3. 运行 `:app:testDebugUnitTest` 白名单单测（ACP 压缩、EnvToolsPayload、ToolLocks、TaskTimer、TimeReminderTransformer、GenerationPrompts、PluginHttpStream 等）
4. `./gradlew assembleRelease --no-build-cache`，上传 `rikkahub-plus-fresh`（arm64 release APK）
5. `./gradlew :sample-dex-plugin:assembleDebug --no-build-cache`，上传 `sample-dex-plugin`

### 本地构建

需要 Android SDK（`compileSdk 37`、`minSdk 26`）与 JDK 21；构建 web-ui 需要 Node 22 + pnpm 11。

```bash
./gradlew assembleRelease -x :web:buildWebUi   # 跳过 web 前端构建
./gradlew assembleDebug
./gradlew test
./gradlew lint
```

- 签名配置来自 `local.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）；CI 使用仓库内 `app/app.key`
- Python 依赖由 Chaquopy 3.12 管理，见 `app/build.gradle.kts` 的 `chaquopy.pip` 配置
- 插件 API 模块为 `plugin-api`；Kotlin/dex 示例模块为 `sample-dex-plugin`

### 版本与发布

- 版本号位于 `app/build.gradle.kts`：`versionCode` 每次发布 +1，`versionName` 使用 `MAJOR.MINOR.PATCH`
- 当前版本：`3.0.0`（`versionCode 231`）
- 发布流程：更新版本号与文档 → 提交 → 打 tag `vX.Y.Z` 并推送 → CI 自动构建并发布 Release（APK 挂载到 Release）

## 6. 开发约定与许可

- 开发约定、模块说明与代码规范见 [`AGENT.md`](AGENT.md)
- 插件开发完整 API、权限、示例与排错见内置技能 `rikkahub-plugin`（仓库源码：`app/src/main/assets/skills/rikkahub-plugin/`）
- 本仓库遵循 **AGPL-3.0**，详见 [`LICENSE`](LICENSE)
