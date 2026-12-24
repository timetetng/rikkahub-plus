# REFERENCE — rikkahub 技能机制与写作规范

`SKILL.md` 的参照卷。写技能、改技能、排错时查这里。

## rikkahub 加载器机制

实测环境：rikkahub **2.4.6**（versionCode 173）。结论来自 `SkillManager.kt` / `SkillsTools.kt` / `SkillPaths.kt` 源码 + 本机实验，master 分支与 2.4.6 行为不同时以本机实测为准。

| 项 | 事实 |
|---|---|
| 扫描目录 | `/storage/emulated/0/Android/data/me.rerere.rikkahub/files/skills/`（应用**外部** files 目录） |
| 版本差异 | 加载源**随版本而变**：2.4.6 读**外部副本**（实测）；master 源码读内部 `filesDir`。换设备或换版本，先按下面的「确认加载源」跑一次再动手写 |
| 被认出的条件 | 一级子目录 + 目录里有 `SKILL.md` + frontmatter 的 `name` 与 `description` 都非空 |
| frontmatter 字段 | 只解析 `name`、`description`、`compatibility` |
| 可用性 | 发现 ≠ 可用。`use_skill` 只认**该助手 `enabledSkills` 里勾过的**名字；没勾会报 `Skill 'X' is not available` |
| 启用开关 | **只有用户在 UI 点**（设置 → 扩展 / 技能）。AI 改不了、也不该去改：`enabledSkills` 在 `settings.preferences_pb`（protobuf），手改会毁掉整个设置 |
| 默认读取 | `use_skill(name)` = SKILL.md 正文，**frontmatter 被剥掉**（`extractBody`） |
| 读附属文件 | `use_skill(name, file_path='REFERENCE.md')`；解析器 canonical 校验，必须落在技能目录内且文件存在 |
| 缓存 | 无。目录每次现扫、文件每次现读，**改磁盘立刻生效**（不用重启 app、不用新开会话） |
| 数据库 | 没有 skills 表，技能纯文件系统 |
| 私有副本 | `/data/user/0/me.rerere.rikkahub/files/skills/` 只是备份，**改它不生效** |

## 自校验能到什么程度

写完之后「验证过没有」分三层，别把某一层说成另一层：

| 层 | 能验什么 | 我能不能做 |
|---|---|---|
| 磁盘层 | 文件存在、frontmatter 合法、两份副本一致 | 能，写完立刻 |
| 扫描层 | rikkahub 认出了这个技能（出现在扩展列表里） | 间接——frontmatter 合规即会被扫到；UI 里看得见 |
| 可用层 | `use_skill` 真的返回内容 | **改已启用技能：能。新建技能：不能**，要先等用户在 UI 勾选 |

实测对照（2026-09-12，同一个技能 `make-a-skill`，前后两轮）：

- 未勾选时：`use_skill('make-a-skill')` → `'make-a-skill' not available`
- 用户在 UI 勾选后：同一调用 → 正常返回 SKILL.md 正文

两轮之间我只做了只读检查，没碰 `settings.preferences_pb`——差别全部来自那次点击。

## 目录布局

```
skills/
└── <技能名>/                 ← 目录名 = frontmatter 的 name
    ├── SKILL.md             ← 必需，唯一入口
    ├── REFERENCE.md         ← 参照卷（事实、机制、规范）
    ├── TEMPLATE.md          ← 骨架 / 模板
    ├── scripts/             ← 可执行资产（可选）
    └── legacy/              ← 归档（可选）
```

一个技能一个目录；`SKILL.md` 之外的文件随便放，但**必须被 SKILL.md 的链接点名**才知道它存在。

## 什么值得做成技能

值得：会重复跑的流程（部署、排错、体检）、跨会话会忘的约定与坑、需要固定顺序的多步操作。
不值得：一次性任务、三句话说完的事、模型默认就做对的事（那叫 no-op，见下）。

## 自检与同步命令

```sh
# 1) 列出被识别的技能（目录名 + frontmatter 头三行）
su -c 'sh -s' <<'CMD_EOF'
E=/storage/emulated/0/Android/data/me.rerere.rikkahub/files/skills
for d in "$E"/*/; do printf '%-22s ' "$(basename "$d")"; head -3 "$d/SKILL.md" 2>/dev/null | tr '\n' ' '; echo; done
CMD_EOF

# 2) 同步「加载源」→ 另一份副本，属主按包名动态取（别硬编码 uid）
su -c 'sh -s' <<'CMD_EOF'
PKG=me.rerere.rikkahub
E=/storage/emulated/0/Android/data/$PKG/files/skills
D=/data/user/0/$PKG/files/skills
APP=$(stat -c %u "/data/user/0/$PKG")
cp -a "$E"/. "$D"/
chown -R "$APP:$APP" "$D"
find "$D" -type d -exec chmod 700 {} \;
find "$D" -type f -exec chmod 600 {} \;
find "$D" -name '*.sh' -exec chmod 755 {} \;
diff -rq "$D" "$E" && echo 一致
CMD_EOF
```

`su -c 'sh -s'` + heredoc 在 Magisk / KernelSU 上都实测可用；本机 su 不认的话，改成写脚本再 `su -c 'sh /路径/x.sh'`。

**确认加载源**（只在换设备或换版本时需要）：往两边同一个技能目录里各写一个内容不同的探针文件（`printf 'EXTERNAL\n' > $E/_probe.txt`、`printf 'INTERNAL\n' > $D/_probe.txt`），`use_skill(name='<该技能名>', file_path='_probe.txt')` 看返回哪份，测完把两个探针删掉。

新建技能目录时，属主和权限**照抄同级邻居**（`stat -c '%u:%g %a' <邻居目录>`），不同设备上 app 的 uid 不同。

## 写作规范清单

来自 mattpocock/skills 的 `writing-for-agents` + `SKILL-MECHANICS`，加上本次实践的补充。每条给一个**判断标准**，能当场判自己有没有犯。

| # | 原则 | 判断标准 |
|---|---|---|
| 1 | description 是触发器，也是最贵的常驻开销 | 每个词都能对应一个分支？同义词合并了吗？ |
| 2 | 前置触发词 | description 头几个词就是用户会说的词吗？ |
| 3 | 两种负载：context load（每轮烧 token）/ cognitive load（人记不记得） | 这份材料配得上它的常驻成本吗？ |
| 4 | 渐进披露 | 删掉某段，**只有**部分分支会缺料 → 下沉成附属文件 |
| 5 | 步骤要有可检验的完成判据 | 能一句话说出「做完了没有」吗？ |
| 6 | 判据要有要求（逼出 legwork） | 「逐个模型都交代了」比「给个改动列表」更逼人干活 |
| 7 | 正面表述 | 说目标行为，不说禁令。禁令只在拦不住的硬边界上用，且配正面目标 |
| 8 | 领先词 | 用模型预训练里已有的紧凑概念当锚，反复用同一个 token，不重复整句 |
| 9 | 单点事实 | 同一个含义只在一处出现（重复会同时抬高维护成本和它的分量） |
| 10 | 别复述环境 | `--help` / 配置文件 / 目录布局能查到的，不抄；只记「看了才知道」的约定、动机、坑 |
| 11 | 查 no-op | 模型默认就做对的句子，**整句删掉**，别只删几个词 |
| 12 | 砍沉积 | 过期事实比缺事实更坏；技能是活的，定期核 |
| 13 | 篇幅 | SKILL.md 目标 < 150 行 / < 8KB；超了就说明该下沉了 |

## 验收清单

落盘前逐条过：

- [ ] frontmatter 的 `name` = 目录名，`description` 非空且一分支一词
- [ ] SKILL.md 每一段都是「每个分支都要用的」
- [ ] 每个步骤都有可检验的完成判据
- [ ] 附属文件都在技能目录内，且都被 SKILL.md 的相对链接点名
- [ ] `use_skill(name)` 返回新内容；每个附属文件用 `file_path` 都读得到
- [ ] 外部与私有副本 `diff -rq` 一致
- [ ] 报告里说明了「要不要用户去助手设置勾选启用」
