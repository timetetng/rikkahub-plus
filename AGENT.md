# Repository Guidelines

## Project Overview

Rikka+（RikkaHub Plus）是原生 Android LLM 聊天与 Agent 客户端，包名 `me.rerere.rikkahub`，使用 Kotlin + Jetpack Compose + Material 3。当前版本 `3.0.0`（`versionCode 231`，以 `app/build.gradle.kts` 为准）。

功能、插件、工具与构建的完整说明见 `README.md`。

## 文档位置

- `README.md`：项目总文档
- 插件开发 API 与架构：`app/src/main/assets/skills/rikkahub-plugin/`（`SKILL.md`、`API.md`、`REFERENCE.md`、`TEMPLATE.md`）
- 插件示例：`samples/plugins/`（JS）、`samples/dex-plugin/`（Kotlin/dex）

## 代码入口与定位

| 要做什么 | 先看哪里 |
|---|---|
| 应用入口 / 依赖注入 | `app/src/main/java/me/rerere/rikkahub/RikkaHubApp.kt`、`di/AppModule.kt` |
| 生成主循环、步数限制、工具执行 | `data/ai/GenerationHandler.kt`、`service/ChatService.kt` |
| 系统提示词组装 | `data/ai/GenerationPrompts.kt`、`data/ai/prompts/SystemPromptAssembler.kt`、`PromptAssembler.kt` |
| 输入 / 输出消息管线 | `data/ai/transformers/Transformer.kt` 及其实现 |
| 工具实现 | `data/ai/tools/`（`FileTools`、`EnvTools`、`ShellTools`、`CodemodeTool`、`SearchTools`、`AcpTools` 等） |
| 助手 / 会话 / 消息模型 | `data/model/Assistant.kt`、`data/model/Conversation.kt`、`ai/src/main/java/me/rerere/ai/ui/Message.kt` |
| 数据存储与迁移 | `data/datastore/PreferencesStore.kt`、`data/datastore/migration/`、`data/db/` |
| 记忆系统 | `data/memory/`、`data/files/MemoryNamespace.kt` |
| ACP 上下文压缩 | `acp/`、`data/compression/`、`data/ai/tools/AcpTools.kt` |
| 插件系统 | `app/src/main/java/me/rerere/rikkahub/plugin/`、`plugin-api/src/main/kotlin/me/rerere/rikkahub/plugin/api/PluginApi.kt`、`app/src/main/assets/skills/rikkahub-plugin/` |
| 执行环境工具 | `data/ai/tools/EnvTools.kt` |
| UI 页面与组件 | `ui/pages/`、`ui/components/`、`ui/components/message/FileCard.kt` |
| 更新检查 | `utils/UpdateChecker.kt`（读 GitHub Releases latest）、`ui/components/ui/UpdateCard.kt`、`ui/pages/chat/ChatVM.kt` 的 `updateState` |

生成流程概览：`ChatService` 调用 `GenerationHandler.generateText(maxSteps = assistant.totalStepsLimit)`，逐 step 执行 ACP 压缩、上下文限长、provider 流式生成与工具调用；生成后经过退化检测与持久化。插件在启动时由 `PluginManager` 扫描加载，启用后按助手 `enabledPlugins` 提供 `plugin__<id>__<tool>` 工具、提示词、事件、transformer 与 UI。

## Build, Test, and Development

CI 定义在 `.github/workflows/build.yml`：

- 推送 `v*` tag：测试、构建并创建 GitHub Release
- 手动 `workflow_dispatch`：测试、构建并上传 artifact，不发 Release

若当前开发环境没有 JDK / Android SDK，直接走 GitHub Actions 构建，不要假设能本地编译。

本地环境要求：JDK 21、Android SDK（`compileSdk 37`、`minSdk 26`）；构建 web-ui 需要 Node 22 + pnpm 11。

```bash
./gradlew assembleDebug
./gradlew assembleRelease -x :web:buildWebUi
./gradlew test
./gradlew lint
```

## Module Structure

- **app**：主应用，UI、数据层、生成循环、工具、插件运行时
- **ai**：AI SDK 抽象与 Provider 适配（OpenAI / Anthropic / Google 等）
- **acp**：ACP 上下文压缩协议（纯 Kotlin/JVM，可单测）
- **plugin-api**：Kotlin/dex 插件的编译期 API
- **samples/dex-plugin**：`sample-dex-plugin` 模块，dex 插件示例
- **samples/plugins**：JS 插件示例
- **common**：通用工具与扩展
- **document**：PDF / DOCX / PPTX / EPUB 解析
- **highlight**：代码高亮
- **material3**：Material 颜色与主题扩展
- **search**：多搜索后端 SDK
- **speech**：ASR / TTS
- **web / web-ui**：内置 Ktor 服务端与 React 前端
- **workspace**：工作区沙盒文件系统与 shell
- **trace-cli / locale-tui / tools**：辅助工具

## Concepts

- **Assistant**：助手配置，包含提示词、模型参数、工具开关、记忆设置、正则与提示词注入绑定
- **Conversation / MessageNode**：会话与分支树；节点保存候选消息与选中索引
- **UIMessage**：平台无关消息，由 Text / Reasoning / Tool / Image / Document / Video / Audio 等 part 组成
- **Message Transformer**：发送前与生成后的消息处理管线
- **Skill / Memory**：技能目录 + `SKILL.md`；两层记忆（`MEMORY.md`、daily、scratchpad）
- **Plugin**：JS（QuickJS）或 Kotlin/dex 插件，提供工具、提示词、事件、定时器、网络、存储、transformer、UI 页面等能力
- **GenerationHandler**：一轮生成的主循环，负责步数限制、工具执行、上下文压缩、护栏与进度提醒
- **Tools**：`file_*`、`execute_*`、`codemode`、`env_*`、`search_*`、`workspace_*`、`plugin__*` 等工具

## Conventions

- Kotlin official style；JVM 单测使用 JUnit4（`org.junit.Test` / `org.junit.Assert`）
- `minSdk 26`：使用高版本 API 前确认运行时兼容性
- 注释只描述当前行为与约束，不写历史或设想
- i18n 字符串放 `app/src/main/res/values*/strings.xml`；页面级 key 使用页面前缀（如 `setting_page_`）
- 提交信息格式：`英文标签: 中文描述`，不写 scope
- 发版：更新 `app/build.gradle.kts` 的 `versionCode` / `versionName`，提交后打 `vX.Y.Z` tag 并推送；CI 构建并发布 GitHub Release，客户端 `UpdateChecker` 自动检查最新 Release
- 修改插件系统时同步更新 `app/src/main/assets/skills/rikkahub-plugin/` 文档与示例
