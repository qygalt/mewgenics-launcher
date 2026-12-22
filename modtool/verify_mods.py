#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端校验：把 APK 里的模组资产 + 原版 gpak 按启动器 writeLoose 的规则
在内存里重算一遍，然后逐个模组检查「它想改的东西真的改到了」。

用法：
    python verify_mods.py                     # 全部按 manifest 默认开关
    python verify_mods.py --all-on            # 全部开启
    python verify_mods.py --on event_desc_zh,rerollx3

只读，不写任何文件。
"""
import io
import json
import os
import struct
import sys
import zipfile
import zlib

import gonmerge

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
APK = os.path.join(ROOT, '..', '发布', 'Mewgenics-安装包.apk')
GPK = os.path.join(HERE, '_extract', 'Mewgenics', 'resources.gpak')


# ---------------------------------------------------------------- gpak
class Pak(object):
    def __init__(self, path):
        self.f = open(path, 'rb')
        n = struct.unpack('<i', self.f.read(4))[0]
        self.entries = []
        for _ in range(n):
            ln = struct.unpack('<h', self.f.read(2))[0]
            p = self.f.read(ln).decode('utf-8', 'replace')
            sz = struct.unpack('<i', self.f.read(4))[0]
            self.entries.append((p, sz))
        self.head = self.f.tell()
        off = self.head
        self.off = {}
        for p, sz in self.entries:
            self.off[p] = (off, sz)
            off += sz
        self.size = off

    def read(self, path):
        o, sz = self.off[path]
        self.f.seek(o)
        return self.f.read(sz)

    def data(self):
        """整段 data/ 连续字节 + 起点偏移表（与原版布局一致）"""
        paths = [p for p, _ in self.entries if p.startswith('data/')]
        first = self.off[paths[0]][0]
        last_p, last_s = paths[-1], self.off[paths[-1]][1]
        self.f.seek(first)
        return paths, self.f.read(self.off[last_p][0] + last_s - first), first


def fingerprint(pak):
    c = 0
    for p, sz in pak.entries:
        if not p.startswith('data/'):
            continue
        c = zlib.crc32(p.encode('utf-8'), c)
        c = zlib.crc32(b'\n', c)
        c = zlib.crc32(str(sz).encode(), c)
        c = zlib.crc32(b'\n', c)
    return format(c & 0xFFFFFFFF, 'x')


# ---------------------------------------------------------------- csv
class Src(object):
    """资产来源：APK（zip）或 assets/mods 目录，统一按 assets/mods/... 取。"""

    def __init__(self, path):
        self.dir = os.path.isdir(path)
        self.path = path
        if not self.dir:
            self.z = zipfile.ZipFile(path)

    def read(self, name):
        if self.dir:
            n = name[len('assets/mods/'):] if name.startswith('assets/mods/') else name
            fp = os.path.join(self.path, n.replace('/', os.sep))
            if not os.path.isfile(fp):
                raise KeyError(name)
            with open(fp, 'rb') as f:
                return f.read()
        return self.z.read(name)


def csv_rows(b):
    t = b.decode('utf-8-sig', 'replace')
    out = []
    for ln in t.split('\n'):
        ln = ln.rstrip('\r')
        if not ln.strip():
            continue
        out.append(ln)
    return out


def concat_csv(base, parts):
    buf = io.BytesIO()
    buf.write(base)
    if base and base[-1:] != b'\n':
        buf.write(b'\n')
    for p in parts:
        s = p.decode('utf-8', 'replace')
        if s.startswith('\ufeff'):
            s = s[1:]
        for ln in s.split('\n'):
            ln = ln.rstrip('\r')
            if not ln.strip() or ln.startswith('KEY,'):
                continue
            buf.write(ln.encode('utf-8'))
            buf.write(b'\n')
    return buf.getvalue()


# ---------------------------------------------------------------- 主流程
class Sim(object):
    """模拟启动器 writeLoose 的结果。"""

    def __init__(self, apk, pak, on_ids):
        self.z = apk if isinstance(apk, Src) else Src(apk)
        self.man = json.loads(self.z.read('assets/mods/manifest.json').decode('utf-8'))
        self.mods = self.man['mods']
        self.on = dict((m['id'], m['id'] in on_ids) for m in self.mods)
        self.baked = dict((b['path'], b) for b in self.man.get('baked', []))
        self.pak = pak
        self.paths, self.seg, self.seg0 = pak.data()
        self.offs = {}
        o = 0
        for p in self.paths:
            self.offs[p] = (o, pak.off[p][1])
            o += pak.off[p][1]
        self.cache = {}

    def base(self, path):
        o, sz = self.offs[path]
        return self.seg[o:o + sz]

    def content(self, path):
        if path in self.cache:
            return self.cache[path]
        b = self.baked.get(path)
        if b is not None:
            mask = 0
            for i, mid in enumerate(b['mods']):
                if self.on.get(mid):
                    mask |= 1 << i
            name = 'assets/mods/baked/%s/%d.bin' % (b['slug'], mask)
            try:
                out = self.z.read(name)
                self.cache[path] = out
                return out
            except KeyError:
                pass
        parts = []
        for m in self.mods:
            if not self.on.get(m['id']):
                continue
            n = 'assets/mods/%s/%s.append' % (m['id'], path)
            try:
                parts.append(self.z.read(n))
            except KeyError:
                pass
        if parts:
            out = concat_csv(self.base(path), parts)
        else:
            out = self.base(path)
        self.cache[path] = out
        return out


def main():
    argv = sys.argv[1:]
    all_on = '--all-on' in argv
    src_path = APK
    if '--assets' in argv:
        src_path = argv[argv.index('--assets') + 1]
    pak = Pak(GPK)
    z = Src(src_path)
    man = json.loads(z.read('assets/mods/manifest.json').decode('utf-8'))
    ids = [m['id'] for m in man['mods']]
    if '--on' in argv:
        on = set(argv[argv.index('--on') + 1].split(','))
    elif all_on:
        on = set(ids)
    else:
        on = set(m['id'] for m in man['mods'] if m['default'])

    print('资源包 data 段指纹: %s（清单要求 %s）%s'
          % (fingerprint(pak), man.get('dataHash'),
             'OK' if fingerprint(pak) == man.get('dataHash') else '!! 不一致'))
    print('开启: %s' % ', '.join(sorted(on)))
    print()

    sim = Sim(z, pak, on)
    base_csv = sim.base('data/text/combined.csv')
    out_csv = sim.content('data/text/combined.csv')
    base_keys = set(r.split(',')[0] for r in csv_rows(base_csv))
    out_keys = set(r.split(',')[0] for r in csv_rows(out_csv))
    print('combined.csv: %.2f MB -> %.2f MB, +%d 行, 新增 %d 个键'
          % (len(base_csv) / 1048576.0, len(out_csv) / 1048576.0,
             len(csv_rows(out_csv)) - len(csv_rows(base_csv)), len(out_keys - base_keys)))
    print()

    # ---- 每个模组的影响面
    rows = []
    tgt = {}
    for b in man['baked']:
        for mid in b['mods']:
            tgt.setdefault(mid, []).append(b['path'])
    for m in man['mods']:
        mid = m['id']
        files = [f['path'] for f in m['files']] or tgt.get(mid, [])
        changed = []
        for p in files:
            if p.endswith('.append'):
                changed.append(p)
                continue
            if p.endswith('.gon.merge') or p.endswith('.gon.patch'):
                p = p.rsplit('.', 1)[0]
            if p not in sim.offs:
                continue
            if sim.content(p) != sim.base(p):
                changed.append(p)
        if mid in on:
            rows.append((mid, len(changed), 'OK' if changed else '无改动 !!'))
        else:
            rows.append((mid, len(changed), '（未开启）'))
    w = max(len(r[0]) for r in rows)
    for mid, n, st in rows:
        print('  %-*s  %2d 个文件  %s' % (w, mid, n, st))

    # ---- 事件文案专项
    print()
    keys = ['EVENT_DEMONICIDOL_1DAMAGE_ANSW_DEMONICIDOL',
            'EVENT_LEAVE_ANSW_MYSTERIOUSSTRANGER',
            'EVENT_JAGEDPATHWAY_ANSW_PUSH_JAGGEDPATHWAY']
    if 'event_desc_zh' in on:
        miss = [k for k in keys if k not in out_keys]
        print('事件文案键: %s' % ('全部就位' if not miss else '缺 %s !!' % miss))
        # 抽查事件 gon 的 label 是否都指向有文本的键
        bad = 0
        tot = 0
        import re
        for p in sim.paths:
            if not p.startswith('data/events/') or not p.endswith('.gon'):
                continue
            txt = sim.content(p).decode('utf-8', 'replace')
            for k in re.findall(r'label\s+"([A-Z0-9_]+)"', txt):
                tot += 1
                if k not in out_keys:
                    bad += 1
                    if bad <= 5:
                        print('   ! %s 里的 %s 在表里没有' % (p, k))
        print('事件选项 label: %d 个，缺文本 %d 个' % (tot, bad))
    else:
        print('事件描述中文化 未开启，跳过')

    # ---- 各模组的效果自检（只查开着的）
    print()
    checks = []

    def check(name, ok, detail=''):
        checks.append((name, bool(ok), detail))

    if 'better_furniture' in on:
        t = sim.content('data/furniture_effects.gon').decode('utf-8', 'replace')
        b = sim.base('data/furniture_effects.gon').decode('utf-8', 'replace')
        check('更好的家具', t != b, '%d B -> %d B' % (len(b), len(t)))
    cats = [i for i in ('less_cats', 'less_cats_1', 'less_cats_half') if i in on]
    if cats:
        t = sim.content('data/npc_favor_unlocks.gon').decode('utf-8', 'replace')
        b = sim.base('data/npc_favor_unlocks.gon').decode('utf-8', 'replace')

        def favor_max(txt):
            """只数「真正会被加载」的 favor —— 文件里 basement 那几档被 /* */ 注释掉了，
            正则会把注释里的 250/500/1000 也算进来，所以必须走 gon 解析器。"""
            vals = []

            def walk(items):
                for it in items:
                    if it.kind == 'block':
                        walk(it.children)
                    elif it.key == 'favor' and it.value.isdigit():
                        vals.append(int(it.value))
            walk(gonmerge.parse(gonmerge.lex(txt), txt))
            live = [v for v in vals if v != 1000000]      # 排除 Steven 彩蛋
            return (max(live) if live else 0), 1000000 in vals

        got, egg = favor_max(t)
        bmax, _ = favor_max(b)
        want = {'less_cats': 5, 'less_cats_1': 1, 'less_cats_half': 75}[cats[0]]
        check('减少猫咪捐献', t != b and got == want and egg,
              '档位 %s: 最大 favor %d（原 %d，折半应 75），彩蛋保留 %s'
              % (cats[0], got, bmax, egg))
    if 'no_breaking_items' in on:
        n = 0
        for p in sim.paths:
            if not p.startswith('data/items/'):
                continue
            t = sim.content(p).decode('utf-8', 'replace')
            n += t.count('degrade_after_adventure false')
        check('物品不损坏', n > 0, '加上了 %d 条 degrade_after_adventure false' % n)
    if 'reroll' in on or 'rerollx3' in on or 'rerollx99' in on:
        t = sim.content('data/classes/classes.gon').decode('utf-8', 'replace')
        b = sim.base('data/classes/classes.gon').decode('utf-8', 'replace')
        check('升级重掷', t != b, 'classes.gon %d B -> %d B' % (len(b), len(t)))
    if 'set_bonus_preview' in on:
        n = sum(1 for k in out_keys - base_keys if k.startswith('SET'))
        check('套装效果预览', n > 0,
              'csv 新增 %d 行（预览文本键 %d 个）'
              % (len(csv_rows(out_csv)) - len(csv_rows(base_csv)), n))
    if 'steven_neutered' in on:
        t = sim.content('data/passives/disorders.gon').decode('utf-8', 'replace')
        b = sim.base('data/passives/disorders.gon').decode('utf-8', 'replace')
        check('关闭既视感', 'DejaVu' in t and t != b, 'disorders.gon 已改')
    if 'never_fail_loot' in on:
        t = sim.content('data/events/quest_events.gon').decode('utf-8', 'replace')
        b = sim.base('data/events/quest_events.gon').decode('utf-8', 'replace')
        check('Boss 必掉战利品', t != b, 'quest_events.gon 已改')
    if 'class_collars' in on:
        t = sim.content('data/classes/advanced_classes.gon').decode('utf-8', 'replace')
        b = sim.base('data/classes/advanced_classes.gon').decode('utf-8', 'replace')
        check('职业项圈强化', t != b, 'advanced_classes.gon 已改')
    if 'fewer_bad_events' in on:
        n = 0
        for p in sim.paths:
            if p.startswith('data/events/') and p.endswith('.gon'):
                n += 1 if sim.content(p) != sim.base(p) else 0
        check('减少坏事件', n > 5, '%d 个事件文件被改' % n)
    if 'easier_sets' in on or 'super_sets' in on:
        t = sim.content('data/item_setbonuses.gon').decode('utf-8', 'replace')
        b = sim.base('data/item_setbonuses.gon').decode('utf-8', 'replace')
        check('套装件数', t != b, 'item_setbonuses.gon 已改')
    if 'unlimited_weapons' in on:
        t = sim.content('data/items/weapons.gon').decode('utf-8', 'replace')
        check('武器无限耐久', 'durability' not in t.replace('max_durability', ''),
              'weapons.gon 已无 durability 字段')
    if 'good_poop' in on:
        t = sim.content('data/furniture_effects.gon').decode('utf-8', 'replace')
        b = sim.base('data/furniture_effects.gon').decode('utf-8', 'replace')
        check('猫屎是好东西', t != b, 'furniture_effects.gon 已改')
    if 'no_inbreeding' in on:
        n = 0
        for p in sim.paths:
            if p.startswith('data/mutations/') and p.endswith('.gon'):
                n += 1 if sim.content(p) != sim.base(p) else 0
        check('无近亲惩罚', n == 9, '%d/9 个部位文件被改' % n)
    if 'bigger_wallet' in on:
        t = sim.content('data/difficulties.gon').decode('utf-8', 'replace')
        check('更大的钱包', 'wallet_size 999' in t, 'wallet_size -> 999')
    if 'amosz_classes' in on:
        c = sim.content('data/classes/classes.gon').decode('utf-8', 'replace')
        a = sim.content('data/classes/advanced_classes.gon').decode('utf-8', 'replace')
        need_c = ['BonusAbility Pilgrimage', 'BoostHeals 2', 'StatusOnKill',
                  'BonusAbility Vivisect', 'BonusAbility TriAttack', 'KillsToManaThisTurn',
                  'BonusAbility BodyGuard', 'BackstabCritChance 1']
        need_a = ['BonusAbility MomEat', 'SpawnCatCopyOnBattleStart',
                  'AddCorpseHealth 5', 'BonusAbility Research2']
        miss = [x for x in need_c if x not in c] + [x for x in need_a if x not in a]
        check('职业强化 11 个', not miss, '缺: ' + ', '.join(miss) if miss else '11 个职业全部命中')
        # 两个新增技能（原本游戏里没有）必须同时有定义和文本，否则界面上是空条
        ab = sim.content('data/abilities/butcher_abilities.gon').decode('utf-8', 'replace')
        md = sim.content('data/abilities/medic_abilities.gon').decode('utf-8', 'replace')
        keys = set(r.split(',')[0] for r in csv_rows(out_csv))
        check('屠夫 MomEat', 'MomEat {' in ab and 'ABILITY_MOMEAT_NAME' in keys)
        check('牧师 Pilgrimage', 'Pilgrimage {' in md and 'ABILITY_PILGRIMAGE_NAME' in keys)

    if 'economy_balance' in on:
        d = sim.content('data/difficulties.gon').decode('utf-8', 'replace')
        c = sim.content('data/shops/combat_shops.gon').decode('utf-8', 'replace')
        h = sim.content('data/shops/tracy_house_shop.gon').decode('utf-8', 'replace')
        # 价格真的降下来 + 水店三档瓶子都在（无名重复块最容易踩的坑）
        # 注意 WaterShopCheap 也卖瓶子，只能截出 WaterShop 这一段来数
        seg = c[c.find('WaterShop {'):c.find('WaterShopCheap')]
        ok = (d.count('wallet_size 999') == 8
              and 'consumable_common 4' in c
              and 'cost 7' in c
              and seg.count('pool [WaterBottle_') == 3
              and 'cost 12' in seg and 'cost 8' in seg and 'cost 4' in seg
              and h.count('amount 15') == 4)
        check('经济护肝', ok, '钱包 999 ×8 / 商店价 / 水店三档 %d / 崔西食物 %d'
              % (seg.count('pool [WaterBottle_'), h.count('amount 15')))

    for name, ok, detail in checks:
        print('  %-12s %s  %s' % (name, '✓' if ok else '✗ !!', detail))
    bad = [c for c in checks if not c[1]]
    print()
    print('结论: %d 项检查，%d 项异常' % (len(checks), len(bad)))


if __name__ == '__main__':
    main()
