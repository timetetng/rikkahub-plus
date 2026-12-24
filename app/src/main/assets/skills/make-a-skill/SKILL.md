---
name: make-a-skill
description: 给 rikkahub 造或改技能。当用户说「做个技能」「把这套流程固化成 skill」「写个以后能复用的 skill」「更新一下技能」「把 X 记进技能」时用它。产出标准结构的 SKILL.md + 附属文件，直接注入 rikkahub，不用再导 zip。
---

# make-a-skill — 造技能

一句话：技能是**给 agent 看的操作文档**，不是给人看的教程。造技能 = 把一套已经跑通的流程压成「步骤 + 参照」，让下一个只看文档的我会照做。

本页是流程。写作规范清单在 [REFERENCE.md](REFERENCE.md)，能直接抄的骨架在 [TEMPLATE.md](TEMPLATE.md)。

> ⚠️ **改哪份文件**（2026-11-10 实测）：真正被 `use_skill` 读的是 `/storage/emulated/0/Android/data/me.rerere.rikkahub/files/skills/`，`/data/user/0/me.rerere.rikkahub/files/skills/` 是影子副本（内容同源，改了不生效）。改完 live 那份，再 `cp -f` 同步到影子，不然两边越飘越远。

## 步骤

### 1. 定分支与触发词（先写 description）

列出这个技能要覆盖的 **2-4 个分支**（同一个技能里，不同处境走不同路），一个分支一个触发词。

**完成判据**：description 里每个词都能对应到某个分支；没有两个词在说同一个分支。

### 2. 分家：步骤 vs 参照

SKILL.md 只留「**每个分支都要用**的」；只有某些分支才查的事实、表格、陷阱，下沉成附属文件，在 SKILL.md 里用相对链接点名。

**完成判据**：SKILL.md 里找不到「只对某些情况才相关」的段落，那类段落都在附属文件里。

### 3. 写步骤，每步带完成判据

判据要**可检验**：命令输出里出现哪个信号、文件能不能在另一个视角读到、diff 有没有输出。判据别用「理解到位了」这种话。

**完成判据**：随手挑一步，都能一句话说出「做完了没有」。

### 4. 落盘注入

抄 [TEMPLATE.md](TEMPLATE.md) 的骨架，写到 rikkahub 的技能目录（路径见 [REFERENCE.md](REFERENCE.md)）。

**完成判据**：`ls` 能看到 `SKILL.md`，frontmatter 的 `name` 与目录名一字不差。

### 5. 自校验（按处境分两条路）

**改的是已启用的技能**：`use_skill('<名>')` 加 `use_skill(name='<名>', file_path='X.md')` 读回，和刚写的比对。

**完成判据**：返回的就是刚写的内容（不是旧版），附属文件逐个读得到。

**新建技能**：这一步我做不到。新技能没被勾选，`use_skill` 必然报 `'<名>' not available`，跟文件写没写对无关。自校验只能做到磁盘层：

- 读回文件（`file` 工具或 `root` mode `cat`），核对 frontmatter 的 `name` / `description` 非空、`name` 与目录名一字不差
- 外部与私有副本 `diff -rq` 无输出

**完成判据**：磁盘层三项全过，且报告里写明「**待用户在 UI 勾选启用后才能真正验证可用**」。

### 6. 同步 + 报告

同步到私有副本（命令在 [REFERENCE.md](REFERENCE.md)），`diff -rq` 无输出。然后报告：技能名、路径、文件清单 + 体积、**要不要用户去助手设置里勾选启用**。

**完成判据**：diff 无输出；报告里有文件名和体积，且说明启用状态。

## 规则

1. frontmatter 必须有**非空**的 `name` 和 `description`，否则 rikkahub 直接跳过整个目录。只解析 `name` / `description` / `compatibility` 三个字段，其他字段写了也没人读。
2. 附属文件放技能目录**内**，且必须被 SKILL.md 的 Markdown 相对链接点名。`file_path` 只认这些链接写的路径，解析器做 canonical 校验，`..` 出界会被拒。
3. 技能目录名 = `name`，用小写英文和连字符。
4. `settings.preferences_pb` 不动。启用状态存在 DataStore 的 protobuf 里，手改会毁掉整个设置；让用户在助手的技能列表里勾。
5. 报告里只写**实际跑过**的验证，并注明停在哪一层：已落盘 / 已被扫描 / 可用。新建技能只能停在「已被扫描」，UI 勾选是用户的动作，不替他宣称。

## 按需读

- [REFERENCE.md](REFERENCE.md) — rikkahub 加载器机制（路径、frontmatter、`file_path`、启用开关）、目录布局、自检与同步命令、写作规范清单。
- [TEMPLATE.md](TEMPLATE.md) — 可直接复制的骨架：frontmatter、步骤段、附属文件开头。
