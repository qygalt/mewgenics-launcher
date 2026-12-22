#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把原版 resources.gpak 改造成「可热切换 mod」的布局。

⚠⚠ 这套「重排布局」方案已经废弃（v28 起改用松散文件，资源包不再需要改造）。⚠⚠
    现在只保留为本文件底部的 manifest 生成逻辑与变体烘焙的参考实现；
    它产出的 resources.gpak 是「data 段挪到末尾」的旧布局，
    **不要发给任何人** —— 那个布局正是 v21~v25 闪退的来源。
    启动器现在的做法：只往 gameDir/data/ 写松散文件，资源包一个字节都不动。

原理
----
gpak 的条目是这样存的：

    int32 count
    repeat count: int16 path_len, path, int32 data_len
    data[count]        <- 按条目顺序首尾相接，没有偏移表

所以只要某个条目的长度变了，后面所有字节都得挪位 —— 手机上不可能每次
开关 mod 都搬 4.8 GB。

本脚本做一次性重排，把整个 `data/` 段（227 条，约 18 MB）从数据区中间
挪到**文件末尾**，并把所有 mod 将来会用到的新条目（.merge/.patch/.append）
预先写进条目表（长度 0）。之后：

    [头部 805 KB][audio/levels/swfs/textures/shaders 4.79 GB][data/ 18 MB]

开关 mod 时只需要重写「头部 + 末尾 data 段」不到 19 MB，文件长度变了也
只影响结尾，不用搬任何东西。

输出（均已废弃，勿分发）
----
  modtool/build/resources.gpak     重排后的包（旧方案）
  modtool/build/manifest.json      给启动器用的模组清单（manifest 本身仍在用）
"""
import json
import gonmerge
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

SRC = os.path.join(HERE, '_extract', 'Mewgenics', 'resources.gpak')
OUT_DIR = os.path.join(HERE, 'build')
OUT = os.path.join(OUT_DIR, 'resources.gpak')
MANIFEST = os.path.join(OUT_DIR, 'manifest.json')
ASSETS = os.path.join(ROOT, 'mewgenics-touch-mod', 'patch', 'assets', 'mods')

X = 'mod/_x'

# 合并优先级：数值越小越先应用，后应用的会盖掉先应用的**同一个字段**。
# 整文件型 / 整块覆盖型的 mod 必须排在前面，只改个别字段的 mod 排在后面，
# 否则前者的「旧快照」会把后者的改动整个抹掉（2026-12-07 修的就是这个）：
#   fewer_bad_events 是 `main.overwrite { }` 整块替换 → 先
#   never_fail_loot  改的是战利品选项里的 bad 块 → 中间
#   event_desc_zh    只改 options.*.label    → 最后（否则中文全被冲回英文键）
PRIO_DEFAULT = 0

# ---------------------------------------------------------------- 模组清单
# 互斥组：组内几个模组改的是同一处数据（同一文件同一字段），只能生效一个。
# 启动器把一组渲染成一行「选项」，点哪个就开哪个，其余自动关。
GROUPS = [
    dict(id='reroll', name='升级重掷次数'),
    dict(id='sets', name='套装凑齐件数'),
    dict(id='cats', name='减少猫咪捐献'),
]

# 每个模组：把 root 下 data/** 的文件按相对路径当作 gpak 里的目标。
MODS = [
    dict(
        id='better_furniture', name='更好的家具', author='Tyrantor', version='1.0.0',
        desc='所有家具对 Appealing / Comfort / Health / Mutation / Stimulation 的正面加成翻倍。'
             '神像与负面效果保持不变。',
        root=X + '/Better Furtniture-34-1-0-0-1771208742/Better Furniture', on=True,
    ),
    # ---- 互斥组「减少猫咪捐献」：原 FOMOD 有 1 / 5 / 减半 三档，
    # 这里做成一行三选一的档位按钮。三档都只是把 npc_favor_unlocks.gon 里的
    # favor 数改小，改的是同一处数据，所以必须互斥。
    # id 仍沿用 less_cats —— 老用户存过的开/关状态直接对上「5 只」这一档。
    dict(
        id='less_cats', name='减少猫咪捐献', author='RodWarrior', version='0.0.2',
        desc='降低 NPC 好感解锁所需的捐献数量：原本要 5 / 10 / 15 / 20 只的档位统一降到 5 只，'
             '原本只要 1 只的教学档位保持不变。',
        root=X + '/Less Cats FOMOD (For Vortex)-24-0-0-1-1771964755/Less_Cats/fomod/'
                  'files/conditional_install_files.0/Less_Cats_1', on=True,
        tweak=('favor', 5), group='cats', label='5 只',
    ),
    dict(
        id='less_cats_1', name='减少猫咪捐献（1 只）', author='RodWarrior', version='0.0.2',
        desc='所有需要捐献的档位一律降到 1 只（原版是 5 / 10 / 15 / 20 只）。',
        root=X + '/Less Cats FOMOD (For Vortex)-24-0-0-1-1771964755/Less_Cats/fomod/'
                  'files/conditional_install_files.0/Less_Cats_1', on=False,
        tweak=('favor', 1), group='cats', label='1 只',
    ),
    dict(
        id='less_cats_half', name='减少猫咪捐献（减半）', author='RodWarrior', version='0.0.2',
        desc='捐献需求折半（向上取整）：5→3、10→5、15→8、20→10、50→25、100→50。',
        root=X + '/Less Cats FOMOD (For Vortex)-24-0-0-1-1771964755/Less_Cats/fomod/'
                  'files/conditional_install_files.4/Less_Cats_Half', on=False,
        tweak=('favor', 'half'), group='cats', label='减半',
    ),
    dict(
        id='no_breaking_items', name='物品不损坏', author='zombie042', version='1.0.4',
        desc='冒险归来时物品不再掉耐久（耐久耗尽的照常损坏）。给所有普通物品加上 '
             'degrade_after_adventure false。',
        root=X + '/No Breaking Items.zip-19-1-0-4-1772990870/NoBreakingItems', on=True,
    ),
    # ---- 互斥组：同一组改的是同一处数据，启动器里合成一行、只能选一个
    dict(
        id='reroll', name='升级重掷', author='JohnnyP', version='2',
        desc='每个职业 / 无色池获得 1 次「重新抽取升级选项」的机会。',
        root=X + '/Reroll-31-2-1774830867/Reroll', on=True,
        group='reroll', label='1 次',
    ),
    dict(
        id='rerollx3', name='升级重掷 ×3', author='JohnnyP', version='2',
        desc='每个职业 / 无色池获得 3 次「重新抽取升级选项」的机会。',
        root=X + '/Rerollx3-31-2-1774830968/Reroll', on=False,
        group='reroll', label='×3',
    ),
    dict(
        id='rerollx99', name='升级重掷 ×99', author='JohnnyP', version='2',
        desc='每个职业 / 无色池获得 99 次「重新抽取升级选项」的机会（几乎无限）。',
        root=X + '/Rerollx99-31-2-1774831032/Reroll', on=False,
        group='reroll', label='×99',
    ),
    dict(
        id='set_bonus_preview', name='套装效果预览（中文）', author='星爱丽丝引航使', version='1.0.1',
        desc='悬停套装装备时右侧显示套装名、需要件数、可穿部位与凑齐效果。'
             '覆盖 98 个套装、765 件装备。需要把游戏语言设为简体中文。',
        root=X + '/SetBonusPreview Zh 1.0.1 510 2 2026-09-20T09-02Z PFctFRVO4/SetBonusPreview_zh',
        on=True,
    ),
    dict(
        id='steven_neutered', name='关闭既视感', author='Scincidae', version='1.0.1',
        desc='让 Steven 的「既视感 / Deja Vu」不再产生任何效果。不喜欢被硬塞卡牌的话可以开。',
        root=X + '/Steven Neutered - 1.0.1 - Fixed Missing Files-15-1-0-1-1771097735/StevenNeutered',
        on=True,
        # 这个 mod 是照旧版游戏做的整文件，里面还顺手回退了几处新版改动
        # （Schrodinger 的属性、Hypersomnia 的旧语法等）。只取它的 DejaVu 块。
        blocks=['DejaVu'],
    ),
    dict(
        id='event_desc_zh', name='事件描述中文化', author='官方中文搬运', version='1.0.0',
        desc='给所有随机事件补上简体中文描述与选项文本（127 个事件文件）。',
        root=X + '/EventDesc/Event Descriptions zh-cn Version', on=True,
        prio=20,          # 只改 label：必须最后应用
    ),
    dict(
        id='never_fail_loot', name='Boss 必掉战利品', author='Nexus 社区', version='1.0.0',
        desc='打 Boss 时「搜刮」选项永远会出东西，不会空手。',
        root=X + '/NeverFail/NeverFailBossLooting', on=True,
        prio=-10,
    ),
    dict(
        id='class_collars', name='职业项圈强化', author='andi3714', version='1.0',
        desc='职业项圈（Class Collars）的正向属性翻倍，并移除所有负面效果。',
        root=X + '/ClassCollars-28-1-0-1771184931', on=True,
    ),
    dict(
        id='fewer_bad_events', name='减少坏事件', author='Stitchless', version='1.0.7',
        desc='移除大部分随机事件里的坏结果（bad outcome），探索更顺。',
        root=X + '/FewerBadEvents-26-1-0-7-1779568045', on=True,
        prio=-20,         # 整块覆盖 main{ }：必须最先应用
    ),
    # necro_rework 已移除：数据里有非法字符（BeefyCharmedLeech¨）且引用了基础游戏
    # 不存在的 _Champion 实体，导致安卓移植版启动时初始化卡死（白屏）。
    # 保留在 _x 源目录，随时可恢复调试。
    # ---------------------------------------------------------------- v0.3.36 新增
    dict(
        id='easier_sets', name='套装 2 件生效', author='KattFish', version='1a',
        desc='所有套装的生效件数从 3 件降到 2 件。',
        root=X + '/EasierSets-78-1a-1771644794/EasierSets', on=False,
        group='sets', label='2 件',
    ),
    dict(
        id='super_sets', name='套装 1 件生效', author='KattFish', version='1b',
        desc='只要穿 1 件就触发套装效果（比 2 件还宽松）。',
        root=X + '/SuperSets-23-1b-1771326272/SuperSets', on=False,
        group='sets', label='1 件',
    ),
    dict(
        id='unlimited_weapons', name='武器无限耐久', author='YourMomWasTaken', version='1.0',
        desc='所有武器不再消耗耐久。只删掉每件武器的 durability 字段和依赖耐久的 '
             'PassiveWhileHasDurability 被动，其余字段（稀有度、攻击）一律照原样保留。',
        root=X + '/Unlimited Weapons-248-1-3-1775590826/Unlimited Weapons', on=False,
        # 这个 mod 是「删字段」型：合并只能覆盖、删不掉，单独走 strip
        tweak=('strip', dict(fields=('durability', 'max_durability'),
                             blocks=('PassiveWhileHasDurability',))),
    ),
    dict(
        id='good_poop', name='猫屎是好东西', author='Nexus 社区', version='1.0.0',
        desc='把「猫屎」家具的 Comfort / Health 从 -2 改成 +2。和「更好的家具」可以同时开，'
             '同时开时以这个为准（它更具体）。',
        root=X + '/good poop-32-1-0-0-1771205127', on=False,
    ),
    dict(
        id='no_inbreeding', name='无近亲惩罚', author='OpenAI Codex', version='0.1.0',
        desc='取消近亲繁殖带来的先天缺陷：9 个部位的 700~704 号畸形标记改为 '
             'disabled_birth_defect，并把 birth_defects 池清空。族谱界面照常显示。',
        root=X + '/NoInbreeding', on=False,
    ),
    dict(
        id='bigger_wallet', name='更大的钱包', author='Pseudonym_Tim', version='1.0.0',
        desc='冒险中的金币上限从 99 提到 999。原始 mod 是 DLL 形式（安卓端加载不了），'
             '这里直接改 difficulties.gon 里的 wallet_size，效果相同。'
             'v0.3.58 起默认开启：以前默认关，很多人没找到开关就以为「不生效」。',
        root=X + '/BiggerWallet (Mewgenics 1.1.21239) 306 1.0.0 2026-09-08T04-16Z s3ew3yvEz'
                  '/BiggerWallet',
        on=True,
        # 这个 mod 本身没有 data 文件，直接对着目标文件做数值替换
        target='data/difficulties.gon', tweak=('wallet', (999, 99)),
    ),
    # ---------------------------------------------------------------- v0.3.58 新增
    dict(
        id='wing_clipper', name='剪翅膀（鸟不会跑）', author='Maya', version='1.0.0',
        desc='战斗里会逃跑的鸟，逃走倒计时从 1~3 回合延长到 20 回合，基本等于不跑，'
             '可以从容把它们清掉。只改 bonus_birds.gon 里的 RunInXTurns。',
        root=X + '/Clipper-45-1-1771334668/Clipper', on=True,
    ),
    dict(
        id='candy_shop', name='战斗商店常刷新', author='Nexus 社区', version='1.0.1',
        desc='大 / 中 / 小三种战斗商店的补货周期从 1 级改成 5 级，货架更不容易卖空。',
        root=X + '/candy shop-145-1-0-1-1772970403/Candy shop', on=True,
    ),
    dict(
        id='perfect_genes', name='完美基因', author='sliva', version='1.2',
        desc='把所有负面突变改成正向：减属性的变成加属性，致盲 / 致残一类改成无效果。'
             '只动突变表，不碰近亲惩罚（那个用「无近亲惩罚」单独开关）。',
        root=X + '/Perfect Genes 570 1 2026-11-03T15-00Z LVKuV7auz/perfect genes', on=False,
    ),
    dict(
        id='ability_upgrade_zh', name='技能升级预览（中文）', author='星爱丽丝引航使', version='1.1.0',
        desc='技能 / 被动说明里补上「下一级会变成什么」，悬停随机池类技能时右侧列出池子成员。'
             '覆盖 1125 条说明、55 个随机池。需要把游戏语言设为简体中文。',
        root=X + '/AbilityUpgradeTooltip Zh 1.1.0 509 1.1.0 2026-09-16T11-06Z upESpHMyZ'
                  '/AbilityUpgradeTooltip_zh',
        on=True,
        prio=25,          # 纯说明文本：最后应用，免得被别的 mod 的旧快照冲掉
    ),
    dict(
        id='amosz_classes', name='职业强化（11 职业）', author='AmoszPL', version='1.0',
        desc='给 11 个职业各补一个专属被动 / 技能：屠夫吃食物、牧师朝圣、无项圈虚空之路、'
             '战士发力、猎人、小丑分身、法师三连击、死灵尸体血量、坦克护卫、盗贼背刺、工匠研究。'
             '原本是 11 个独立包，这里合并成一个（同一份 classes.gon 只走一遍合并）。',
        root=X + '/AmoszClassTweaks', on=True,
        # 必须排在 class_collars 之后：那个 mod 是整文件替换 classes.gon，
        # 排在它前面会被旧快照整个抹掉。
        prio=10,
    ),
    # ---------------------------------------------------------------- v0.3.62 新增
    dict(
        id='economy_balance', name='经济护肝（商店降价）', author='皮一下就很凡呀@Bilibili',
        version='1.0.0',
        desc='钱包上限 999；战斗商店消耗品 4/6/8/17、装备 6/8/17/34，升级只花 7 金币；'
             '崔西家商店整体打八折、食物一份 15 个只要 4 金币；水店满瓶 12 / 半瓶 8 / 空瓶 4。'
             '和「更大的钱包」重复的部分结果一样（都是 999），两个都开也没副作用。',
        root=X + '/EconomyBalance', on=True,
        # 排在 candy_shop 之后：那个 mod 用 breakdown.overwrite 整块替换货架配比，
        # 本 mod 只动价格字段，顺序上让它拿最后一份价格表更直观。
        prio=5,
    ),
]


def read_index(path):
    """读 gpak 条目表 -> [(path, size)], header_size"""
    f = open(path, 'rb')
    n = struct.unpack('<i', f.read(4))[0]
    out = []
    for _ in range(n):
        ln = struct.unpack('<h', f.read(2))[0]
        p = f.read(ln).decode('utf-8')
        sz = struct.unpack('<i', f.read(4))[0]
        out.append((p, sz))
    hdr = f.tell()
    f.close()
    return out, hdr


def scan_mod(m):
    """-> [(gpak_path, local_path)]"""
    files = []
    base = os.path.join(ROOT, m['root'])
    if not os.path.isdir(base):
        # 解压目录 _x 可能已经清掉了，assets 里还留着每个 mod 的原始文件副本
        alt = os.path.join(ASSETS, m['id'])
        if not os.path.isdir(alt):
            print('  ! 找不到模组文件，跳过: %s' % m['id'])
            return files
        base = alt
    for dp, _dn, fn in os.walk(base):
        for name in fn:
            if name in ('description.json', 'preview.png', 'info.xml', 'ModuleConfig.xml'):
                continue
            lp = os.path.join(dp, name)
            rel = os.path.relpath(lp, base).replace('\\', '/')
            # 各家打包大小写不统一（Reroll 用的是 Data/），gpak 里一律小写
            if not rel.lower().startswith('data/'):
                continue
            rel = 'data/' + rel[5:]
            files.append((rel, lp))
    files.sort()
    return files


def slug_of(path):
    return ''.join(ch if ch.isalnum() else '_' for ch in path)


def bake_variants(target, pieces, base):
    """为同一个目标文件生成 2^k 份合并结果（k = 影响它的 mod 数）。

    pieces 每项：(mod_id, kind, local_path, blocks/limit)
    """
    k = len(pieces)
    btext = base.decode("utf-8", "replace")
    base_dups = set(gonmerge.dup_names(btext))
    base_names = set(gonmerge.top_names(btext))
    outs = {}
    for mask in range(1 << k):
        picked = [p for i, p in enumerate(pieces) if (mask >> i) & 1]
        if not picked:
            outs[mask] = base
            continue
        res = base.decode("utf-8")
        dropped = []
        for p in picked:
            mid, kind, lp, extra = p
            if kind == "favor":
                # extra = 档位：整数 = 统一压到这个数；'half' = 折半（向上取整）
                if extra == 'half':
                    res = gonmerge.halve_favor(res)
                else:
                    res = gonmerge.clamp_favor(res, int(extra))
                continue
            if kind == "wallet":
                # extra=(新值, 只改等于这个值的)
                res = gonmerge.set_number(res, 'wallet_size', extra[0], extra[1])
                continue
            if kind == "strip":
                # 「删字段」型：用 mod 文件里的顶层块名圈定范围，只删指定字段/子块
                with open(lp, encoding="utf-8", errors="replace") as fh:
                    ref = fh.read()
                res = gonmerge.strip_fields(res, ref, extra["fields"], extra["blocks"])
                continue
            with open(lp, encoding="utf-8", errors="replace") as fh:
                patch = fh.read()
            if kind == "gonappend":
                # 直接接在末尾：同名块要并列（append 的语义），不能走 merge_text
                # 那种「按名字改已有块」的路子。
                res = res.rstrip("\n") + "\n\n" + patch.strip() + "\n"
                continue
            if kind == "replace":
                # 整文件替换型 mod：只挑它真正改过的字段应用（见 gonmerge.diff_patch）。
                # 按字段全量合并会把 mod 文件里没改过的旧值也写回去，冲掉别的 mod。
                res = gonmerge.merge_minimal(res, btext, patch, dropped)
            elif kind == "blockonly":
                # 旧版整文件 mod：只取指定顶层块，别的差异一律不要
                res = gonmerge.replace_block(res, patch, extra or [])
            else:
                res = gonmerge.merge_text(res, [patch], dropped)
        if not gonmerge.sanity(res):
            raise SystemExit("合并结果括号不配对: %s mask=%d" % (target, mask))
        # 同名顶层块会被游戏当成两次定义，后一份把前一份整个盖掉（丢 name/desc 直接崩），
        # 合并绝不允许产生新的重名块
        new_dup = [d for d in gonmerge.dup_names(res) if d not in base_dups]
        if new_dup:
            raise SystemExit("合并产生重复顶层块: %s mask=%d -> %s"
                             % (target, mask, new_dup[:5]))
        # 新增顶层块必须是完整定义（至少两个字段）。只剩一个字段的孤儿块基本等于
        # 「补丁冲着一个游戏里不存在的对象去的」，游戏建表时读到会直接崩。
        for it in gonmerge.parse(gonmerge.lex(res), res):
            if it.kind == "block" and it.key not in base_names and len(it.children) < 2:
                raise SystemExit("新增顶层块疑似残缺: %s mask=%d -> %s（%d 个字段）"
                                 % (target, mask, it.key, len(it.children)))
        outs[mask] = res.encode("utf-8")
    if dropped:
        print("    · 丢弃注释中对象的补丁 %d 个: %s"
              % (len(dropped), ", ".join(sorted(set(dropped))[:6])))
    return outs


def main():
    bake_only = '--bake-only' in sys.argv
    if not os.path.exists(SRC):
        sys.exit('缺少源包: ' + SRC)
    os.makedirs(OUT_DIR, exist_ok=True)

    entries, hdr = read_index(SRC)
    orig = {p: s for p, s in entries}
    print('原包: %d 条, 头部 %d 字节' % (len(entries), hdr))

    # 每个目标文件受哪些 mod 影响；.gon.merge/.gon.patch 指向去掉后缀的目标
    targets = {}
    added = {}   # 新增整文件（原包里没有）：path -> (mod_id, local_path)
    for m in MODS:
        tweak = m.get('tweak')
        if m.get('target'):
            # 没有 data 文件的 mod（比如原本是 DLL、我们改写成数值替换的）：
            # 直接对着指定目标文件登记一条改动
            if m['target'] not in orig:
                print('  ! 目标不在包里，跳过: %s (%s)' % (m['target'], m['id']))
                continue
            targets.setdefault(m['target'], []).append((m['id'], tweak[0], None, tweak[1]))
            continue
        for rel, lp in scan_mod(m):
            kind, path, extra = ('blockonly' if m.get('blocks') else 'replace'), rel, m.get('blocks')
            if tweak:
                kind, path, extra = tweak[0], rel, tweak[1]
            elif rel.endswith('.gon.append'):
                # 「在文件末尾接一整段新块」——不是合并，是纯追加。
                # 之前只认 .csv.append，.gon.append 落到 replace 分支后被当成
                # 「目标文件叫 xxx.gon.append」而整条跳过（Amosz 的 MomEat /
                # Pilgrimage 就这么静默丢了）。
                path, kind = rel[:-len('.append')], 'gonappend'
            elif rel.endswith('.gon.merge') or rel.endswith('.gon.patch'):
                path, kind = rel.rsplit('.', 1)[0], 'blockonly' if m.get('blocks') else 'merge'
            elif rel.endswith('.csv.append'):
                path, kind = rel[:-len('.append')], 'append'
            if path not in orig:
                # 目标文件本身就不存在：整文件型（replace）是「新增文件」，
                # 要随 mod 一起下发（游戏按目录枚举 data/，新增松散文件能被加载）；
                # merge/patch/append 是「冲着一个不存在对象的补丁」，没有意义，跳过。
                if kind == 'replace' and rel.endswith('.gon'):
                    added.setdefault(path, (m['id'], lp))
                    print('  + 新增文件: %s (%s)' % (path, m['id']))
                else:
                    print('  ! 目标不在包里，跳过: %s (%s)' % (path, m['id']))
                continue
            targets.setdefault(path, []).append((m['id'], kind, lp, extra))

    # 按 mod 的 prio 稳定排序（同 prio 保持 MODS 里的登记顺序）。
    # 顺序决定「同一字段谁最后写」——见 PRIO_DEFAULT 处的说明。
    prio = dict((m['id'], m.get('prio', PRIO_DEFAULT)) for m in MODS)
    for path in targets:
        targets[path].sort(key=lambda p: prio.get(p[0], PRIO_DEFAULT))

    print('受影响文件: %d 个, 新增文件: %d 个' % (len(targets), len(added)))

    # 不新增任何条目 —— 头部长度必须和原包一致，升级时才不用搬 audio
    keep = [p for p, _ in entries if not p.startswith('data/')]
    data_old = [p for p, _ in entries if p.startswith('data/')]
    order = keep + data_old
    hsize = 4 + sum(2 + len(p.encode()) + 4 for p in order)
    assert hsize == hdr, '头部长度变了 %d != %d' % (hsize, hdr)
    data_off = hsize + sum(orig[p] for p in keep)
    print('头部不变 (%d 字节), data 段起点 %d' % (hsize, data_off))

    # ---- 写新包：顺序不变，只把 data 段挪到末尾
    if bake_only and os.path.exists(OUT):
        print('跳过写包（--bake-only），沿用 %s' % OUT)
    else:
        print('写 %s ...' % OUT)
        src = open(SRC, 'rb')
        dst = open(OUT, 'wb', buffering=1024 * 1024)
        dst.write(struct.pack('<i', len(order)))
        for p in order:
            b = p.encode('utf-8')
            dst.write(struct.pack('<h', len(b)))
            dst.write(b)
            dst.write(struct.pack('<i', orig[p]))

        off = hdr
        ptr = {}
        for p, s in entries:
            ptr[p] = off
            off += s
        for p in order:
            src.seek(ptr[p])
            left = orig[p]
            while left > 0:
                b = src.read(min(1024 * 1024, left))
                if not b:
                    raise IOError('读源包失败 @ ' + p)
                dst.write(b)
                left -= len(b)
        dst.close()
        size = os.path.getsize(OUT)
        print('完成 %.3f GB, data 段 %d 字节' % (size / 1073741824.0, size - data_off))

    off = hdr
    ptr = {}
    for p, s in entries:
        ptr[p] = off
        off += s

    # ---- 烘焙 gon 变体 + 导出 csv 增量
    os.makedirs(ASSETS, exist_ok=True)
    baked = []
    src = open(SRC, 'rb')
    for path in sorted(targets):
        pieces = targets[path]
        kinds = set(p[1] for p in pieces)
        if 'append' in kinds:
            # 12 MB 的 csv 不搞变体，增量留给手机拼
            for mid, _k, lp, _x in pieces:
                if _k != 'append':
                    continue
                dstp = os.path.join(ASSETS, mid, path.replace('/', os.sep) + '.append')
                os.makedirs(os.path.dirname(dstp), exist_ok=True)
                with open(lp, 'rb') as a, open(dstp, 'wb') as b:
                    b.write(a.read())
            print('  csv 增量 %-40s %d 个' % (path, len(pieces)))
            continue
        src.seek(ptr[path])
        base = src.read(orig[path])
        outs = bake_variants(path, pieces, base)
        slug = slug_of(path)
        d = os.path.join(ASSETS, 'baked', slug)
        os.makedirs(d, exist_ok=True)
        for mask, data in outs.items():
            with open(os.path.join(d, '%d.bin' % mask), 'wb') as fh:
                fh.write(data)
        baked.append(dict(path=path, slug=slug,
                          mods=[p[0] for p in pieces], count=len(outs)))
        print('  %-42s %d 变体 %8d B' % (path, len(outs), len(outs and outs[1] or base)))
    src.close()

    # ---- 新增文件：整文件随 mod 下发（assets/mods/<id>/<path>），进 manifest 的 newPaths
    new_paths = []
    for path in sorted(added):
        mid, lp = added[path]
        dstp = os.path.join(ASSETS, mid, path.replace('/', os.sep))
        os.makedirs(os.path.dirname(dstp), exist_ok=True)
        with open(lp, 'rb') as a, open(dstp, 'wb') as b:
            b.write(a.read())
        new_paths.append(dict(path=path, mod=mid))
        print('  + 新增文件下发 %s -> assets/mods/%s' % (path, mid))

    # ---- manifest
    # data 段指纹：对 227 条 (路径, 长度) 依次喂 CRC32。
    # 布局重排只改位置不改条目内容，所以原版包和重排队列算出来是同一个值 ——
    # 这正是启动器判断「这台机器的游戏数据是不是烘焙时那份」要用的稳定标识。
    # （不能用 dataOffset：重排后条目顺序变了，偏移跟着变，比不出东西。）
    _c = 0
    for p in data_old:
        _c = zlib.crc32(p.encode('utf-8'), _c)
        _c = zlib.crc32(b'\n', _c)
        _c = zlib.crc32(str(orig[p]).encode(), _c)
        _c = zlib.crc32(b'\n', _c)
    data_hash = format(_c & 0xFFFFFFFF, 'x')
    print('data 段指纹 %s（%d 条）' % (data_hash, len(data_old)))

    man = dict(version=2, dataOffset=data_off, dataHash=data_hash, dataPaths=data_old,
               baked=baked, newPaths=new_paths, groups=GROUPS, mods=[])
    for m in MODS:
        item = dict(
            id=m['id'], name=m['name'], author=m['author'], version=m['version'],
            desc=m['desc'], default=bool(m['on']),
            files=[dict(path=rel, size=os.path.getsize(lp)) for rel, lp in scan_mod(m)],
        )
        # 互斥组标记：group 只在组内成员上出现，label 是这一行选项上显示的短名
        if m.get('group'):
            item['group'] = m['group']
            item['label'] = m.get('label') or m['name']
        man['mods'].append(item)
    with open(MANIFEST, 'w', encoding='utf-8') as fh:
        json.dump(man, fh, ensure_ascii=False, indent=1)
    with open(os.path.join(ASSETS, 'manifest.json'), 'w', encoding='utf-8') as fh:
        json.dump(man, fh, ensure_ascii=False, separators=(',', ':'))
    total = sum(os.path.getsize(os.path.join(dp, f))
                for dp, _dn, fs in os.walk(ASSETS) for f in fs)
    print('manifest -> %s, assets %.2f MB, %d 个文件'
          % (MANIFEST, total / 1048576.0, len(baked)))


if __name__ == '__main__':
    main()
