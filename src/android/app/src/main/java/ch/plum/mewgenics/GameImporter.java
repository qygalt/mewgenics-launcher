package ch.plum.mewgenics;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Copies the player's own Mewgenics installation (Steam folder) into the app's storage.
 *
 * The APK carries no game data. The recompiled code was built from Mewgenics.exe of one
 * build (SHA-256 below); the exe image and resources.gpak (about 5.1 GB) come from the
 * player's copy, picked as a folder with the Storage Access Framework. Files already present
 * with the same size are kept, so an interrupted import continues where it stopped.
 *
 * <p>0.4.56 起读取方式做了加固（部分机型系统文件管理器的 SAF 实现不完整，读子目录会失败/给空）：
 * <ul>
 *   <li>列目录出错不再静默当成空：记录到 probe.log，并换最小列集重试；</li>
 *   <li>列不出文件时，按常见 docId（{@code 目录/Mewgenics.exe}、{@code 目录/Mewgenics/...}）
 *       直接探测文件本身；</li>
 *   <li>另提供「直接选文件」入口（多选 exe + gpak），完全绕开目录枚举；</li>
 *   <li>复制按真实读到的字节计进度、失败自动重开流重试 3 次；</li>
 *   <li>系统不报文件大小时不再当成 0：跳过容量校验改为按 5.3 GB 保守估计。</li>
 * </ul>
 */
final class GameImporter {
    /* 游戏本体 2026-12-15 beta 那版（1.2.21765）的 exe 哈希。
     * 换版本时必须同步改这里：不然玩家拿到的新数据包会被「版本不符」挡在门外，
     * 表现是导入直接失败、游戏还停在旧数据上（连模组效果都是旧的）。
     * 1.1.21239 = 4127cd6a…，1.2.21712 = 2817c169…，1.2.21765 = 75fd129b…（22,276,608 B）。 */
    static final String EXE_SHA256 = "75fd129bd50cb7fc056530032f8846166795baed48b3a0a745fc3e1ddb230428";

    private static final String TAG = "MewImport";

    /** 系统不报告大小时的保守需求估计：resources.gpak 约 5.15 GB + exe 22 MB。 */
    private static final long FALLBACK_NEED = 5300L * 1000 * 1000;
    /** 单个文件至少该有多大（挡住「把目录/空内容当文件拷回来」这类坏流）。 */
    private static final long MIN_EXE = 4L << 20;
    private static final long MAX_EXE = 512L << 20;
    private static final long MIN_GPAK = 2L << 30;

    interface Progress { void update(String file, long done, long total, long bytesPerSecond); }

    static final class Result {
        final boolean ok; final String message;
        Result(boolean ok, String message) { this.ok = ok; this.message = message; }
    }

    private final Context ctx;
    private final ContentResolver cr;
    private final File dest;
    private final Progress progress;
    private volatile boolean cancelled;
    private long done, total, t0, lastUi;
    private final byte[] buf = new byte[1 << 20];

    GameImporter(Context ctx, File dest, Progress progress) {
        this.ctx = ctx;
        this.cr = ctx.getContentResolver();
        this.dest = dest;
        this.progress = progress;
    }
    void cancel() { cancelled = true; }

    static boolean wanted(String name) {
        if (name == null) return false;
        String l = name.toLowerCase(Locale.ROOT);
        return l.equals("mewgenics.exe") || l.equals("resources.gpak");
    }

    static boolean installed(File dir) {
        return dir != null
                && new File(dir, "Mewgenics.exe").isFile()
                && new File(dir, "resources.gpak").isFile();
    }

    /**
     * 在 base 及其子目录（最多两层）里找同时含 Mewgenics.exe + resources.gpak 的目录。
     *
     * <p>玩家用解压软件/文件管理器放数据时常常多套一层 {@code Mewgenics/} 或
     * {@code game/}，以前只看最外层会一直显示「尚未导入游戏数据」。
     */
    static File findGameDir(File base) {
        if (base == null) return null;
        if (installed(base)) return base;
        File[] l1;
        try {
            l1 = base.listFiles();
        } catch (Throwable t) {
            return null;
        }
        if (l1 == null) return null;
        int probes = 0;
        for (File c : l1) {
            if (c == null || !c.isDirectory()) continue;
            if (installed(c)) return c;
            if (++probes > 12) continue;           // 别对超大目录做无谓扫描
            File[] l2;
            try {
                l2 = c.listFiles();
            } catch (Throwable t) {
                continue;
            }
            if (l2 == null) continue;
            for (File c2 : l2) {
                if (c2 != null && c2.isDirectory() && installed(c2)) return c2;
            }
        }
        return null;
    }

    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[1 << 16]; int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", x));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    /** 可用空间；个别机型 StatFs 会抛异常，返回 -1 表示「量不到，跳过容量检查」。 */
    static long freeBytes(File dir) {
        try {
            dir.mkdirs();
            return new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        } catch (Throwable t) {
            return -1;
        }
    }

    private void plog(String msg) {
        Log.w(TAG, msg);
        try {
            UiProbe.append(ctx, "[import] " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static final class Doc {
        String id, name; long size = -1; Uri uri;
    }

    // ------------------------------------------------------------ SAF 目录读取

    private static final String[] PROJ = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE };
    private static final String[] PROJ_MIN = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME };

    /** 查询子项：完整列集失败就换最小列集再试；都不行返回 null（由调用方记日志/走探测）。 */
    private Cursor children(Uri tree, String docId) {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try {
            Cursor c = cr.query(uri, PROJ, null, null, null);
            if (c != null) return c;
            plog("child query returned null (full cols) doc=" + docId);
        } catch (Throwable t) {
            plog("child query failed (full cols) doc=" + docId + " : " + t);
        }
        try {
            return cr.query(uri, PROJ_MIN, null, null, null);
        } catch (Throwable t) {
            plog("child query failed (min cols) doc=" + docId + " : " + t);
            return null;
        }
    }

    /** Files directly in the picked folder, or in a sub folder named like the game. */
    private void listDir(Uri tree, String docId, int depth, List<Doc> out, int[] stat) {
        if (stat[0] > 5000) return;
        Cursor c = null;
        try {
            c = children(tree, docId);
            if (c == null) { stat[1]++; return; }
            int ciId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int ciName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int ciMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            int ciSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
            while (c.moveToNext()) {
                stat[0]++;
                if (stat[0] > 5000) break;
                String id = ciId >= 0 ? str(c, ciId) : null;
                String name = ciName >= 0 ? str(c, ciName) : null;
                String mime = ciMime >= 0 ? str(c, ciMime) : null;
                long size = (ciSize >= 0 && !c.isNull(ciSize)) ? c.getLong(ciSize) : -1;
                if (id == null) continue;
                if (name == null) name = "";
                /* 有些 ROM 的最小列集里没有 MIME：把非目标名的条目都当目录试（深度有限），
                   目标名在任意深度出现都收下 —— 宁可多探一层，也不要因此漏掉数据包。 */
                boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)
                        || (mime == null && !wanted(name));
                if (isDir) {
                    if (depth < 3) listDir(tree, id, depth + 1, out, stat);
                } else if (wanted(name)) {
                    Doc d = new Doc();
                    d.id = id; d.name = name; d.size = size;
                    d.uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    out.add(d);
                }
            }
        } catch (Throwable t) {
            stat[1]++;
            plog("listDir failed doc=" + docId + " : " + t);
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String str(Cursor c, int idx) {
        try {
            return c.isNull(idx) ? null : c.getString(idx);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 不靠列目录，按 docId 直接探测单个文件。
     * 有些文件管理器的 SAF 不支持 buildChildDocumentsUriUsingTree，但按完整 docId
     * 查文档/开流是好的 —— 这条路能救回「选完文件夹说缺文件」的机型。
     */
    private Doc probeDoc(Uri tree, String docId, String wantName, int[] stat) {
        Uri u;
        try {
            u = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        } catch (Throwable t) {
            return null;
        }
        try (Cursor c = cr.query(u, PROJ, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ciName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                int ciMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
                int ciSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
                String nm = ciName >= 0 ? str(c, ciName) : null;
                String mime = ciMime >= 0 ? str(c, ciMime) : null;
                long size = (ciSize >= 0 && !c.isNull(ciSize)) ? c.getLong(ciSize) : -1;
                if (nm != null && nm.equalsIgnoreCase(wantName)
                        && !DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    Doc d = new Doc();
                    d.id = docId; d.name = wantName; d.size = size; d.uri = u;
                    stat[2]++;
                    return d;
                }
                return null;   // 查到了但名字对不上（可能是父目录），不算数
            }
        } catch (Throwable t) {
            // 继续试开流
        }
        try (InputStream in = cr.openInputStream(u)) {
            if (in != null) {
                Doc d = new Doc();
                d.id = docId; d.name = wantName; d.size = -1; d.uri = u;
                stat[2]++;
                return d;
            }
        } catch (Throwable t) {
            // 文件不存在或 provider 不支持，放弃
        }
        return null;
    }

    private Doc probeTree(Uri tree, String rootId, String name, int[] stat) {
        String[] subs = { "", "Mewgenics/", "mewgenics/", "Mewgenics/Mewgenics/" };
        for (String sub : subs) {
            String id = rootId + "/" + sub + name;
            Doc d = probeDoc(tree, id, name, stat);
            if (d != null) return d;
            String enc = rootId + "%2F" + sub + name;
            if (!enc.equals(id)) {
                d = probeDoc(tree, enc, name, stat);
                if (d != null) return d;
            }
        }
        return null;
    }

    private static Doc pick(List<Doc> files, String name) {
        for (Doc d : files) {
            if (d.name != null && d.name.equalsIgnoreCase(name)) return d;
        }
        return null;
    }

    // ------------------------------------------------------------ 入口

    Result importTree(Uri tree) {
        try {
            if (tree == null) return new Result(false, "没有拿到文件夹授权，请重新点「导入游戏数据」。");
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            List<Doc> files = new ArrayList<>();
            int[] stat = new int[3];           // listed, failedQueries, probed
            listDir(tree, rootId, 0, files, stat);
            Doc exe = pick(files, "Mewgenics.exe"), gpak = pick(files, "resources.gpak");
            if (exe == null) exe = probeTree(tree, rootId, "Mewgenics.exe", stat);
            if (gpak == null) gpak = probeTree(tree, rootId, "resources.gpak", stat);
            plog("tree doc=" + rootId + " listed=" + stat[0] + " failedQueries=" + stat[1]
                    + " probed=" + stat[2] + " exe=" + (exe != null) + " gpak=" + (gpak != null));
            if (exe == null || gpak == null) {
                String missing = (exe == null && gpak == null) ? "Mewgenics.exe 和 resources.gpak"
                        : (exe == null ? "Mewgenics.exe" : "resources.gpak");
                return new Result(false, "这个文件夹里没读到 " + missing + "（列目录读到 " + stat[0]
                        + " 项，查询失败 " + stat[1] + " 次）。\n\n"
                        + "请确认选的是解压后的 Mewgenics 文件夹（里面直接有这两个文件）。\n"
                        + "如果选对了还是这样，说明这台手机的文件管理器不支持目录读取 —— 请改用"
                        + "「导入游戏数据 → 直接选文件」，把 Mewgenics.exe 和 resources.gpak 两个文件一起选中。");
            }
            return importDocs(exe, gpak);
        } catch (Throwable t) {
            plog("importTree failed: " + t);
            return new Result(false, "导入失败：" + t);
        }
    }

    /** 直接选文件导入：一次多选 Mewgenics.exe + resources.gpak，不依赖目录枚举。 */
    Result importFiles(List<Uri> uris) {
        try {
            if (uris == null || uris.isEmpty()) {
                return new Result(false, "没有选中文件。请一次选中 Mewgenics.exe 和 resources.gpak。");
            }
            List<Doc> docs = new ArrayList<>();
            for (Uri u : uris) {
                if (u != null) docs.add(resolveDoc(u));
            }
            Doc exe = pick(docs, "Mewgenics.exe"), gpak = pick(docs, "resources.gpak");
            StringBuilder names = new StringBuilder();
            for (Doc d : docs) {
                if (names.length() > 0) names.append("、");
                names.append(d.name).append("(").append(d.size).append(")");
            }
            plog("files picked=" + uris.size() + " -> " + names + " exe=" + (exe != null)
                    + " gpak=" + (gpak != null));
            if (exe == null || gpak == null) {
                String missing = (exe == null && gpak == null) ? "Mewgenics.exe 和 resources.gpak"
                        : (exe == null ? "Mewgenics.exe" : "resources.gpak");
                return new Result(false, "选中的文件里没有找到 " + missing + "。\n\n"
                        + "请点「直接选文件」后，在文件选择器里同时勾选 Mewgenics.exe 和 resources.gpak"
                        + "（文件名可能不带 .exe 的后缀，按原文件名选）。\n读到：" + names);
            }
            return importDocs(exe, gpak);
        } catch (Throwable t) {
            plog("importFiles failed: " + t);
            return new Result(false, "导入失败：" + t);
        }
    }

    private Doc resolveDoc(Uri u) {
        Doc d = new Doc();
        d.uri = u;
        d.size = -1;
        d.name = "";
        try (Cursor c = cr.query(u, new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) d.name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) d.size = c.getLong(si);
            }
        } catch (Throwable t) {
            plog("resolveDoc query failed: " + t);
        }
        if (d.name == null) d.name = "";
        d.name = d.name.trim();
        if (d.name.isEmpty()) d.name = nameFromUri(u);
        return d;
    }

    private static String nameFromUri(Uri u) {
        String s;
        try {
            s = u.getLastPathSegment();
        } catch (Throwable t) {
            s = null;
        }
        if (s == null) return "";
        try { s = Uri.decode(s); } catch (Throwable ignored) {}
        int a = Math.max(s.lastIndexOf('/'), s.lastIndexOf(':'));
        if (a >= 0) s = s.substring(a + 1);
        return s;
    }

    // ------------------------------------------------------------ 复制

    private Result importDocs(Doc exe, Doc gpak) {
        try {
            if (!dest.isDirectory() && !dest.mkdirs() && !dest.isDirectory()) {
                return new Result(false, "建不了游戏目录：" + dest.getAbsolutePath());
            }
            Doc[] ds = { exe, gpak };
            total = 0;
            for (Doc d : ds) {
                if (d.size > 0) total += d.size;
            }
            boolean[] have = new boolean[2];
            long need = 0;
            boolean sizeUnknown = false;
            for (int i = 0; i < 2; i++) {
                Doc d = ds[i];
                File f = new File(dest, canonical(d.name));
                long flen = f.isFile() ? f.length() : -1;
                /* 系统报了大小才敢按「同名且同大小」跳过；大小不明（null/-1/0）一律重拷，
                   否则可能把上次半截的旧文件当成已经导好。 */
                have[i] = d.size > 0 && flen == d.size;
                if (!have[i]) {
                    if (d.size > 0) need += d.size;
                    else sizeUnknown = true;
                }
            }
            long free = freeBytes(dest);
            long needCheck = need + (sizeUnknown ? FALLBACK_NEED : 0L);
            if (free > 0 && needCheck > free - (300L << 20)) {
                return new Result(false, String.format(Locale.ROOT,
                        "存储空间不足：还需要%s %.1f GB，现在只剩 %.1f GB。请清理空间后再导入。",
                        sizeUnknown ? "（按数据包约 5.2 GB 估算）" : "",
                        needCheck / 1e9, free / 1e9));
            }
            t0 = System.nanoTime();
            done = 0;
            lastUi = 0;
            for (int i = 0; i < 2; i++) {
                if (cancelled) return new Result(false, "导入已取消。");
                Doc d = ds[i];
                String cn = canonical(d.name);
                File out = new File(dest, cn);
                if (have[i]) {
                    done += out.length();
                    tick(cn);
                    continue;
                }
                /* 先写 .part 并校验，确认没问题再顶替正式文件 —— 坏流/半截文件
                   不会把之前已经导好的数据删掉。 */
                File part = copyToPart(d, out, cn);
                long len = part.length();
                if (i == 0) {
                    if (len < MIN_EXE || len > MAX_EXE) {
                        part.delete();
                        return new Result(false, "Mewgenics.exe 大小不对（" + len
                                + " 字节），文件可能没拷全，请重试或换「选文件夹」方式导入。");
                    }
                    String h = sha256(part);
                    if (!h.equals(EXE_SHA256)) {
                        part.delete();
                        return new Result(false, "这个 Mewgenics.exe 来自另一个游戏版本（SHA-256 " + h.substring(0, 12)
                                + "…），本移植版是从 " + EXE_SHA256.substring(0, 12) + "… 这个版本翻译过来的。");
                    }
                    if (!commit(part, out)) {
                        part.delete();
                        return new Result(false, "无法写入 " + out.getAbsolutePath() + "，请检查存储空间后重试。");
                    }
                } else {
                    if (d.size > 0 && len < d.size) {
                        part.delete();
                        return new Result(false, String.format(Locale.ROOT,
                                "resources.gpak 没拷全：只读到 %.2f GB，应为 %.2f GB。请确认存储空间足够后重试。",
                                len / 1e9, d.size / 1e9));
                    }
                    if (len < MIN_GPAK) {
                        part.delete();
                        return new Result(false, String.format(Locale.ROOT,
                                "resources.gpak 太小（%.2f GB），不像完整的数据包，请确认选的是正确的文件。",
                                len / 1e9));
                    }
                    if (!commit(part, out)) {
                        part.delete();
                        return new Result(false, "无法写入 " + out.getAbsolutePath() + "，请检查存储空间后重试。");
                    }
                }
            }
            long got = new File(dest, "Mewgenics.exe").length()
                    + new File(dest, "resources.gpak").length();
            return new Result(true, String.format(Locale.ROOT, "导入完成：%.2f GB。", got / 1e9));
        } catch (Throwable t) {
            plog("importDocs failed: " + t);
            return new Result(false, "导入失败：" + t);
        }
    }

    private static String canonical(String name) {
        return name.equalsIgnoreCase("Mewgenics.exe") ? "Mewgenics.exe" : "resources.gpak";
    }

    /** 打开系统给的流拷到 .part：失败自动重开流重试（最多 3 次）。返回写好的临时文件。 */
    private File copyToPart(Doc d, File out, String rel) throws IOException {
        File part = new File(out.getPath() + ".part");
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (cancelled) throw new IOException("已取消");
            long base = done;
            try (InputStream raw = cr.openInputStream(d.uri)) {
                if (raw == null) throw new IOException("打不开文件流（系统返回空流）");
                try (InputStream in = new BufferedInputStream(raw, 1 << 20);
                     OutputStream o = new FileOutputStream(part)) {
                    int k;
                    while ((k = in.read(buf)) > 0) {
                        if (cancelled) throw new IOException("已取消");
                        o.write(buf, 0, k);
                        done += k;
                        tick(rel);
                    }
                }
                return part;
            } catch (Exception e) {
                last = e;
                done = base;
                try { part.delete(); } catch (Throwable ignored) {}
                plog("copy " + rel + " attempt " + attempt + "/3 failed: " + e);
                if (cancelled) break;
                if (attempt < 3) {
                    try {
                        Thread.sleep(400L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new IOException("复制 " + rel + " 失败：" + (last == null ? "未知错误" : last.getMessage()), last);
    }

    /** 把校验过的 .part 换成正式文件（个别机型 rename 到已存在文件会失败，先删再改名）。 */
    private static boolean commit(File part, File out) {
        if (part.renameTo(out)) return true;
        try { out.delete(); } catch (Throwable ignored) {}
        return part.renameTo(out);
    }

    private void tick(String rel) {
        long now = System.nanoTime();
        if (lastUi != 0 && now - lastUi < 180_000_000L && done != total) return;
        lastUi = now;
        double s = (now - t0) / 1e9;
        progress.update(rel, done, total, s > 0.5 ? (long) (done / s) : 0);
    }
}
