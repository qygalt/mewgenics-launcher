#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把上游德语界面汉化。只替换用户可见文案，不动任何逻辑/常量。"""
import io, sys, os

BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                    'src/android/app/src/main/java/ch/plum/mewgenics')

R = {
 'Launcher.java': [
  ('"Statische Rekompilierung für Android (v0.2.3)"', '"安卓静态重编译版 · v0.2.3"'),
  ('play.setText("Spielen");', 'play.setText("开始游戏");'),
  ('importBtn.setText("Spieldaten importieren");', 'importBtn.setText("导入游戏数据");'),
  ('sectionHeader("Spielstände (PC ↔ Android)")', 'sectionHeader("存档（电脑 ↔ 手机）")'),
  ('importSaveBtn.setText("PC-Save importieren (.sav)");', 'importSaveBtn.setText("导入电脑存档 (.sav)");'),
  ('exportSaveBtn.setText("Save exportieren");', 'exportSaveBtn.setText("导出存档");'),
  ('sectionHeader("Render-Auflösung")', 'sectionHeader("渲染分辨率")'),
  ('"Leistung (max. 1280 px Breite – flüssiger bei Regen & großen Kämpfen)"',
   '"性能（最大宽度 1280，下雨和大战斗更流畅）"'),
  ('"Standard (max. 1920 px Breite – guter Mix aus Schärfe & Tempo)"',
   '"标准（最大宽度 1920，清晰与流畅兼顾）"'),
  ('"Volle Bildschirmauflösung (am schärfsten, braucht mehr GPU-Leistung)"',
   '"原生分辨率（最清晰，更吃 GPU）"'),
  ('sectionHeader("Touch-Steuerung")', 'sectionHeader("触屏操作")'),
  ('touchPill.setText("Schwebende Maus-Buttons (R = Rechtsklick, M = Mittelklick / Taktikansicht)");',
   'touchPill.setText("悬浮鼠标键（R = 右键，M = 中键 / 战术视图）");'),
  ('touchHelp.setText("• R tippen → nächster Tipp ist ein Rechtsklick (Untersuchen / Umdrehen). R gedrückt halten → Dauer-Rechtsklick.\\n"\n'
   '                + "• M tippen → Mittelklick (Taktikansicht ein/aus). Auch per 3-Finger-Tipp oder 2-Finger-Tipp (Rechtsklick) nutzbar.\\n"\n'
   '                + "• Die Leiste lässt sich am Griff verschieben oder mit › einklappen.");',
   'touchHelp.setText("• 点一下 R → 下一次点击变成右键（查看 / 转身）。长按 R → 一直保持右键。\\n"\n'
   '                + "• 点一下 M → 中键（战术视图开/关）。也可以用三指点击中键、两指点击右键。\\n"\n'
   '                + "• 小条可以拖着手柄移动，点 › 折叠。");'),
  ('help.setText("Spieldaten: Mewgenics.exe und resources.gpak (~5,1 GB) aus deiner eigenen Steam-Installation "',
   'help.setText("游戏数据：把你自己 Steam 安装目录里的 Mewgenics.exe 和 resources.gpak（约 5.1 GB）"'),
  ('+ "(Import-Ordner: " + importDir(this).getAbsolutePath() + " oder Plum Hub OBB: "',
   '+ "导入进来（导入目录：" + importDir(this).getAbsolutePath() + "，或 OBB： "'),
  ('+ ").\\n\\nPC-Saves findest du unter %APPDATA%\\\\Glaiel Games\\\\Mewgenics\\\\<SteamID>\\\\saves\\\\steamcampaign01.sav.");',
   '+ "）。\\n\\n电脑存档在 %APPDATA%\\\\Glaiel Games\\\\Mewgenics\\\\<SteamID>\\\\saves\\\\steamcampaign01.sav。");'),
  ('"Spieldaten gefunden (resources.gpak %.2f GB, %s)."', '"已找到游戏数据（resources.gpak %.2f GB，%s）。"'),
  ('? "importiert" : "von Plum Hub"', '? "已导入" : "来自 Plum Hub"'),
  ('status.setText("Noch keine Spieldaten. Bitte importieren.");',
   'status.setText("还没有游戏数据，点上面「导入游戏数据」选 Mewgenics 文件夹。");'),
  ('setTitle("Welchen Spielstand exportieren?")', 'setTitle("要导出哪个存档？")'),
  ('status.setText("Slot " + (which + 1) + " ist leer.");', 'status.setText("槽位 " + (which + 1) + " 是空的。");'),
  ('setNegativeButton("Abbrechen", null)', 'setNegativeButton("取消", null)'),
  ('setTitle("„" + name + "“ importieren nach …")', 'setTitle("把「" + name + "」导入到…")'),
  ('status.setText("Importiere Spielstand in Slot " + (which + 1) + " …");',
   'status.setText("正在导入存档到槽位 " + (which + 1) + " …");'),
  ('"Kopiere %s … %.2f / %.2f GB%s"', '"正在复制 %s … %.2f / %.2f GB%s"'),
  ('r.message + " Bereit zum Spielen."', 'r.message + " 可以开始游戏了。"'),
 ],
 'SaveManager.java': [
  ('" (Steam-ID angepasst)"', '"（已对齐 Steam ID）"'),
  ('" ist leer."', '" 是空的"'),
  ('": leer"', '"：空"'),
  ('"Datei konnte nicht geöffnet werden."', '"文件打不开。"'),
  ('"Export fehlgeschlagen: "', '"导出失败："'),
  ('"Konnte Ziel-Slot nicht überschreiben."', '"无法覆盖目标槽位。"'),
  ('"PC-Spielstand in Slot %d (%s) importiert%s!"', '"电脑存档已导入槽位 %d（%s）%s！"'),
  ('"SQLite-Datei enthält keine Mewgenics-Tabellen (properties/cats)."',
   '"这个文件不是 Mewgenics 存档（缺 properties/cats 表）。"'),
  ('"Slot %d: %.0f KB (%s)"', '"槽位 %d：%.0f KB（%s）"'),
  ('"Spielstand-Datenbank ungültig: "', '"存档数据库无效："'),
 ],
 'GameImporter.java': [
  ('"Diese Mewgenics.exe stammt aus einer anderen Spielversion (SHA-256 "',
   '"这个 Mewgenics.exe 来自另一个游戏版本（SHA-256 "'),
  ('+ "…). Der Port wurde aus der Version " + EXE_SHA256.substring(0, 12) + "… übersetzt.");',
   '+ "…），本移植版是从 " + EXE_SHA256.substring(0, 12) + "… 这个版本翻译过来的。");'),
  ('"Import abgebrochen."', '"导入已取消。"'),
  ('"Import fehlgeschlagen: "', '"导入失败："'),
  ('"Import fertig: %.2f GB."', '"导入完成：%.2f GB。"'),
  ('"Zu wenig freier Speicher: %.1f GB nötig, %.1f GB frei."',
   '"存储空间不足：需要 %.1f GB，只剩 %.1f GB。"'),
  ('"abgebrochen"', '"已取消"'),
  ('"kann nicht schreiben: "', '"无法写入："'),
  ('"In diesem Ordner fehlen Mewgenics.exe und/oder resources.gpak. Wähle den Mewgenics-Ordner deiner Steam-Installation."',
   '"这个文件夹里缺 Mewgenics.exe 或 resources.gpak。请选 Steam 安装目录里的 Mewgenics 文件夹。"'),
  ('"Spielstand-Import fehlgeschlagen: "', '"存档导入失败："'),
  ('"Ungültige Datei: Kein Mewgenics-Spielstand (SQLite-.sav erwartet)."',
   '"文件无效：这不是 Mewgenics 存档（应为 SQLite 格式的 .sav）。"'),
  ('"Zieldatei konnte nicht geschrieben werden."', '"目标文件写不进去。"'),
 ],
}

for fn, pairs in R.items():
    p = os.path.join(BASE, fn)
    s = io.open(p, encoding='utf-8').read()
    miss = []
    for a, b in pairs:
        if a in s:
            s = s.replace(a, b)
        else:
            miss.append(a[:60])
    io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
    print('%-20s 替换 %d/%d' % (fn, len(pairs) - len(miss), len(pairs)))
    for m in miss:
        print('   未命中:', m)
