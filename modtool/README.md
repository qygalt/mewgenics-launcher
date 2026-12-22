# Mewgenics 安卓版 · mod 打包工具

## 为什么能装 mod

游戏的资源全部打包在游戏目录的 `resources.gpak` 里，格式极简、**不压缩**：

```
int32  count              条目数
repeat count:
    int16  path_len       路径长度
    bytes  path           UTF-8 路径，正斜杠
    int32  file_len       数据长度
bytes  data[count]        数据按上面的顺序首尾相接
```

所以 mod 就是"替换/新增 gpak 里的文件"。启动器只检查 `Mewgenics.exe` 和 `resources.gpak`
是否存在，**不校验大小和哈希**，换掉不会被拦。

## 能装什么，不能装什么

| 类型 | 能不能 | 说明 |
|---|---|---|
| 数据 mod（数值 / 道具 / 职业 / 关卡 / 文本） | ✅ | 就是 `data/*.gon` 这类文件，覆盖即可 |
| 贴图、音效替换 | ✅ | `textures/` `audio/` 下的文件直接替换 |
| 用 `.merge` / `.append` / `.patch` 的 mod | ✅ | 这些后缀是**游戏自己**在加载时合并的，原样放进去就行 |
| 中文 / 其他语言文本 | ✅ | `data/catnames_*_zh-cn.txt` 这类就是纯文本 |
| 带 DLL 的 mod（chainloader） | ❌ | 安卓版跑的是 x86-64 翻译层，不加载 Windows DLL |
| Steam 创意工坊订阅 | ❌ | 这是预装的破解版，没有 Steam 客户端 |

## 用法

```bash
# 看包结构 / 搜文件
python modtool.py info resources.gpak
python modtool.py info resources.gpak --grep items

# 解包（做 mod 时用；--only 只解某个目录）
python modtool.py unpack resources.gpak ./src --only data

# 把 mod 覆盖进去，产出新的 gpak
python modtool.py apply resources.gpak --mods mods/某mod mods/另一个mod -o modded.gpak

# 先看看会改哪些文件，不写盘
python modtool.py apply resources.gpak --mods mods/某mod -o modded.gpak --dry-run
```

mod 目录结构和 Mewtator 一致，`description.json`、`preview.png` 不会被打进包：

```
mods/某mod/
├── description.json
├── preview.png
└── data/
    ├── items.gon          ← 整文件替换
    └── items.gon.merge    ← 交给游戏合并
```

## 装到手机

把生成的 `modded.gpak` 改名成 `resources.gpak`，覆盖到：

```
/Android/data/ch.plum.mewgenics/files/game/resources.gpak
```

用数据线（MTP）直接覆盖最快。**改之前先备份原文件**，原包就在 `Mewgenics.rar` 里。

## 注意

- gpak 是整包重写，改一次就要拷一次 4.8GB，别频繁改。
- mod 是针对某个游戏版本做的，版本不一致可能崩；崩了就把备份的 gpak 覆盖回去。
- 卸载 App 会删掉 `Android/data/...` 里的全部数据，mod 也会一起没。
