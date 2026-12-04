# TEMPLATE — 可复制骨架

占位符用 `<尖括号>` 标出，抄完替换。删掉不适用的块，别留空壳。
（下面骨架用四反引号包，里面的三反引号不会被截断。）

## 1. SKILL.md 骨架

````markdown
---
name: <小写英文-连字符>
description: <这个技能做什么>。当用户说「<触发词1>」「<触发词2>」「<触发词3>」时用它。
---

# <name> — <一句话定位>

一句话：**<这个技能的核心动作>**。<关键理由：为什么必须这么做>。

本页是流程。机制与坑在 [REFERENCE.md](REFERENCE.md)，骨架在 [TEMPLATE.md](TEMPLATE.md)。

## 步骤

### 1. <第一个动作>

<怎么做，给一条能直接跑的命令>

```sh
su -c 'sh -s' <<'CMD_EOF'
<命令>
CMD_EOF
```

**完成判据**：<可检验的信号——输出里的标志 / 换个视角能读到 / diff 无输出>

### 2. <第二个动作>

**完成判据**：<...>

## 规则

1. <硬边界，一条一行；配正面目标，不只写禁令>
2. <...>

## 按需读

- [REFERENCE.md](REFERENCE.md) — <里面装什么事实>
- [TEMPLATE.md](TEMPLATE.md) — <里面装什么模板>
````

## 2. 附属文件骨架

````markdown
# REFERENCE — <主题>

`SKILL.md` 的参照卷。<什么时候该翻它>。

## <机制 / 事实>

| 项 | 值 |
|---|---|
| <键> | <值> |

## <命令 / 模板>

```sh
<能直接跑的>
```
````

## 3. 目录布局

```
skills/<技能名>/
├── SKILL.md        必需，唯一入口（目标 < 150 行）
├── REFERENCE.md    机制、事实、坑
├── TEMPLATE.md     骨架
├── scripts/        可执行资产（可选）
└── legacy/         归档（可选）
```

## 4. 注入与自检（写完就贴这段）

```sh
su -c 'sh -s' <<'CMD_EOF'
E=/storage/emulated/0/Android/data/me.rerere.rikkahub/files/skills
ls -la "$E/<技能名>/"; head -4 "$E/<技能名>/SKILL.md"
CMD_EOF
```

再 `use_skill(name='<技能名>')` 与 `use_skill(name='<技能名>', file_path='REFERENCE.md')` 各读一次自校验，最后按 [REFERENCE.md](REFERENCE.md) 的验收清单过一遍。
