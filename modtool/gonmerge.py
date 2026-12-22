# -*- coding: utf-8 -*-
"""把 Mewgenics 的 .gon.merge / .gon.patch / .csv.append 片段真正合进目标文件。

游戏引擎并不认识 `field.merge { }` / `field.append { }` 这类后缀（so 里搜不到，
原始 210 个 gon 文件里也一次没用过），它们是 mod 安装器的指令。所以必须在
安装侧把片段展开成合法 gon，游戏才会认。

合并规则（按片段实际用法归纳）：
  Name { ... }            -> 合进同名块；块不存在则追加到父块末尾
  Name.field { ... }      -> 同上，逐层定位
  field value             -> 覆盖（原为块则整个块替换成这行）
  field.merge { ... }     -> 与 field { ... } 相同，只是后缀要吃掉
  field.append { ... }    -> 目标存在则追加进数组/块，不存在则建成块
"""
import re

_ID = re.compile(r"[A-Za-z0-9_./\-]+")


class Tok(object):
    __slots__ = ("k", "v", "s", "e")

    def __init__(self, k, v, s, e):
        self.k, self.v, self.s, self.e = k, v, s, e


class Node(object):
    __slots__ = ("kind", "key", "start", "end", "body_start", "body_end", "children", "value")

    def __init__(self, kind, key, start, end):
        self.kind = kind
        self.key = key
        self.start = start
        self.end = end
        self.body_start = 0
        self.body_end = 0
        self.children = []
        self.value = ""


def lex(text):
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c in " \t\r\n":
            i += 1
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            # 块注释里可能有被注释掉的整段配置（花括号、块名都有），
            # 不跳过的话括号层数会算错，同名块就找不到了
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if c in "{}[]":
            out.append(Tok(c, c, i, i + 1))
            i += 1
            continue
        if c == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                j += 1
            out.append(Tok("str", text[i:j], i, j))
            i = j
            continue
        m = _ID.match(text, i)
        if m:
            out.append(Tok("id", m.group(0), m.start(), m.end()))
            i = m.end()
            continue
        out.append(Tok("ch", c, i, i + 1))
        i += 1
    return out


def _match(toks, i, open_k, close_k):
    depth = 0
    j = i
    while j < len(toks):
        if toks[j].k == open_k:
            depth += 1
        elif toks[j].k == close_k:
            depth -= 1
            if depth == 0:
                return j
        j += 1
    return len(toks) - 1


def parse(toks, text, i=0):
    items = []
    n = len(toks)
    while i < n:
        t = toks[i]
        if t.k in "}]":
            break
        if t.k not in ("id", "str"):
            i += 1
            continue
        key = t.v
        i += 1
        if i < n and toks[i].k == "{":
            j = _match(toks, i, "{", "}")
            node = Node("block", key, t.s, toks[j].e)
            node.body_start = toks[i].e
            node.body_end = toks[j].s
            node.children = parse(toks, text, i + 1)
            items.append(node)
            i = j + 1
        elif i < n and toks[i].k == "[":
            j = _match(toks, i, "[", "]")
            node = Node("field", key, t.s, toks[j].e)
            node.value = text[t.e:toks[j].e].strip()
            items.append(node)
            i = j + 1
        else:
            if i < n and toks[i].k not in "{}[]":
                node = Node("field", key, t.s, toks[i].e)
                node.value = toks[i].v
                items.append(node)
                i += 1
            else:
                node = Node("field", key, t.s, t.e)
                node.value = ""
                items.append(node)
    return items


def find_block(items, name):
    for it in items:
        if it.kind == "block" and it.key == name:
            return it
    return None


def find_field(items, name):
    for it in items:
        if it.kind == "field" and it.key == name:
            return it
    return None


def _indent_of(text, pos):
    ls = text.rfind("\n", 0, pos) + 1
    k = ls
    while k < len(text) and text[k] in " \t":
        k += 1
    return text[ls:k]


def _strip_suffix(key):
    """`field.merge` / `field.append` / `field.overwrite` -> (字段名, 模式)。"""
    for suf, mode in ((".overwrite", "overwrite"), (".merge", "merge"), (".append", "append")):
        if key.endswith(suf):
            return key[: -len(suf)], mode
    return key, "merge"


def _render(node, text, indent):
    """把 patch 里的一个节点按给定缩进渲染成文本（去掉 .merge/.append/.overwrite 后缀）。"""
    key, _mode = _strip_suffix(node.key)
    if node.kind == "field":
        return "%s%s %s" % (indent, key, node.value)
    inner = _render_children(node.children, text, indent + "    ")
    return "%s%s {\n%s\n%s}" % (indent, key, inner, indent)


def _render_children(items, text, indent):
    out = []
    for it in items:
        out.append(_render(it, text, indent))
    return "\n".join(out)


def comment_text(text):
    """取出所有注释内容（`//` 与 `/* */`）。"""
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i)
            j = n if j < 0 else j
            out.append(text[i:j])
            i = j
        elif c == "/" and i + 1 < n and text[i + 1] == "*":
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            out.append(text[i:j])
            i = j
        elif c == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                j += 1
            i = j
        else:
            i += 1
    return "\n".join(out)


def _mentioned(cmt, name):
    return re.search(r"(?<![\w])" + re.escape(name) + r"(?![\w])", cmt) is not None


def merge_text(base, patches, dropped=None):
    """把一个或多个片段合进 base 文本，返回新的 gon 文本。

    `dropped` 传入列表时，被丢弃的补丁块名会追加进去（调试用）。
    """
    toks = lex(base)
    root = parse(toks, base)
    cmt = comment_text(base)
    edits = []  # (start, end, text) 按插入点升序

    def close_indent(body_end):
        k = base.rfind("\n", 0, body_end) + 1
        j = k
        while j < body_end and base[j] in " \t":
            j += 1
        return base[k:j] if j == body_end else ""

    def walk(base_items, patch_items, body_end, indent):
        for p in patch_items:
            if p.kind == "block":
                key, mode = _strip_suffix(p.key)
                b = find_block(base_items, key)
                if b is not None and mode == "overwrite":
                    edits.append((b.start, b.end, _render(p, base, _indent_of(base, b.start))))
                    continue
                if b is not None:
                    if mode == "append":
                        inner = _render_children(p.children, base, indent + "    ")
                        edits.append((b.body_end, b.body_end,
                                      "\n" + inner + "\n" + close_indent(b.body_end)))
                    else:
                        walk(b.children, p.children, b.body_end, indent + "    ")
                else:
                    # 目标块在文件里不存在。如果这个名字只出现在注释里（物品/疾病被
                    # 官方注释掉了，比如 trinkets.gon 的 Rosary、Checkers），补丁就是
                    # 冲着「游戏里没有的东西」来的 —— 新建一个只有一两个字段的残缺块
                    # 会让游戏建表时读到缺 name/kind 的对象，启动即崩。直接丢掉。
                    if _mentioned(cmt, key):
                        if dropped is not None:
                            dropped.append(key)
                        continue
                    edits.append((body_end, body_end,
                                  "\n" + _render(p, base, indent) + "\n"
                                  + close_indent(body_end)))
            else:
                # 字段：`field.append` 走整段替换即可（数组追加在 gon 里就是整行替换），
                # `field.overwrite []` 是「把这个数组清空」，同样是整行替换 ——
                # 不认 .overwrite 会把它当成新字段写进文件，游戏读到 `birth_defects.overwrite` 就废了
                key, _mode = _strip_suffix(p.key)
                f = find_field(base_items, key)
                b = find_block(base_items, key)
                if f is not None:
                    edits.append((f.start, f.end, "%s %s" % (key, p.value)))
                elif b is not None:
                    edits.append((b.start, b.end, "%s %s" % (key, p.value)))
                else:
                    edits.append((body_end, body_end,
                                  "\n%s%s %s\n%s" % (indent, key, p.value,
                                                    close_indent(body_end))))

    for patch in patches:
        ptoks = lex(patch)
        proot = parse(ptoks, patch)
        walk(root, proot, len(base), "")

    if not edits:
        return base
    # 同一位置多个插入要保序；从后往前应用
    edits.sort(key=lambda e: (e[0], e[1] != e[0]))
    out = base
    for s, e, txt in reversed(edits):
        out = out[:s] + txt + out[e:]
    return out


def apply_patch(base, patch):
    """片段里如果直接是整文件（没有任何 .merge/.append 且顶层块数量对得上），原样返回。"""
    return merge_text(base, [patch])


def merge_blocks(base, repl, dropped=None):
    """整文件替换型 mod：按顶层块做**字段级**合并。

    这类 mod 往往是照旧版游戏做的整文件，直接整块盖会丢掉新版才有的字段
    （比如 Hypersomnia 的 `StatusOnBattleStart { Sleep 1 }` 被旧版的 `Sleep 1`
    顶掉，疾病表现就变了）。所以：同名块只覆盖 mod 明确写到的字段，其余字段
    和块一律保留；mod 里有而 base 里没有的块原样追加。
    """
    broot = parse(lex(base), base)
    rroot = parse(lex(repl), repl)
    bnames = set(it.key for it in broot if it.kind == "block")
    patches = []
    extra = []
    for r in rroot:
        if r.kind == "block" and r.key not in bnames:
            extra.append(repl[r.start:r.end])
        else:
            patches.append(repl[r.start:r.end])
    out = merge_text(base, patches, dropped) if patches else base
    if extra:
        out = out.rstrip() + "\n\n" + "\n\n".join(extra) + "\n"
    return out


def diff_patch(base, repl):
    """把「整文件 mod」压成一份只含真实差异的补丁文本。

    整文件型 mod（家具效果、职业项圈、猫屎）是作者照某一版游戏导出的完整文件，
    直接按字段合并会把**它没改过的字段也写回旧值** —— 从而把别的 mod（以及官方
    新版）在同一文件里的改动整体抹掉。实测：「更好的家具」开的 `Appeal 4` 有 55 处，
    再开「猫屎是好东西」后只剩 10 处，等于把家具 mod 冲掉一大半。

    所以先拿它和 base 逐字段比对，只把值真正不同的字段 / 新出现的块拿出来当补丁，
    mod 没动过的东西一律不碰。

    删字段/删块表达不了（合并只能覆盖），这类差异跳过并在注释里注明。
    """
    broot = parse(lex(base), base)
    rroot = parse(lex(repl), repl)
    out = []

    def walk(bs, rs, out, indent):
        for r in rs:
            if r.kind == "block":
                b = find_block(bs, r.key)
                if b is None:
                    out.append(_render(r, repl, indent))
                    continue
                sub = []
                walk(b.children, r.children, sub, indent + "    ")
                if sub:
                    out.append("%s%s {\n%s\n%s}" % (indent, r.key, "\n".join(sub), indent))
            else:
                f = find_field(bs, r.key)
                if f is None or f.value.strip() != r.value.strip():
                    out.append("%s%s %s" % (indent, r.key, r.value))

    walk(broot, rroot, out, "")
    return "\n".join(out)


def merge_minimal(cur, base, repl, dropped=None):
    """整文件型 mod：只应用「它相对**原版**真正改过的字段」。

    差异必须拿**原版**来算，不能拿「当前合并结果」算：否则别的 mod 刚把某个
    数值翻倍，这份旧快照和它对不上，就会被当成「它要改成旧值」而写回去 ——
    正是「更好的家具 + 猫屎」互相冲掉的原因。
    """
    patch = diff_patch(base, repl)
    if not patch.strip():
        return cur
    return merge_text(cur, [patch], dropped)


def replace_block(base, repl, names):
    """只把 repl 里指定的顶层块整块替换进 base，其余内容一个字节都不动。

    适合「旧版 mod 只想改一个对象，但整文件还顺手回退了新版改动」的情况。
    """
    broot = parse(lex(base), base)
    rroot = parse(lex(repl), repl)
    ridx = {}
    for it in rroot:
        if it.kind == "block":
            ridx.setdefault(it.key, it)
    edits = []
    for it in broot:
        if it.kind == "block" and it.key in names and it.key in ridx:
            r = ridx[it.key]
            edits.append((it.start, it.end, repl[r.start:r.end]))
    out = base
    for s, e, t in sorted(edits, reverse=True):
        out = out[:s] + t + out[e:]
    return out


def clamp_favor(text, limit, skip=("steven_milliontrashed",)):
    """把 `favor N`（N > limit）统一降到 limit。

    只改真实块里的字段：注释掉的内容不动；`skip` 里点名的块保持原样
    （Steven 的「一百万垃圾」是彩蛋，降到 5 就没梗了）。
    """
    root = parse(lex(text), text)
    edits = []

    def walk(items, parents):
        for it in items:
            if it.kind == "block":
                walk(it.children, parents + (it.key,))
            elif it.key == "favor" and it.value.isdigit():
                if any(p in skip for p in parents):
                    continue
                if int(it.value) > limit:
                    edits.append((it.start, it.end, "favor %d" % limit))

    walk(root, ())
    out = text
    for s, e, t in sorted(edits, reverse=True):
        out = out[:s] + t + out[e:]
    return out


def halve_favor(text, skip=("steven_milliontrashed",)):
    """把 `favor N` 一律折半（向上取整：5→3、15→8、25→13）。

    这是「减少猫咪捐献」的另一档：原 mod（FOMOD）里有 1 / 5 / 减半三档，
    减半档就是 ceil(N/2)，1 仍然是 1。同样跳过 `skip` 里的彩蛋块。
    """
    root = parse(lex(text), text)
    edits = []

    def walk(items, parents):
        for it in items:
            if it.kind == "block":
                walk(it.children, parents + (it.key,))
            elif it.key == "favor" and it.value.isdigit():
                if any(p in skip for p in parents):
                    continue
                n = int(it.value)
                half = (n + 1) // 2
                if half < n:
                    edits.append((it.start, it.end, "favor %d" % half))

    walk(root, ())
    out = text
    for s, e, t in sorted(edits, reverse=True):
        out = out[:s] + t + out[e:]
    return out


def strip_fields(text, patch_text, fields, blocks=()):
    """「删字段」型 mod（例如 Unlimited Weapons：把 weapons.gon 里每件武器的
    `durability` 整行删掉）。

    其他合并方式只能**覆盖**已有字段，删不掉；这里按「mod 文件里出现过的顶层块」
    逐个删指定字段 / 子块，改动范围严格等于 mod 自己动过的对象，不会波及其它条目。

    同时去掉整行（含行首缩进和行尾换行），避免留下空行里的孤立缩进。
    """
    broot = parse(lex(text), text)
    pnames = set(it.key for it in parse(lex(patch_text), patch_text) if it.kind == "block")
    edits = []

    def line_span(node):
        s, e = node.start, node.end
        ls = text.rfind("\n", 0, s) + 1
        if text[ls:s].strip() == "":
            s = ls
        while e < len(text) and text[e] in " \t\r":
            e += 1
        if e < len(text) and text[e] == "\n":
            e += 1
        return s, e

    def walk(items, top):
        for it in items:
            if it.kind == "block" and top and it.key in pnames:
                _collect(it)

    def _collect(node):
        # 递归到底：`PassiveWhileHasDurability` 在有的武器上是挂在 passives { } 里的（深度 2）
        for ch in node.children:
            if ch.kind == "field" and ch.key in fields:
                edits.append(line_span(ch))
            elif ch.kind == "block":
                if ch.key in blocks:
                    edits.append(line_span(ch))
                else:
                    _collect(ch)

    walk(broot, True)
    out = text
    for s, e in sorted(edits, reverse=True):
        out = out[:s] + out[e:]
    return out


def set_number(text, key, value, only=None):
    """把所有 `key <数字>` 字段改成 value（可只改等于 only 的那些）。

    用于「某个数值整体调大」的 mod（例如 BiggerWallet 的
    `wallet_size 99` -> `wallet_size 999`），不依赖块的层级。
    """
    root = parse(lex(text), text)
    edits = []

    def walk(items):
        for it in items:
            if it.kind == "block":
                walk(it.children)
            elif it.kind == "field" and it.key == key:
                v = it.value.strip()
                if only is not None and v != str(only):
                    continue
                if v == str(value):
                    continue
                edits.append((it.start, it.end, "%s %s" % (key, value)))

    walk(root)
    out = text
    for s, e, t in sorted(edits, reverse=True):
        out = out[:s] + t + out[e:]
    return out


def top_names(text):
    return [it.key for it in parse(lex(text), text) if it.kind == "block"]


def dup_names(text):
    seen, dup = set(), []
    for k in top_names(text):
        if k in seen:
            dup.append(k)
        seen.add(k)
    return dup


def sanity(text):
    """粗检括号配对，防止合并出语法错误。"""
    toks = lex(text)
    depth = 0
    for t in toks:
        if t.k == "{":
            depth += 1
        elif t.k == "}":
            depth -= 1
            if depth < 0:
                return False
    return depth == 0
