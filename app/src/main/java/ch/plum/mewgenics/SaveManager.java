package ch.plum.mewgenics;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Import and export Mewgenics PC save files (steamcampaign01.sav .. steamcampaign03.sav).
 *
 * On Windows Steam, saves live in %APPDATA%\Glaiel Games\Mewgenics\<SteamID64>\saves\.
 * This port uses fake SteamID 76561197960265729 (0x0110000100000001). On import, we validate
 * the SQLite3 database, back up any existing save in the target slot, remove stale WAL/SHM
 * sidecars, and align properties.owner_steamid so any Steam account's save loads seamlessly.
 *
 * <h3>为什么对齐 Steam ID 不用 android.database.sqlite</h3>
 *
 * Mewgenics 的存档表是 SQLite 3.37+ 的 <b>STRICT 表</b>：
 * <pre>CREATE TABLE cats (key INTEGER PRIMARY KEY,data BLOB) STRICT</pre>
 * 而 Android 12/13 系统自带的 SQLite 只有 3.32，一解析 schema 就报
 * "unknown table option: STRICT"，整个导入直接失败 —— 这正是玩家反馈的
 * "游戏里的导入工具导入存档失败，只能手动拷文件"。
 *
 * 改成纯字节替换：假 SteamID 和真实 SteamID64 都是 17 位，<b>等长替换</b>不会改变
 * SQLite 记录里任何一个长度字段，文件结构原封不动，老系统上也一定能写成功。
 */
final class SaveManager {
    static final String STEAM_ID = "76561197960265729";
    static final String[] SLOT_FILES = {
        "steamcampaign01.sav",
        "steamcampaign02.sav",
        "steamcampaign03.sav"
    };

    static final class Result {
        final boolean ok;
        final String message;
        Result(boolean ok, String message) { this.ok = ok; this.message = message; }
    }

    static File savesDir(File userDir) {
        return new File(userDir, "pref/Glaiel Games/Mewgenics/" + STEAM_ID + "/saves");
    }

    static File slotFile(File userDir, int slotIndex) {
        return new File(savesDir(userDir), SLOT_FILES[slotIndex]);
    }

    static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null && !s.isEmpty()) return s;
            }
        } catch (Exception ignored) {}
        String p = uri.getLastPathSegment();
        return p != null ? p : "save.sav";
    }

    /** Guess target slot (0..2) from filename like steamcampaign02.sav, defaulting to 0. */
    static int guessSlot(String filename) {
        if (filename == null) return 0;
        String l = filename.toLowerCase(Locale.ROOT);
        if (l.contains("03") || l.contains("slot3") || l.endsWith("3.sav")) return 2;
        if (l.contains("02") || l.contains("slot2") || l.endsWith("2.sav")) return 1;
        return 0;
    }

    static String slotSummary(File userDir, int slotIndex) {
        File f = slotFile(userDir, slotIndex);
        if (!f.isFile() || f.length() == 0) return "Slot " + (slotIndex + 1) + "：空";
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM. HH:mm", Locale.getDefault());
        return String.format(Locale.ROOT, "槽位 %d：%.0f KB（%s）", slotIndex + 1,
                Math.max(1.0, f.length() / 1024.0), fmt.format(new Date(f.lastModified())));
    }

    static String allSlotsSummary(File userDir) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SLOT_FILES.length; i++) {
            if (i > 0) sb.append("  ·  ");
            sb.append(slotSummary(userDir, i));
        }
        return sb.toString();
    }

    /**
     * 在一个用 ACTION_OPEN_DOCUMENT_TREE 选中的文件夹里递归找 .sav（最多 maxDepth 层）。
     * 用户把整个 saves 目录拷到手机后，用这个一次找齐。
     */
    static java.util.List<Uri> findSaves(ContentResolver cr, Uri treeUri, int maxDepth) {
        final java.util.List<Uri> out = new java.util.ArrayList<>();
        try {
            String rootId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            scanTree(cr, treeUri, rootId, maxDepth, out, new java.util.HashSet<String>());
        } catch (Throwable ignored) {
        }
        java.util.Collections.sort(out, (a, b) -> displayName(cr, a).compareToIgnoreCase(displayName(cr, b)));
        return out;
    }

    private static void scanTree(ContentResolver cr, Uri tree, String parentDocId, int depth,
                                 java.util.List<Uri> out, java.util.Set<String> seen) {
        if (depth < 0 || parentDocId == null || !seen.add(parentDocId)) return;
        Uri children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
        Cursor c = null;
        try {
            c = cr.query(children, new String[] {
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE }, null, null, null);
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    scanTree(cr, tree, id, depth - 1, out, seen);
                } else if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".sav")) {
                    out.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    static Result importSave(ContentResolver cr, Uri srcUri, File userDir, int slotIndex) {
        File dir = savesDir(userDir);
        dir.mkdirs();
        File target = slotFile(userDir, slotIndex);
        File tmp = new File(dir, target.getName() + ".import_tmp");
        try {
            byte[] data;
            try (InputStream in = cr.openInputStream(srcUri)) {
                if (in == null) return new Result(false, "文件打不开。");
                data = readAll(in, 64 << 20);
            }
            if (data == null) return new Result(false, "文件太大（超过 64 MB），不像是一个存档。");
            if (!isSqlite(data)) {
                return new Result(false, "文件无效：这不是 Mewgenics 存档（应为 SQLite 格式的 .sav）。");
            }
            if (indexOf(data, "CREATE TABLE cats") < 0 && indexOf(data, "CREATE TABLE properties") < 0) {
                return new Result(false, "这个文件不是 Mewgenics 存档（缺 properties/cats 表）。");
            }

            // 对齐 owner_steamid：纯字节等长替换，不依赖系统 SQLite 版本（见类注释）
            int patched = patchOwnerSteamId(data);
            String alignNote = patched > 0 ? "（已对齐 Steam ID）" : "（存档里没有 Steam ID 字段，按原样导入）";

            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }

            // Back up any existing save in this slot before replacing
            if (target.isFile() && target.length() > 0) {
                File bakDir = new File(dir, "backups");
                bakDir.mkdirs();
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
                File bak = new File(bakDir, target.getName() + ".pre_import_" + ts + ".sav");
                copyFile(target, bak);
            }

            // Remove stale WAL/SHM/journal sidecars
            new File(target.getPath() + "-wal").delete();
            new File(target.getPath() + "-shm").delete();
            new File(target.getPath() + "-journal").delete();
            new File(tmp.getPath() + "-wal").delete();
            new File(tmp.getPath() + "-shm").delete();
            new File(tmp.getPath() + "-journal").delete();

            if (!tmp.renameTo(target)) {
                target.delete();
                if (!tmp.renameTo(target)) {
                    tmp.delete();
                    return new Result(false, "无法覆盖目标槽位。");
                }
            }
            return new Result(true, String.format(Locale.ROOT,
                    "电脑存档已导入槽位 %d（%s）%s！\n请完全退出游戏再重新进入，才会读到新存档。",
                    slotIndex + 1, target.getName(), alignNote));
        } catch (Exception e) {
            tmp.delete();
            return new Result(false, "存档导入失败：" + e.getMessage());
        }
    }

    static Result exportSave(ContentResolver cr, File userDir, int slotIndex, Uri dstUri) {
        File src = slotFile(userDir, slotIndex);
        if (!src.isFile() || src.length() == 0) {
            return new Result(false, "槽位 " + (slotIndex + 1) + " 是空的");
        }
        try (InputStream in = new FileInputStream(src); OutputStream out = cr.openOutputStream(dstUri)) {
            if (out == null) return new Result(false, "目标文件写不进去。");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new Result(true, "槽位 " + (slotIndex + 1) + "（" + src.getName() + "）已导出！");
        } catch (Exception e) {
            return new Result(false, "导出失败：" + e.getMessage());
        }
    }

    /* ---------------------------------------------------------------- 文件名扶正 */

    /**
     * saves 目录里"名字不规范"的存档。
     *
     * <p>典型来源：把 PC 的存档用文件管理器 / 微信"保存到手机"塞进目录，遇到同名文件时
     * 系统会自动改名成 "steamcampaign01 (1).sav"，游戏只认标准名，看着就像"导入没生效"。
     * 玩家得手动删掉原文件再把括号去掉 —— 这里把这个动作做成一个按钮。
     */
    static java.util.List<File> straySaves(File userDir) {
        java.util.List<File> out = new java.util.ArrayList<>();
        File[] fs = savesDir(userDir).listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!n.endsWith(".sav")) continue;
            boolean std = false;
            for (String s : SLOT_FILES) if (n.equals(s)) std = true;
            if (std) continue;
            if (n.startsWith("steamcampaign") || n.startsWith("campaign")) out.add(f);
        }
        java.util.Collections.sort(out, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return out;
    }

    /** 把一个不规范命名的存档扶正到指定槽位；槽位原有的存档先备份到 backups/。 */
    static Result adoptStray(File userDir, File stray, int slotIndex) {
        File dir = savesDir(userDir);
        File target = slotFile(userDir, slotIndex);
        try {
            if (target.isFile() && target.length() > 0) {
                File bakDir = new File(dir, "backups");
                bakDir.mkdirs();
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
                copyFile(target, new File(bakDir, target.getName() + ".pre_adopt_" + ts + ".sav"));
                if (!target.delete()) return new Result(false, "槽位里的旧存档删不掉（游戏还开着？）。");
            }
            if (!stray.renameTo(target)) {
                return new Result(false, "改名失败（文件被占用？先完全退出游戏再试）。");
            }
            return new Result(true, "已把 " + stray.getName() + " 扶正为 " + target.getName() + "。");
        } catch (Exception e) {
            return new Result(false, "扶正失败：" + e.getMessage());
        }
    }

    /* ---------------------------------------------------------------- 字节工具 */

    private static boolean isSqlite(byte[] d) {
        byte[] magic = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
        if (d.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) if (d[i] != magic[i]) return false;
        return true;
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[65536];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > limit) return null;
            bo.write(buf, 0, n);
        }
        return bo.toByteArray();
    }

    private static int indexOf(byte[] hay, String needle) {
        return indexOf(hay, needle.getBytes(StandardCharsets.US_ASCII), 0);
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        if (needle.length == 0 || hay.length < needle.length) return -1;
        outer:
        for (int i = Math.max(0, from); i <= hay.length - needle.length; i++) {
            for (int k = 0; k < needle.length; k++) {
                if (hay[i + k] != needle[k]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /**
     * 把 properties 表里 owner_steamid 的值换成移植版用的假 SteamID。
     *
     * <p>SQLite 记录里同一行的 key 和 value 紧挨着（key 后跟 1～2 字节头，再是文本值），
     * 所以从 "owner_steamid" 往后最多看 64 字节就能找到它的值。真 SteamID64 也是 17 位，
     * 等长覆写，不动任何长度字段。返回改了几处。
     */
    private static int patchOwnerSteamId(byte[] d) {
        byte[] key = "owner_steamid".getBytes(StandardCharsets.US_ASCII);
        byte[] id = STEAM_ID.getBytes(StandardCharsets.US_ASCII);
        int hits = 0, from = 0;
        while (true) {
            int i = indexOf(d, key, from);
            if (i < 0) break;
            from = i + key.length;
            int limit = Math.min(d.length - id.length, i + key.length + 64);
            for (int p = i + key.length; p <= limit; p++) {
                if (!isSteamIdAt(d, p)) continue;
                boolean same = true;
                for (int k = 0; k < id.length; k++) if (d[p + k] != id[k]) { same = false; break; }
                if (!same) {
                    System.arraycopy(id, 0, d, p, id.length);
                    hits++;
                }
                break;      // 一个 key 只对应一个值
            }
        }
        return hits;
    }

    /** p 起是不是一个完整的 17 位数字（前一字节不能也是数字，避免切到更长数字中间）。 */
    private static boolean isSteamIdAt(byte[] d, int p) {
        if (p + 17 > d.length) return false;
        if (p > 0 && d[p - 1] >= '0' && d[p - 1] <= '9') return false;
        for (int k = 0; k < 17; k++) {
            byte b = d[p + k];
            if (b < '0' || b > '9') return false;
        }
        return true;
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
