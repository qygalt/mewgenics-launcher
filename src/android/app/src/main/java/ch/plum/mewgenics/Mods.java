package ch.plum.mewgenics;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模组引擎。
 *
 * 游戏的全部资源都在 resources.gpak 里，格式：
 *
 *     int32 count
 *     repeat: int16 pathLen / path(utf8) / int32 dataLen
 *     data[count]        按条目顺序首尾相接，没有偏移表
 *
 * 长度一变后面所有字节都要挪位，所以原版包不能热切换。配套的
 * modtool/modready.py 会把整个 data/ 段挪到文件末尾，并预先把所有
 * .merge/.patch/.append 条目写进表里（长度 0）。这样一来：
 *
 *     [头部][audio/levels/... 4.79GB][data/ 18MB]
 *
 * 开关 mod 只需要重写「头部 + 末尾 data 段」不到 19MB，秒级完成。
 */
public final class Mods {

    private static final String TAG = "MewMods";

    public interface Progress {
        void step(String msg, float frac);
    }

    public static final class Item {
        public String id, name, author, version, desc;
        public boolean def;
        public String[] files = new String[0];
        /** 互斥组 id（空 = 独立模组）。同一组改的是同一处数据，只能开一个。 */
        public String group = "";
        /** 组内这一档在界面上显示的短名（如「1 次」「×3」）。 */
        public String label = "";

        public boolean inGroup() {
            return group != null && group.length() > 0;
        }

        public String tag() {
            return label != null && label.length() > 0 ? label : name;
        }
    }

    /** 互斥组定义：一组只能选一个，也可以都不选。 */
    public static final class Group {
        public String id = "";
        public String name = "";
    }

    /** 预烘焙好的文件变体表项：mask 的每一位对应 mods[] 里的一个模组。 */
    public static final class Baked {
        public String slug = "";
        public String[] mods = new String[0];
    }

    public static Map<String, Baked> loadBaked(Context c) {
        Map<String, Baked> out = new java.util.HashMap<String, Baked>();
        try {
            JSONObject root = new JSONObject(readAssetText(c.getAssets(), "mods/manifest.json"));
            JSONArray a = root.optJSONArray("baked");
            if (a == null) {
                return out;
            }
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Baked b = new Baked();
                b.slug = o.getString("slug");
                JSONArray mm = o.optJSONArray("mods");
                if (mm != null) {
                    b.mods = new String[mm.length()];
                    for (int k = 0; k < mm.length(); k++) {
                        b.mods[k] = mm.getString(k);
                    }
                }
                out.put(o.getString("path"), b);
            }
        } catch (Throwable t) {
            Log.w(TAG, "baked", t);
        }
        return out;
    }

    public static final class Index {
        public final List<String> paths = new ArrayList<String>();
        /** 路径的原始字节。不能靠 String 回写：包里有些路径不是合法 UTF-8，
         *  解码再编码会变长，头部就对不上了。 */
        public final List<byte[]> rawPaths = new ArrayList<byte[]>();
        public final List<Integer> sizes = new ArrayList<Integer>();
        public final List<Long> offs = new ArrayList<Long>();
        public long headerLen;
        public long fileLen;
        public long dataOff;
        public int dataStart = -1;
        /** data/ 段结束后的第一个条目下标（不含）。原版布局里它不等于条目总数：
         *  data 段后面还有 levels / swfs 等条目，遍历 data 段绝不能走到 paths.size()。 */
        public int dataEnd = -1;
        /** 条目表算出的总长度（头部 + 所有文件），正常应等于 fileLen。 */
        public long calcLen;
        /** data/ 段之后、文件末尾之间无法归属的多余字节（正常为 0）。 */
        public long tailExtra;
        /** data/ 段是否已经贴到文件末尾（mod-ready 布局）。 */
        public boolean ready;
    }

    /**
     * 模组烘焙时那份 data 段的指纹（manifest 的 dataHash）。
     *
     * 原来用 dataOffset 当版本标识是错的：重排布局会把 data 条目挪到条目表末尾，
     * 偏移跟着整段变化（原版 3504174405 / 重排后 5116513522，同一份数据差 1.6 GB），
     * 拿它比对必然误报。指纹只取「227 条的路径和长度」，与位置无关。
     */
    public static String expectedDataHash(Context c) {
        try {
            String t = readAssetText(c.getAssets(), "mods/manifest.json");
            String h = new JSONObject(t).optString("dataHash", "");
            return h == null ? "" : h.trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 本地包 data 段的指纹，算法与 modtool/modready.py 完全一致（CRC32 连续喂入）。 */
    public static String dataFingerprint(Index ix) {
        if (ix == null || ix.dataStart < 0) {
            return "";
        }
        try {
            java.util.zip.CRC32 c = new java.util.zip.CRC32();
            for (int i = ix.dataStart; i < ix.dataEnd; i++) {
                byte[] p = ix.paths.get(i).getBytes("UTF-8");
                c.update(p, 0, p.length);
                c.update('\n');
                byte[] s = String.valueOf(ix.sizes.get(i).intValue()).getBytes("UTF-8");
                c.update(s, 0, s.length);
                c.update('\n');
            }
            return Long.toHexString(c.getValue());
        } catch (Throwable t) {
            return "";
        }
    }

    /** 展示用：模组烘焙时对应的物理 data 段偏移。不要拿它判断版本。 */
    public static long expectedDataOffset(Context c) {
        try {
            String t = readAssetText(c.getAssets(), "mods/manifest.json");
            return new JSONObject(t).optLong("dataOffset", -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 按条目表算出来的逻辑偏移（仅供诊断显示，不能当版本标识）。 */
    public static long logicalDataOffset(Index ix) {
        if (ix == null || ix.dataStart < 0) {
            return -1;
        }
        long off = ix.headerLen;
        for (int i = 0; i < ix.dataStart && i < ix.sizes.size(); i++) {
            off += ix.sizes.get(i).intValue();
        }
        return off;
    }

    /** 包还是原版布局，需要先升级。 */
    public static final class NotReadyException extends IOException {
        public NotReadyException(String m) {
            super(m);
        }
    }

    /** 资源包结构损坏（多半是导入中断或上一次重排被打断），只能重新导入。 */
    public static final class BrokenException extends IOException {
        public BrokenException(String m) {
            super(m);
        }
    }

    private Mods() {
    }

    // ------------------------------------------------------------ 包结构解析

    /** 正常条目路径都是 ASCII、不含换行和花括号；用来识别「表已错乱、读进了 gon 正文」。 */
    private static boolean looksLikePath(String s) {
        int n = s.length();
        if (n == 0 || n > 512) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == '{' || ch == '}') {
                return false;
            }
        }
        return true;
    }

    private static void readHeader(File gpak, Index ix) throws IOException {
        InputStream raw = new FileInputStream(gpak);
        try {
            HeaderReader r = new HeaderReader(raw);
            long headerLen = 4;
            int n;
            try {
                n = r.i32();
            } catch (java.io.EOFException e) {
                throw new BrokenException("资源包头部不完整：连条目数都没读到，请重新导入游戏数据");
            }
            if (n <= 0 || n > 2000000) {
                throw new BrokenException("资源包头部不是有效的条目表（条目数读成 " + n
                        + "），文件可能已损坏，请重新导入游戏数据");
            }
            for (int i = 0; i < n; i++) {
                int pl;
                byte[] pb;
                int sz;
                try {
                    pl = r.u16();
                    pb = new byte[pl];
                    r.bytes(pb);
                    sz = r.i32();
                } catch (java.io.EOFException e) {
                    throw new BrokenException("资源包头部不完整：读到第 " + ix.paths.size()
                            + " 条就没有数据了，请重新导入游戏数据");
                }
                String path = new String(pb, "UTF-8");
                if (!looksLikePath(path)) {
                    throw new BrokenException("资源包条目表在第 " + (i + 1) + " 条处错乱（读到的不是文件名），"
                            + "多半是导入中断或上次重排被打断，请重新导入游戏数据");
                }
                ix.paths.add(path);
                ix.rawPaths.add(pb);
                ix.sizes.add(sz);
                headerLen += 2L + pl + 4L;
            }
            ix.headerLen = headerLen;
        } finally {
            try {
                raw.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 头部顺序读：一次 64 KB 缓冲，少走逐字节的流调用。
     * 个别机型 FUSE 返回短读（甚至临时返回 0）也能继续读完，不丢数据。
     */
    private static final class HeaderReader {
        private final InputStream in;
        private final byte[] buf = new byte[1 << 16];
        private int pos, len;

        HeaderReader(InputStream in) {
            this.in = in;
        }

        private boolean fill(int need) throws IOException {
            if (len - pos >= need) return true;
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, len - pos);
                len -= pos;
                pos = 0;
            }
            while (len < need) {
                int want = Math.max(need - len, 8192);
                int n = in.read(buf, len, Math.min(buf.length - len, want));
                if (n < 0) return false;
                if (n == 0) {
                    int b = in.read();
                    if (b < 0) return false;
                    buf[len++] = (byte) b;
                } else {
                    len += n;
                }
            }
            return true;
        }

        int i32() throws IOException {
            if (!fill(4)) throw new java.io.EOFException();
            int v = (buf[pos] & 0xFF)
                    | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16)
                    | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        int u16() throws IOException {
            if (!fill(2)) throw new java.io.EOFException();
            int v = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8);
            pos += 2;
            return v;
        }

        void bytes(byte[] dst) throws IOException {
            int off = 0, n = dst.length;
            while (n > 0) {
                if (len - pos == 0 && !fill(1)) throw new java.io.EOFException();
                int k = Math.min(n, len - pos);
                System.arraycopy(buf, pos, dst, off, k);
                pos += k;
                off += k;
                n -= k;
            }
        }
    }

    /**
     * 资源包条目表读取。
     *
     * <p>0.4.56 加固：先确认文件存在且非空；头部用一块 64 KB 缓冲顺序读（不再逐字节走流），
     * 短读/偶发 0 字节返回会继续读完；整段读取失败自动重开流重试一次（个别机型 FUSE 偶发
     * 读失败）。结构错误（条目表错乱、长度对不上）仍直接抛 BrokenException，重试无意义。
     */
    public static Index readIndex(File gpak) throws IOException {
        if (!gpak.isFile()) {
            throw new BrokenException("资源包不存在：" + gpak.getAbsolutePath() + "，请重新导入游戏数据");
        }
        IOException last = null;
        Index ix = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            ix = new Index();
            ix.fileLen = gpak.length();
            if (ix.fileLen <= 0) {
                throw new BrokenException("资源包是空的（0 字节）或读不到，请重新导入游戏数据");
            }
            try {
                readHeader(gpak, ix);
                last = null;
                break;
            } catch (BrokenException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            }
        }
        if (last != null) {
            throw new IOException("读取资源包失败（" + last.getMessage()
                    + "），请重试；仍失败请重新导入游戏数据", last);
        }
        long headerLen = ix.headerLen;
        long o = headerLen;
        long sum = 0;
        for (int i = 0; i < ix.paths.size(); i++) {
            int sz = ix.sizes.get(i);
            if (sz < 0) {
                throw new BrokenException("资源包条目长度异常：" + ix.paths.get(i) + " = " + sz
                        + "，条目表已错乱，请重新导入游戏数据");
            }
            ix.offs.add(o);
            o += sz;
            sum += sz;
        }
        ix.calcLen = o;
        long diff = ix.fileLen - o;
        if (diff < 0) {
            throw new BrokenException("资源包不完整：按条目表应有 " + o + " 字节（头部 " + headerLen
                    + " + 数据 " + sum + "），文件实际只有 " + ix.fileLen + " 字节，缺 "
                    + (-diff) + " 字节。多半是导入时拷贝中断过，请重新导入游戏数据。");
        }
        if (diff > 8L * 1024 * 1024) {
            throw new BrokenException("资源包尾部多出 " + diff + " 字节无法识别。条目 "
                    + ix.paths.size() + " 个 · 头部 " + headerLen + " 字节 · 数据 " + sum
                    + " 字节 · 文件实际 " + ix.fileLen + " 字节。");
        }
        // 少量尾部字节（对齐填充之类）不属于任何条目，单独记下来，后面写回时原样保留
        ix.tailExtra = diff;
        // 找 data/ 段
        int first = -1;
        for (int i = 0; i < ix.paths.size(); i++) {
            if (ix.paths.get(i).startsWith("data/")) {
                first = i;
                break;
            }
        }
        if (first >= 0) {
            // data 条目不连续时无法按「一段连续字节」处理，dataEnd 只取第一段连续区间
            int end = first;
            while (end < ix.paths.size() && ix.paths.get(end).startsWith("data/")) {
                end++;
            }
            boolean contiguous = countData(ix) == end - first;
            ix.dataStart = first;
            ix.dataEnd = contiguous ? end : first;
            ix.dataOff = ix.offs.get(first);
            ix.ready = contiguous && end == ix.paths.size()
                    && ix.dataOff + dataSize(ix) + ix.tailExtra == ix.fileLen;
        }
        return ix;
    }

    /**
     * data 段内容自检：文本类文件不该出现 NUL 字节或成片的控制字符。
     *
     * 早期版本「原地倒序搬 5 GB」被打断过，那种包可能条目表看着完全正常、长度也对，
     * 但 data 段的字节其实是错位的（一部分是别的文件内容）。长度校验查不出来，
     * 游戏一读就崩。这里按内容特征兜一层，异常就提示重新导入。
     *
     * @return null 表示正常，否则是给用户看的说明
     */
    public static String checkData(File gpak, Index ix) {
        if (ix.dataStart < 0) {
            return null;
        }
        int bad = 0;
        StringBuilder names = new StringBuilder();
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(gpak, "r");
            byte[] buf = new byte[8192];
            for (int i = ix.dataStart; i < ix.paths.size(); i++) {
                String path = ix.paths.get(i);
                if (!isTextPath(path)) {
                    continue;
                }
                int sz = ix.sizes.get(i);
                if (sz <= 0) {
                    continue;
                }
                int n = Math.min(buf.length, sz);
                raf.seek(ix.offs.get(i));
                raf.readFully(buf, 0, n);
                if (!looksLikeText(buf, n)) {
                    bad++;
                    if (bad <= 3) {
                        names.append(names.length() == 0 ? "" : "、").append(path);
                    }
                }
            }
        } catch (Throwable t) {
            return "无法检查资源包内容：" + t.getMessage();
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (bad == 0) {
            return null;
        }
        return "data 段有 " + bad + " 个文本文件内容异常（" + names
                + "…），资源包很可能是以前中断搬移时损坏的，请重新导入游戏数据";
    }

    private static boolean isTextPath(String path) {
        String p = path.toLowerCase(java.util.Locale.US);
        return p.endsWith(".gon") || p.endsWith(".csv") || p.endsWith(".txt")
                || p.endsWith(".json") || p.endsWith(".xml") || p.endsWith(".ini")
                || p.endsWith(".lua") || p.endsWith(".md") || p.endsWith(".cfg");
    }

    private static boolean looksLikeText(byte[] b, int n) {
        if (n <= 0) {
            return false;
        }
        int ctrl = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) {
                return false;
            }
            if (c < 0x09 || (c > 0x0D && c < 0x20)) {
                ctrl++;
            }
        }
        return ctrl * 100 <= n; // 控制字符不超过 1%
    }

    private static int countData(Index ix) {        int c = 0;
        for (int i = 0; i < ix.paths.size(); i++) {
            if (ix.paths.get(i).startsWith("data/")) {
                c++;
            }
        }
        return c;
    }

    private static long dataSize(Index ix) {
        long s = 0;
        for (int i = 0; i < ix.paths.size(); i++) {
            if (ix.paths.get(i).startsWith("data/")) {
                s += ix.sizes.get(i);
            }
        }
        return s;
    }

    // -------------------------------------------------------------- 模组清单

    public static List<Item> load(Context c) {
        List<Item> out = new ArrayList<Item>();
        try {
            String s = readAssetText(c.getAssets(), "mods/manifest.json");
            JSONObject root = new JSONObject(s);
            JSONArray arr = root.getJSONArray("mods");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Item it = new Item();
                it.id = o.getString("id");
                it.name = o.optString("name", it.id);
                it.author = o.optString("author", "");
                it.version = o.optString("version", "");
                it.desc = o.optString("desc", "");
                it.def = o.optBoolean("default", true);
                it.group = o.optString("group", "");
                it.label = o.optString("label", "");
                JSONArray fs = o.optJSONArray("files");
                if (fs != null) {
                    it.files = new String[fs.length()];
                    for (int k = 0; k < fs.length(); k++) {
                        it.files[k] = fs.getJSONObject(k).getString("path");
                    }
                }
                out.add(it);
            }
        } catch (Throwable t) {
            Log.w(TAG, "load manifest", t);
        }
        return out;
    }

    /** 互斥组：id -> 显示名。清单里没写 groups 时，组名直接用 id。 */
    public static Map<String, String> loadGroups(Context c) {
        Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        try {
            JSONObject root = new JSONObject(readAssetText(c.getAssets(), "mods/manifest.json"));
            JSONArray a = root.optJSONArray("groups");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    String id = o.getString("id");
                    out.put(id, o.optString("name", id));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "groups", t);
        }
        return out;
    }

    /** 包内新增条目（原版包里不存在、由 modready 预先写进条目表的路径）。 */
    public static List<String> newPaths(Context c) {
        List<String> out = new ArrayList<String>();
        try {
            JSONObject root = new JSONObject(readAssetText(c.getAssets(), "mods/manifest.json"));
            JSONArray a = root.optJSONArray("newPaths");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    Object o = a.get(i);
                    if (o instanceof JSONObject) {
                        out.add(((JSONObject) o).optString("path"));
                    } else {
                        out.add(String.valueOf(o));
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "newPaths", t);
        }
        return out;
    }

    /** 新增整文件（原版 gpak 里没有的 data/ 文件）：path -> 提供它的 mod id。
     *  manifest 的 newPaths 每项是 {"path": "...", "mod": "..."}。 */
    public static Map<String, String> loadNewFiles(Context c) {
        Map<String, String> out = new java.util.HashMap<String, String>();
        try {
            JSONObject root = new JSONObject(readAssetText(c.getAssets(), "mods/manifest.json"));
            JSONArray a = root.optJSONArray("newPaths");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    String path = o.optString("path");
                    String mod = o.optString("mod");
                    if (path.length() > 0 && mod.length() > 0) {
                        out.put(path, mod);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "loadNewFiles", t);
        }
        return out;
    }

    // ---------------------------------------------------------------- 应用

    /** 把选中的 mod 写进 gpak（重写头部 + 末尾 data 段）。 */
    public static void apply(Context c, File gpak, List<Item> mods, boolean[] on, Progress p)
            throws IOException {
        Index ix = readIndex(gpak);
        if (!ix.ready) {
            throw new NotReadyException("资源包还是原版布局，需要先升级");
        }
        // 旧版启动器把修好的 shader 当松散文件写进游戏目录，现在修复直接进了
        // 资源包。松散文件优先级更高，留着会一直挡住包里的版本，先清掉。
        dropOldFixShader(gpak.getParentFile());
        if (ix.dataStart < 0) {
            throw new IOException("资源包里没有 data/ 段");
        }
        Map<String, Baked> baked = loadBaked(c);
        java.util.HashMap<String, Integer> slot = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < mods.size(); i++) {
            slot.put(mods.get(i).id, Integer.valueOf(i));
        }
        Report r = new Report(p);
        r.step("读取资源包", 0.05f);

        long dataLen = ix.fileLen - ix.tailExtra - ix.dataOff;
        if (dataLen > 64L * 1024 * 1024) {
            throw new IOException("data 段异常大: " + dataLen);
        }
        RandomAccessFile raf = new RandomAccessFile(gpak, "rw");
        byte[] old = new byte[(int) dataLen];
        byte[] tail = new byte[(int) ix.tailExtra];
        try {
            raf.seek(ix.dataOff);
            raf.readFully(old);
            if (tail.length > 0) {
                raf.seek(ix.dataOff + dataLen);
                raf.readFully(tail);
            }
            r.step("整理模组文件", 0.25f);

            ByteArrayOutputStream body = new ByteArrayOutputStream((int) dataLen + 65536);
            int[] newSize = new int[ix.paths.size()];
            long oldOff = 0;
            for (int i = ix.dataStart; i < ix.dataEnd; i++) {
                String path = ix.paths.get(i);
                byte[] data = content(c, path, mods, on, old, oldOff, ix.sizes.get(i), baked, slot);
                oldOff += ix.sizes.get(i);
                body.write(data);
                newSize[i] = data.length;
            }
            byte[] out = body.toByteArray();
            r.step("写入资源包", 0.6f);

            byte[] hdr = buildHeader(ix, newSize, ix.headerLen);
            if (hdr.length != ix.headerLen) {
                throw new IOException("头部长度异常 " + hdr.length + " != " + ix.headerLen);
            }
            raf.seek(0);
            raf.write(hdr);
            raf.seek(ix.dataOff);
            raf.write(out);
            if (tail.length > 0) {
                raf.write(tail);
            }
            raf.setLength(ix.dataOff + out.length + tail.length);
            r.step("校验写入结果", 0.92f);
            // 写完立刻读回来自检一遍：长度、结构、data 段内容是否还是合法文本。
            // 任何一项不对就抛出去，外层 catch 会把旧 data 段写回来。
            Index chk = readIndex(gpak);
            if (!chk.ready) {
                throw new IOException("写入后资源包结构不自洽（data 段没落在末尾），已回滚");
            }
            String dataBad = checkData(gpak, chk);
            if (dataBad != null) {
                throw new IOException("写入后自检失败：" + dataBad + "，已回滚");
            }
            r.step("完成", 1f);
        } catch (IOException e) {
            try {
                raf.seek(ix.dataOff);
                raf.write(old);
                if (tail.length > 0) {
                    raf.write(tail);
                }
                raf.setLength(ix.fileLen);
            } catch (Throwable ignored) {
            }
            throw e;
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 把原版包一次性改造成 mod-ready 布局（原地完成，不需要额外空间）。
     *
     *   [头部][A 3.5G][data 18M][B 1.6G]  ->  [头部][A][B][data]
     *
     * 头部一个字节都不改、也不新增条目，所以 A 完全不用动，只把 B 往前挪一个
     * data 段的长度，再把 data 写进尾部腾出的空洞。文件总长度不变，额外磁盘只
     * 占一份 data 段备份（约 18MB）。
     *
     * 中途被打断也能接着做：
     *  · .dseg 里存着完整的 data 段 + 原文件长度 + 已搬字节数（每块落盘一次）；
     *  · 先看「文件末尾那段」的 CRC 是否等于备份的 CRC —— 相等说明 data 已就位；
     *  · 否则从记录的偏移接着搬，永远不回头，所以不会读到被自己覆盖过的源数据。
     */
    public static void upgrade(Context c, File gpak, Progress p) throws IOException {
        Index ix = readIndex(gpak);
        if (ix.ready) {
            cleanSide(gpak);
            return;
        }
        if (ix.dataStart < 0) {
            throw new IOException("这不是 Mewgenics 的资源包（没有 data/ 段）");
        }
        long dLen = dataSize(ix);
        if (dLen <= 0 || dLen > 256L * 1024 * 1024) {
            throw new IOException("data 段大小异常: " + dLen);
        }
        // data 条目必须是一整段连续的，否则「按条目顺序排列数据」这个前提就不成立
        int lastData = ix.paths.size() - 1;
        while (lastData >= 0 && !ix.paths.get(lastData).startsWith("data/")) {
            lastData--;
        }
        if (lastData - ix.dataStart + 1 != countData(ix)) {
            throw new BrokenException("资源包里的 data 条目不是连续的一段，无法安全重排，请重新导入游戏数据");
        }
        long tailStart = ix.dataOff + dLen;
        // data 段之后还有多少字节（要前移的 B），以及 data 段最终落点
        long bLen = ix.fileLen - ix.tailExtra - tailStart;
        if (bLen < 0) {
            throw new BrokenException("资源包结构与条目表对不上（data 段越过文件末尾），请重新导入游戏数据");
        }
        long dataAtEnd = ix.dataOff + bLen;
        Report r = new Report(p);

        File dir = gpak.getAbsoluteFile().getParentFile();
        File seg = new File(dir, gpak.getName() + ".dseg");
        // 清掉旧版本可能残留的整包副本（失败时可能留下 5 GB 垃圾）
        File stale = new File(dir, gpak.getName() + ".new");
        if (stale.isFile()) {
            Log.w(TAG, "清理残留 " + stale.getName() + " " + stale.length());
            stale.delete();
        }

        r.step("检查资源包", 0.01f);
        boolean tailDone = false;
        long prog = 0;
        boolean backed = segValid(seg, ix.fileLen, (int) dLen);
        if (backed) {
            tailDone = crcOf(gpak, dataAtEnd, (int) dLen) == crcOf(seg, 0, (int) dLen);
            if (!tailDone) {
                prog = segProgress(seg, (int) dLen);
                if (prog < 0) {
                    // 旧版备份没有进度记录：只有在「一个字节都没搬」时才敢重来
                    if (crcOf(gpak, ix.dataOff, (int) dLen) == crcOf(seg, 0, (int) dLen)) {
                        prog = 0;
                        setSegProgress(seg, (int) dLen, 0);
                    } else {
                        throw new BrokenException("上次重排被打断，资源包无法就地修复，请重新导入游戏数据");
                    }
                }
            }
        }

        if (tailDone) {
            Log.w(TAG, "从断点继续：data 段已在末尾，只补条目表");
            r.step("补写条目表", 0.9f);
        } else {
            if (!backed) {
                // 没有备份就得从原位读 data 段。先确认那个位置真的是 data 段，
                // 万一上次重排已经把 B 挪过去、备份又被删了，宁可拒绝也不能写坏。
                if (!looksLikeDataSeg(gpak, ix, ix.dataOff)) {
                    throw new BrokenException("资源包里 data 段的位置对不上（上次重排被打断且备份已丢失），"
                            + "只能重新导入游戏数据");
                }
                backupSeg(gpak, ix.dataOff, (int) dLen, seg, ix.fileLen, r);
            }
            moveB(gpak, seg, ix.dataOff, tailStart, bLen, dLen, prog, r);
            writeBackSeg(seg, gpak, dataAtEnd, (int) dLen, r);
        }
        // 条目表只是换个顺序（非 data 在前、data 在后），条目不增删，长度必然不变
        byte[] hdr = reorderedHeader(ix);
        RandomAccessFile hf = new RandomAccessFile(gpak, "rw");
        try {
            hf.seek(0);
            hf.write(hdr);
        } finally {
            try {
                hf.close();
            } catch (Throwable ignored) {
            }
        }
        r.step("更新条目表", 0.995f);
        finishUp(gpak);
        seg.delete();
        r.step("完成", 1f);
    }

    /** 段内容的 CRC32；迁移过程中靠它判断 data 段是不是已经落到末尾了。 */
    private static long crcOf(File f, long off, int len) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            java.util.zip.CRC32 c = new java.util.zip.CRC32();
            byte[] buf = new byte[1 << 20];
            raf.seek(off);
            int done = 0;
            while (done < len) {
                int n = Math.min(buf.length, len - done);
                raf.readFully(buf, 0, n);
                c.update(buf, 0, n);
                done += n;
            }
            return c.getValue();
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 已经就绪时清掉可能残留的中间文件。 */
    private static void cleanSide(File gpak) {
        File dir = gpak.getAbsoluteFile().getParentFile();
        File[] fs = {new File(dir, gpak.getName() + ".dseg"),
                new File(dir, gpak.getName() + ".mig"),
                new File(dir, gpak.getName() + ".new")};
        for (int i = 0; i < fs.length; i++) {
            if (fs[i].isFile()) {
                fs[i].delete();
            }
        }
    }

    private static byte[] reorderedHeader(Index ix) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream((int) ix.headerLen);
        writeI32(b, ix.paths.size());
        for (int i = 0; i < ix.paths.size(); i++) {
            if (ix.paths.get(i).startsWith("data/")) {
                continue;
            }
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, ix.sizes.get(i));
        }
        for (int i = 0; i < ix.paths.size(); i++) {
            if (!ix.paths.get(i).startsWith("data/")) {
                continue;
            }
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, ix.sizes.get(i));
        }
        byte[] out = b.toByteArray();
        if (out.length != ix.headerLen) {
            throw new IOException("条目表重排后长度异常 " + out.length + " != " + ix.headerLen);
        }
        return out;
    }

    /** 重排完再读一次，确认真的就绪了。 */
    private static void finishUp(File gpak) throws IOException {
        Index chk = readIndex(gpak);
        if (!chk.ready) {
            throw new IOException("重排后校验未通过（data 段没有落到末尾），请再点一次重试");
        }
    }

    /** 备份文件 = [data 段][原文件长度 int64][已搬字节 int64]；旧版少最后 8 字节。 */
    private static boolean segValid(File seg, long oldLen, int dLen) {
        if (!seg.isFile()) {
            return false;
        }
        long n = seg.length();
        if (n != dLen + 8L && n != dLen + 16L) {
            return false;
        }
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile(seg, "r");
            f.seek(dLen);
            return f.readLong() == oldLen;
        } catch (Throwable t) {
            return false;
        } finally {
            if (f != null) {
                try {
                    f.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 读已搬字节数；旧版备份没有这一段，返回 -1。 */
    private static long segProgress(File seg, int dLen) {
        if (seg.length() != dLen + 16L) {
            return -1;
        }
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile(seg, "r");
            f.seek(dLen + 8L);
            return f.readLong();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (f != null) {
                try {
                    f.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void setSegProgress(File seg, int dLen, long done) throws IOException {
        RandomAccessFile f = new RandomAccessFile(seg, "rw");
        try {
            f.seek(dLen + 8L);
            f.writeLong(done);
            f.getFD().sync();
        } finally {
            try {
                f.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 粗略确认 base 处确实是 data 段：数据段里全是 .gon/.csv 这类文本文件，
     * 开头的字节应该是可打印字符（csv 带 BOM 另算）。抽前 4 个看。
     */
    private static boolean looksLikeDataSeg(File gpak, Index ix, long base) {
        long off = 0;
        int checked = 0;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(gpak, "r");
            byte[] h = new byte[8];
            for (int i = ix.dataStart; i < ix.paths.size() && checked < 4; i++) {
                String p = ix.paths.get(i);
                if (!p.startsWith("data/")) {
                    continue;
                }
                int sz = ix.sizes.get(i);
                if (p.endsWith(".csv") || p.endsWith(".gon") || p.endsWith(".txt")) {
                    raf.seek(base + off);
                    if (raf.read(h) < 4) {
                        return false;
                    }
                    int c = h[0] & 0xFF;
                    if (c != 0xEF && c != '\n' && c != '\r' && c != '\t' && (c < 0x20 || c > 0x7E)) {
                        return false;
                    }
                    checked++;
                }
                off += sz;
            }
            return checked > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 把 data 段备份成小文件，顺便记下原文件长度做校验。 */
    private static void backupSeg(File gpak, long off, int len, File seg, long oldLen, Report r)
            throws IOException {
        RandomAccessFile raf = new RandomAccessFile(gpak, "r");
        FileOutputStream fos = new FileOutputStream(seg);
        boolean ok = false;
        try {
            byte[] buf = new byte[1 << 20];
            raf.seek(off);
            int done = 0;
            while (done < len) {
                int n = Math.min(buf.length, len - done);
                raf.readFully(buf, 0, n);
                fos.write(buf, 0, n);
                done += n;
                r.step("备份数据段", 0.02f + 0.06f * ((float) done / (float) len));
            }
            fos.flush();
            fos.getFD().sync();
            fos.close();
            fos = null;
            ok = true;
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
            if (!ok) {
                seg.delete();
            }
        }
        RandomAccessFile m = new RandomAccessFile(seg, "rw");
        try {
            m.seek(len);
            m.writeLong(oldLen);
            m.writeLong(0L);
            m.getFD().sync();
        } finally {
            try {
                m.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 把 [src, src+len) 前移到 dst（dst < src），从 done 处接着做。
     *
     * 每块长度不超过 data 段长度，所以写指针永远追不上读指针：块 k 的源数据
     * 只会被 k 之后的块覆盖，记录过 done 之后从 done 重来一定读到原始数据。
     * 每块写完立刻 fsync 并记下进度，断电也能接上。
     */
    private static void moveB(File gpak, File seg, long dst, long src, long len, long dLen,
                              long done, Report r) throws IOException {
        if (len <= 0) {
            return;
        }
        if (done < 0 || done > len) {
            done = 0;
        }
        RandomAccessFile raf = new RandomAccessFile(gpak, "rw");
        try {
            int cap = (int) Math.min(8L << 20, Math.max(1L, dLen));
            byte[] buf = new byte[cap];
            while (done < len) {
                int n = (int) Math.min(buf.length, len - done);
                raf.seek(src + done);
                raf.readFully(buf, 0, n);
                raf.seek(dst + done);
                raf.write(buf, 0, n);
                raf.getFD().sync();
                done += n;
                setSegProgress(seg, (int) dLen, done);
                r.step("搬移数据段", 0.1f + 0.78f * ((float) done / (float) len));
            }
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeBackSeg(File seg, File gpak, long at, int dLen, Report r)
            throws IOException {
        RandomAccessFile s = new RandomAccessFile(seg, "r");
        RandomAccessFile raf = new RandomAccessFile(gpak, "rw");
        try {
            long len = dLen;
            byte[] buf = new byte[1 << 20];
            long done = 0;
            raf.seek(at);
            while (done < len) {
                int n = (int) Math.min(buf.length, len - done);
                s.readFully(buf, 0, n);
                raf.write(buf, 0, n);
                done += n;
                r.step("写回数据段", 0.9f + 0.09f * ((float) done / (float) Math.max(1L, len)));
            }
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------- 松散文件（不动资源包）

    /**
     * 把模组结果写成「松散文件」：直接落在 gameDir/data/... 下，一个字节都不碰
     * resources.gpak。
     *
     * 引擎读资源时先看真实文件、再回落到 gpak（PC 版就是这么装 mod 的），所以
     * 覆盖同路径的松散文件即可生效；不需要改包结构，也就不会把游戏改崩。
     *
     * @return 给用户看的摘要
     */
    public static String writeLoose(Context c, File gameDir, File gpak, List<Item> mods,
                                    boolean[] on, Progress p) throws IOException {
        Index ix = readIndex(gpak);
        if (ix.dataStart < 0) {
            throw new IOException("资源包里没有 data/ 段");
        }
        long dLen = dataSize(ix);
        if (dLen <= 0 || dLen > 64L * 1024 * 1024) {
            throw new IOException("data 段大小异常: " + dLen);
        }
        // 条目表里 data 段的长度必须和实际连续区间对得上，否则后面按偏移切片会错位
        long segSum = 0;
        for (int i = ix.dataStart; i < ix.dataEnd; i++) {
            segSum += ix.sizes.get(i);
        }
        if (segSum != dLen) {
            throw new BrokenException("资源包 data 段长度对不上（条目表 " + segSum + "，实际 "
                    + dLen + "），请重新导入游戏数据");
        }
        Map<String, Baked> baked = loadBaked(c);
        java.util.HashMap<String, Integer> slot = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < mods.size(); i++) {
            slot.put(mods.get(i).id, Integer.valueOf(i));
        }
        Report r = new Report(p);
        r.step("读取资源包", 0.05f);
        byte[] old = new byte[(int) dLen];
        RandomAccessFile raf = new RandomAccessFile(gpak, "r");
        try {
            raf.seek(ix.dataOff);
            raf.readFully(old);
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
        r.step("整理模组文件", 0.25f);

        List<String> wrote = new ArrayList<String>();
        long total = 0;
        long oldOff = 0;
        int changedFiles = 0;
        boolean walletWant = false;
        boolean anyOn = false;
        if (on != null) {
            for (int i = 0; i < on.length; i++) {
                if (on[i]) {
                    anyOn = true;
                }
            }
        }
        if (!anyOn) {
            // 一个模组都不开：把松散文件整棵删掉，回到完全原版。
            int n = clearLoose(gameDir, ix);
            // 包内那份也要退回去，否则关掉「更大的钱包」以后钱包还是 999。
            patchWalletInGpak(gpak, false);
            r.step("完成", 1f);
            return "已清空 " + n + " 个模组文件，游戏回到完全原版";
        }
        // 先把「将写入哪些文件」落盘，再动手写。上次写一半被打断时，
        // 清单里没有记录，之后就没法把残留文件清干净。
        List<String> all = new ArrayList<String>();
        for (int i = ix.dataStart; i < ix.dataEnd; i++) {
            all.add(ix.paths.get(i));
        }
        saveList(gameDir, all);
        // 全量铺开 data/ 目录：游戏有可能按目录枚举文件，残缺目录会被当成
        // 「这些东西不存在」。227 个文件一共 18 MB，一并写出来最稳。
        for (int i = ix.dataStart; i < ix.dataEnd; i++) {
            String path = ix.paths.get(i);
            int sz = ix.sizes.get(i);
            byte[] data = content(c, path, mods, on, old, oldOff, sz, baked, slot);
            boolean diff = !sameBytes(old, (int) oldOff, data);
            oldOff += sz;
            File dst = new File(gameDir, path);
            mkParents(dst);
            writeFile(dst, data);
            wrote.add(path);
            total += data.length;
            if (diff) {
                changedFiles++;
            }
            if (WALLET_PATH.equals(path)) {
                byte[] m = "wallet_size 999".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                walletWant = indexOf(data, m, 0, data.length) >= 0;
            }
            if (wrote.size() % 8 == 0) {
                r.step("写入模组文件 " + wrote.size() + " 个", 0.3f + 0.5f * ((float) oldOff / (float) dLen));
            }
        }
        r.step("写入模组文件", 0.85f);
        // 松散文件写完之后，把钱包上限**同时**等长改进资源包：数据文件到底读哪一份
        // 从来没有被证实过，两条路都写就不必赌（见 patchWalletInGpak 的说明）。
        patchWalletInGpak(gpak, walletWant);

        // 新增整文件（原版 gpak 里没有的 data/ 文件）：只有提供它的 mod 开启时才写，
        // 关掉后靠 removeStale 按 wrote 清单清掉。游戏按目录枚举 data/，新增文件能被加载。
        Map<String, String> newFiles = loadNewFiles(c);
        for (Map.Entry<String, String> e : newFiles.entrySet()) {
            String path = e.getKey();
            String mid = e.getValue();
            Integer mi = slot.get(mid);
            if (mi == null || on == null || mi.intValue() >= on.length || !on[mi.intValue()]) {
                continue;
            }
            byte[] data = readAssetQuiet(c.getAssets(), "mods/" + mid + "/" + path);
            if (data == null) {
                continue;
            }
            File dst = new File(gameDir, path);
            mkParents(dst);
            writeFile(dst, data);
            wrote.add(path);
            total += data.length;
            changedFiles++;
        }

        String bad = checkLoose(gameDir, wrote);
        if (bad != null) {
            // 已经写进去的坏文件必须清掉，否则游戏照样会崩在同一个地方
            clearLoose(gameDir, ix);
            throw new IOException("模组文件自检失败：" + bad + "，已清空本次写入");
        }
        int removed = removeStale(gameDir, wrote);
        saveList(gameDir, wrote);
        r.step("完成", 1f);
        String note = walletNote(gameDir);
        return "已写入 " + wrote.size() + " 个文件（" + ((total + 512) / 1024) + " KB，"
                + changedFiles + " 个被模组修改）"
                + (removed > 0 ? "，清掉 " + removed + " 个旧文件" : "") + note;
    }

    /**
     * 应用完模组后读回 data/difficulties.gon 的钱包上限，写进日志并显示在提示里。
     *
     * 「更大的钱包到底进去了没」这个问题，唯一可信的答案就是磁盘上那个文件的真实
     * 字节。以前只验证了烘焙产物（assets 里的 bin），产物对、文件却没更新，玩家
     * 只能靠游戏里捡到 99 才发现。现在应用完直接把实际值报出来。
     */
    private static String walletNote(File gameDir) {
        java.io.FileInputStream in = null;
        try {
            File f = new File(gameDir, "data/difficulties.gon");
            if (!f.isFile()) {
                return "";
            }
            int len = (int) Math.min(f.length(), 65536L);
            byte[] b = new byte[len];
            in = new java.io.FileInputStream(f);
            int n = 0;
            while (n < len) {
                int k = in.read(b, n, len - n);
                if (k <= 0) {
                    break;
                }
                n += k;
            }
            String t = new String(b, 0, n, "UTF-8");
            int i = t.indexOf("wallet_size");
            if (i < 0) {
                Log.w(TAG, "wallet: data/difficulties.gon 里没有 wallet_size");
                return "";
            }
            int j = i + "wallet_size".length();
            while (j < t.length() && (t.charAt(j) == ' ' || t.charAt(j) == '\t')) {
                j++;
            }
            int e = j;
            while (e < t.length() && t.charAt(e) >= '0' && t.charAt(e) <= '9') {
                e++;
            }
            String v = t.substring(j, e);
            Log.i(TAG, "wallet check: data/difficulties.gon wallet_size = " + v);
            return "\n钱包上限 " + v;
        } catch (Throwable t) {
            Log.w(TAG, "wallet check", t);
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 清理旧版本留下的噪点修复 shader（v36/v37 写进 gameDir 的松散文件）。
     *
     * 这个文件现在直接在资源包里改掉了，留着会挡住包里的版本：引擎是
     * 「真实文件优先」，松散文件旧了就一直是旧的。所以应用模组时顺手删掉。
     */
    private static void dropOldFixShader(File gameDir) {
        if (gameDir == null) {
            return;
        }
        try {
            File f = new File(gameDir, "shaders/noise_and_vignette.shader");
            if (f.isFile()) {
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** gameDir 下已经存在的松散模组文件数量（清单 + 资源包里 data 段的条目都算）。 */
    public static int looseFiles(File gameDir, Index ix) {
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        int n = 0;
        for (String s : readList(gameDir)) {
            if (seen.add(s) && new File(gameDir, s).isFile()) {
                n++;
            }
        }
        if (ix != null && ix.dataStart >= 0) {
            for (int i = ix.dataStart; i < ix.dataEnd; i++) {
                String s = ix.paths.get(i);
                if (seen.add(s) && new File(gameDir, s).isFile()) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * 清掉所有松散模组文件，资源包不动。
     *
     * 不能只信清单：上次写到一半被打断时清单可能是空的，残留的 227 个文件会一直
     * 盖在游戏上。所以按资源包 data 段的条目路径再扫一遍。
     */
    public static int clearLoose(File gameDir, Index ix) {
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        int n = 0;
        for (String s : readList(gameDir)) {
            if (seen.add(s)) {
                File f = new File(gameDir, s);
                if (f.isFile() && f.delete()) {
                    n++;
                }
            }
        }
        if (ix != null && ix.dataStart >= 0) {
            for (int i = ix.dataStart; i < ix.dataEnd; i++) {
                String s = ix.paths.get(i);
                if (seen.add(s)) {
                    File f = new File(gameDir, s);
                    if (f.isFile() && f.delete()) {
                        n++;
                    }
                }
            }
        }
        saveList(gameDir, new ArrayList<String>());
        return n;
    }

    private static File listFile(File gameDir) {
        File p = gameDir.getAbsoluteFile().getParentFile();
        return new File(p == null ? gameDir : p, "mewmods_loose.txt");
    }

    /** 上次应用模组的时间（清单文件的 mtime）。没应用过返回 0。 */
    public static long looseStamp(File gameDir) {
        try {
            File f = listFile(gameDir);
            return f.isFile() ? f.lastModified() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static List<String> readList(File gameDir) {
        List<String> out = new ArrayList<String>();
        File f = listFile(gameDir);
        if (!f.isFile()) {
            return out;
        }
        java.io.BufferedReader br = null;
        try {
            br = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() > 0) {
                    out.add(line);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "read list", t);
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static void saveList(File gameDir, List<String> paths) {
        StringBuilder sb = new StringBuilder();
        for (String s : paths) {
            sb.append(s).append('\n');
        }
        try {
            writeFile(listFile(gameDir), sb.toString().getBytes("UTF-8"));
        } catch (Throwable t) {
            Log.w(TAG, "save list", t);
        }
    }

    /** 删掉上次写过、这次不再需要的松散文件（模组关掉后要真的消失）。 */
    private static int removeStale(File gameDir, List<String> keep) {
        int n = 0;
        java.util.HashSet<String> set = new java.util.HashSet<String>(keep);
        for (String s : readList(gameDir)) {
            if (set.contains(s)) {
                continue;
            }
            File f = new File(gameDir, s);
            if (f.isFile() && f.delete()) {
                n++;
            }
        }
        return n;
    }

    private static boolean sameBytes(byte[] buf, int off, byte[] data) {
        if (data == null || off < 0 || off + data.length > buf.length) {
            return false;
        }
        for (int i = 0; i < data.length; i++) {
            if (buf[off + i] != data[i]) {
                return false;
            }
        }
        return true;
    }

    private static void mkParents(File f) {
        File p = f.getParentFile();
        if (p != null) {
            p.mkdirs();
        }
    }

    /**
     * 原子写入：先写同目录的 .part，落盘后再 rename 覆盖。
     *
     * 直接覆盖原文件的话，应用中途被系统杀掉 / 空间不足，目标文件就留成半截
     * gon —— 游戏读到不闭合的 {} 会直接崩，而且只在进那个事件时才崩，极难定位。
     * rename 是原子的：要么还是旧内容，要么是完整的新内容。
     */
    private static void writeFile(File f, byte[] data) throws IOException {
        File tmp = new File(f.getAbsolutePath() + ".part");
        FileOutputStream fos = new FileOutputStream(tmp);
        try {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        } finally {
            try {
                fos.close();
            } catch (Throwable ignored) {
            }
        }
        if (tmp.renameTo(f)) {
            return;
        }
        // 个别机型 rename 到已存在文件会失败，退回「先删再 rename」
        if (f.delete() && tmp.renameTo(f)) {
            return;
        }
        tmp.delete();
        throw new IOException("写入失败：" + f.getAbsolutePath());
    }

    /**
     * 写完抽查：每个 .gon 的 {} 必须配平，且不能是 hexdump 文本。
     *
     * 这一步是为了挡住「打包时就坏了」的烘焙文件 —— 之前真出现过某个 .bin 被
     * 写成一整篇 xxd 输出，装到手机上就是进该事件必崩。宁可在应用阶段报错，
     * 也不要让玩家在游戏里撞。
     *
     * @return 第一个出问题的路径，全对就返回 null
     */
    private static String checkLoose(File gameDir, List<String> wrote) {
        byte[] buf = null;
        for (String rel : wrote) {
            if (!rel.endsWith(".gon")) {
                continue;
            }
            File f = new File(gameDir, rel);
            if (!f.isFile()) {
                continue;
            }
            long len = f.length();
            if (len > 4L * 1024 * 1024) {
                continue;
            }
            try {
                if (buf == null || buf.length < len) {
                    buf = new byte[(int) len];
                }
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = 0;
                try {
                    int r;
                    while (n < len && (r = in.read(buf, n, (int) len - n)) > 0) {
                        n += r;
                    }
                } finally {
                    in.close();
                }
                if (looksLikeHexdump(buf, n)) {
                    return rel + "（内容是 hexdump，不是 gon）";
                }
                if (!bracesBalanced(buf, n)) {
                    return rel + "（花括号不闭合，文件可能写了一半）";
                }
            } catch (Throwable t) {
                return rel + "（读取失败 " + t + "）";
            }
        }
        return null;
    }

    private static boolean looksLikeHexdump(byte[] b, int n) {
        if (n < 12) {
            return false;
        }
        for (int i = 0; i < 8; i++) {
            int ch = b[i] & 0xFF;
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) {
                return false;
            }
        }
        return b[8] == ':' && b[9] == ' ';
    }

    /** 粗略统计 {} 配平：跳过字符串、// 行注释和 \/* *\/ 块注释。 */
    private static boolean bracesBalanced(byte[] b, int n) {
        int depth = 0;
        boolean inStr = false;
        boolean lineC = false;
        boolean blockC = false;
        for (int i = 0; i < n; i++) {
            int ch = b[i] & 0xFF;
            if (lineC) {
                if (ch == '\n') {
                    lineC = false;
                }
                continue;
            }
            if (blockC) {
                if (ch == '*' && i + 1 < n && b[i + 1] == '/') {
                    blockC = false;
                    i++;
                }
                continue;
            }
            if (inStr) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '"') {
                    inStr = false;
                }
                continue;
            }
            if (ch == '"') {
                inStr = true;
            } else if (ch == '/' && i + 1 < n && b[i + 1] == '/') {
                lineC = true;
                i++;
            } else if (ch == '/' && i + 1 < n && b[i + 1] == '*') {
                blockC = true;
                i++;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                if (--depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0 && !inStr && !blockC;
    }

    // --------------------------------------------------- 还原原版资源包布局

    /**
     * 把资源包恢复成出厂状态：data 段内容还原成原文件字节，再把 data 段搬回
     * 原来的位置、条目表恢复原版顺序。
     *
     * v21 之后「data 段挪到末尾」这个布局游戏其实不接受（进游戏直接闪退），
     * 所以这条路是把玩家救回可玩状态的退路。
     */
    public static void restore(Context c, File gpak, Progress p) throws IOException {
        Index ix = readIndex(gpak);
        if (!ix.ready) {
            cleanSide(gpak);
            File dir = gpak.getAbsoluteFile().getParentFile();
            File rs = new File(dir, gpak.getName() + ".rseg");
            if (rs.isFile()) {
                rs.delete();
            }
            return;
        }
        // 1) 内容先回到原文件（全关 = mask 0 变体，逐字节等于原版）
        //    上一次还原被打断时 data 段可能已经被搬动过，这时再读它会把垃圾
        //    当成文件内容，所以只在没有 .rseg 的时候做这一步。
        File rs = new File(gpak.getAbsoluteFile().getParentFile(), gpak.getName() + ".rseg");
        if (!rs.isFile()) {
            List<Item> ms = load(c);
            boolean[] off = new boolean[ms.size()];
            apply(c, gpak, ms, off, p);
        }
        // 2) 布局倒回去
        revertLayout(gpak, p);
    }

    public static void revertLayout(File gpak, Progress p) throws IOException {
        Index ix = readIndex(gpak);
        if (!ix.ready) {
            return;
        }
        // 原版顺序 = [audio/* 若干][data/*][其余]
        int aCount = 0;
        for (int i = 0; i < ix.dataStart; i++) {
            if (ix.paths.get(i).startsWith("audio/")) {
                aCount++;
            }
        }
        for (int i = 0; i < aCount; i++) {
            if (!ix.paths.get(i).startsWith("audio/")) {
                throw new IOException("资源包条目顺序无法还原，请重新导入游戏数据");
            }
        }
        for (int i = aCount; i < ix.dataStart; i++) {
            if (ix.paths.get(i).startsWith("audio/")) {
                throw new IOException("资源包条目顺序无法还原，请重新导入游戏数据");
            }
        }
        long sumA = 0;
        for (int i = 0; i < aCount; i++) {
            sumA += ix.sizes.get(i);
        }
        long as = ix.headerLen + sumA;
        long dLen = dataSize(ix);
        long bLen = ix.dataOff - as;
        if (bLen <= 0 || as + dLen + bLen != ix.calcLen) {
            throw new IOException("资源包结构与条目表对不上，无法还原，请重新导入游戏数据");
        }
        Report r = new Report(p);
        r.step("检查资源包", 0.02f);

        File dir = gpak.getAbsoluteFile().getParentFile();
        File seg = new File(dir, gpak.getName() + ".rseg");
        long moved;
        if (segValid(seg, ix.fileLen, (int) dLen)) {
            moved = segProgress(seg, (int) dLen);
            if (moved < 0) {
                moved = 0;
            }
        } else {
            backupSeg(gpak, ix.dataOff, (int) dLen, seg, ix.fileLen, r);
            moved = 0;
        }
        // [A][B][data] -> [A][data][B]：B 整体后移一个 data 段，从尾部往前复制
        moveForward(gpak, seg, as, bLen, dLen, moved, r);
        writeBackSeg(seg, gpak, as, (int) dLen, r);
        byte[] hdr = originalHeader(ix, aCount);
        RandomAccessFile hf = new RandomAccessFile(gpak, "rw");
        try {
            hf.seek(0);
            hf.write(hdr);
        } finally {
            try {
                hf.close();
            } catch (Throwable ignored) {
            }
        }
        r.step("更新条目表", 0.97f);
        Index chk = readIndex(gpak);
        if (chk.ready || chk.dataOff != as || chk.calcLen > chk.fileLen) {
            throw new IOException("还原后校验未通过（条目表与数据段对不上），请再点一次重试");
        }
        try {
            seg.delete();
        } catch (Throwable ignored) {
        }
        cleanSide(gpak);
        r.step("完成", 1f);
    }

    /**
     * 把 [src, src+len) 后移到 src+dLen。dst &gt; src，必须从尾部往前复制，
     * 否则还没读到的源数据会被写坏。每块写完落盘记进度，中断可续。
     */
    private static void moveForward(File gpak, File seg, long src, long len, long dLen,
                                    long moved, Report r) throws IOException {
        if (len <= 0) {
            return;
        }
        if (moved < 0 || moved > len) {
            moved = 0;
        }
        RandomAccessFile raf = new RandomAccessFile(gpak, "rw");
        try {
            int cap = (int) Math.min(8L << 20, Math.max(1L, dLen));
            byte[] buf = new byte[cap];
            long left = len - moved;
            while (left > 0) {
                int n = (int) Math.min(buf.length, left);
                long from = src + left - n;
                raf.seek(from);
                raf.readFully(buf, 0, n);
                raf.seek(from + dLen);
                raf.write(buf, 0, n);
                raf.getFD().sync();
                left -= n;
                moved = len - left;
                setSegProgress(seg, (int) dLen, moved);
                r.step("还原资源包布局", 0.1f + 0.75f * ((float) moved / (float) len));
            }
        } finally {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 条目表恢复原版顺序：[audio 前缀][data 段][其余]。 */
    private static byte[] originalHeader(Index ix, int aCount) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream((int) ix.headerLen);
        writeI32(b, ix.paths.size());
        for (int i = 0; i < aCount; i++) {
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, ix.sizes.get(i));
        }
        for (int i = 0; i < ix.paths.size(); i++) {
            if (!ix.paths.get(i).startsWith("data/")) {
                continue;
            }
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, ix.sizes.get(i));
        }
        for (int i = aCount; i < ix.paths.size(); i++) {
            if (ix.paths.get(i).startsWith("data/")) {
                continue;
            }
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, ix.sizes.get(i));
        }
        byte[] out = b.toByteArray();
        if (out.length != ix.headerLen) {
            throw new IOException("条目表还原后长度异常 " + out.length + " != " + ix.headerLen);
        }
        return out;
    }

    private static byte[] buildHeader(Index ix, int[] sizes, long base) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream((int) base);
        writeI32(b, ix.paths.size());
        for (int i = 0; i < ix.paths.size(); i++) {
            byte[] pb = ix.rawPaths.get(i);
            writeU16(b, pb.length);
            b.write(pb);
            writeI32(b, i >= ix.dataStart ? sizes[i] : ix.sizes.get(i));
        }
        return b.toByteArray();
    }

    private static void writeU16(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
    }

    private static void writeI32(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
        b.write((v >> 16) & 0xFF);
        b.write((v >> 24) & 0xFF);
    }

    /** 单个 data 路径最终要写进去的字节。 */
    private static byte[] content(Context c, String path, List<Item> mods, boolean[] on,
                                  byte[] old, long oldOff, int oldLen,
                                  Map<String, Baked> baked,
                                  java.util.HashMap<String, Integer> slot) throws IOException {
        byte[] b = contentRaw(c, path, mods, on, old, oldOff, oldLen, baked, slot);
        // 文本表是唯一一处「原版自己写错了」的地方，写出去之前顺手修掉（见 fixCsvTags）。
        return CSV_TAGS.equals(path) ? fixCsvTags(b) : b;
    }

    private static byte[] contentRaw(Context c, String path, List<Item> mods, boolean[] on,
                                  byte[] old, long oldOff, int oldLen,
                                  Map<String, Baked> baked,
                                  java.util.HashMap<String, Integer> slot) throws IOException {
        // 1) 预烘焙好的整文件变体（.gon.merge/.gon.patch 的结果）
        Baked b = baked.get(path);
        if (b != null) {
            int mask = 0;
            for (int i = 0; i < b.mods.length; i++) {
                Integer mi = slot.get(b.mods[i]);
                if (mi != null && on != null && mi.intValue() < on.length && on[mi.intValue()]) {
                    mask |= 1 << i;
                }
            }
            byte[] v = readAssetQuiet(c.getAssets(), "mods/baked/" + b.slug + "/" + mask + ".bin");
            if (v != null) {
                return v;
            }
        }
        // 2) csv 增量：base 12MB 太大不做变体，这里现拼
        List<byte[]> parts = new ArrayList<byte[]>();
        for (int i = 0; i < mods.size(); i++) {
            if (on == null || i >= on.length || !on[i]) {
                continue;
            }
            byte[] p = readAssetQuiet(c.getAssets(),
                    "mods/" + mods.get(i).id + "/" + path + ".append");
            if (p != null) {
                parts.add(p);
            }
        }
        if (!parts.isEmpty()) {
            byte[] base = new byte[oldLen];
            System.arraycopy(old, (int) oldOff, base, 0, oldLen);
            return concatCsv(base, parts);
        }
        // 3) 没被动过，原样
        byte[] slice = new byte[oldLen];
        System.arraycopy(old, (int) oldOff, slice, 0, oldLen);
        return slice;
    }

    private static boolean has(Item it, String path) {
        for (int i = 0; i < it.files.length; i++) {
            if (it.files[i].equals(path)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ 内容合并

    /**
     * 两个 mod 都改同一个 .gon.merge 时，不能简单覆盖（会丢一方的字段）。
     * 只做顶层块级合并：同名的 `Name { ... }` 把 body 拼在一起，不解析内部
     * 语法 —— 缩进/注释原样保留，风险最小。
     */
    static byte[] mergeGon(List<byte[]> parts) throws IOException {
        LinkedHashMap<String, StringBuilder> map = new LinkedHashMap<String, StringBuilder>();
        StringBuilder stray = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            scanGon(new String(parts.get(i), "UTF-8"), map, stray);
        }
        StringBuilder sb = new StringBuilder(stray);
        for (Map.Entry<String, StringBuilder> e : map.entrySet()) {
            sb.append(e.getKey()).append(" {\n")
                    .append(e.getValue().toString().trim()).append("\n}\n");
        }
        return sb.toString().getBytes("UTF-8");
    }

    private static void scanGon(String s, LinkedHashMap<String, StringBuilder> out, StringBuilder stray) {
        int i = 0;
        int n = s.length();
        while (i < n) {
            char ch = s.charAt(i);
            if (ch == '\uFEFF' || Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (ch == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                while (i < n && s.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            int st = i;
            while (i < n) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c) || c == '{') {
                    break;
                }
                i++;
            }
            String name = s.substring(st, i);
            int j = i;
            while (j < n && Character.isWhitespace(s.charAt(j))) {
                j++;
            }
            if (j < n && s.charAt(j) == '{') {
                int close = matchBrace(s, j);
                if (close < 0) {
                    stray.append(s.substring(st));
                    return;
                }
                String body = s.substring(j + 1, close);
                StringBuilder b = out.get(name);
                if (b == null) {
                    b = new StringBuilder();
                    out.put(name, b);
                } else {
                    b.append('\n');
                }
                b.append(body.trim());
                i = close + 1;
            } else {
                // 非块结构（理论上不该出现在 merge 文件里），原样保留
                int eol = s.indexOf('\n', st);
                if (eol < 0) {
                    eol = n;
                }
                stray.append(s, st, eol).append('\n');
                i = eol;
            }
        }
    }

    /** 返回与 '{' 匹配的 '}' 下标；跳过 // 注释与双引号字符串。 */
    private static int matchBrace(String s, int open) {
        int depth = 0;
        boolean str = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (str) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    str = false;
                }
                continue;
            }
            if (c == '"') {
                str = true;
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                while (i < s.length() && s.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 多个 mod 都往 combined.csv 追加文本：保留一份表头，其余按行接上。 */
    static byte[] concatCsv(byte[] base, List<byte[]> parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(base.length + 65536);
        out.write(base);
        if (base.length > 0 && base[base.length - 1] != '\n') {
            out.write('\n');
        }
        for (int i = 0; i < parts.size(); i++) {
            String s = new String(parts.get(i), "UTF-8");
            if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
                s = s.substring(1);
            }
            String[] lines = s.split("\r?\n");
            for (int k = 0; k < lines.length; k++) {
                String ln = lines[k];
                if (ln.trim().length() == 0 || ln.startsWith("KEY,")) {
                    continue;
                }
                out.write(ln.getBytes("UTF-8"));
                out.write('\n');
            }
        }
        return out.toByteArray();
    }

    /** 文本表路径 —— 唯一一处「要修原版自己写错的地方」的文件。 */
    private static final String CSV_TAGS = "data/text/combined.csv";

    /** 钱包上限所在文件（难度表）。 */
    static final String WALLET_PATH = "data/difficulties.gon";

    /**
     * 把钱包上限同时写进资源包（等长原地改）。
     *
     * <p><b>为什么松散文件不够</b>：模组一直走「写到游戏目录 data/ 下」这条路，
     * 依据是引擎「真实文件优先」。但这条依据在 .gon 这类**游戏数据**上从来没有被
     * 直接证实过 —— 证实过的是文本表 combined.csv（只改包内时界面文字不变，
     * 说明读的是松散副本）。而「更大的钱包」改了两年都不生效、而同一个包里改
     * shader 立刻生效，最省事的解释就是：数据文件读的是包内那份。
     * 所以这里两条路都写，哪条是引擎真正读的都覆盖到。
     *
     * <p><b>为什么要绕一圈改格式</b>：gpak 没有偏移表，条目首尾相接，只能等长替换。
     * {@code wallet_size 99} 改成 {@code wallet_size 999} 多 1 个字节，8 处就是 +8。
     * 办法是把行首那个制表符去掉 —— GON 的缩进只是排版，解析器不认它，
     * 于是 16 字节换 16 字节，文件长度一个字节都不变，条目表和 data 段指纹都不受影响。
     * 反向同理（关掉模组时补回制表符）。
     *
     * @param want999 true = 上限 999，false = 还原成原版的 99
     */
    static void patchWalletInGpak(File gpak, boolean want999) {
        RandomAccessFile raf = null;
        try {
            Index ix = readIndex(gpak);
            int i = ix.paths.indexOf(WALLET_PATH);
            if (i < 0) {
                return;
            }
            int size = ix.sizes.get(i);
            long off = ix.offs.get(i);
            if (size < 1024 || size > (1 << 20)) {
                return;
            }
            // 正向：去掉行首制表符、99 -> 999；反向：补回制表符、999 -> 99。
            // 反向的匹配串前面带上 \r\n，避免命中「\t wallet_size 999」里的后半截。
            byte[] from = (want999 ? "\twallet_size 99\r\n" : "\r\nwallet_size 999\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] to = (want999 ? "wallet_size 999\r\n" : "\r\n\twallet_size 99\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            raf = new RandomAccessFile(gpak, "rw");
            byte[] cur = new byte[size];
            raf.seek(off);
            raf.readFully(cur);
            int hits = countOf(cur, from);
            if (hits == 0) {
                return;                         // 已经是目标状态（或这一版本来就是这个值）
            }
            if (hits != 8) {
                Log.w("Mewgenics", "[wallet] 包内匹配 " + hits + " 处（预期 8），不动");
                return;
            }
            byte[] out = new byte[size];
            System.arraycopy(cur, 0, out, 0, size);
            int p = 0;
            for (int k = 0; k < hits; k++) {
                int at = indexOf(cur, from, p, size);
                if (at < 0) {
                    break;
                }
                System.arraycopy(to, 0, out, at, to.length);
                p = at + from.length;
            }
            raf.seek(off);
            raf.write(out);
            raf.getFD().sync();
            raf.seek(off);
            byte[] back = new byte[size];
            raf.readFully(back);
            if (!java.util.Arrays.equals(back, out)) {
                raf.seek(off);
                raf.write(cur);
                raf.getFD().sync();
                Log.w("Mewgenics", "[wallet] 包内写入校验失败，已回滚");
                return;
            }
            Log.i("Mewgenics", "[wallet] 包内 " + WALLET_PATH + " -> wallet_size "
                    + (want999 ? "999" : "99") + " ×" + hits + "（" + size + " B 不变）");
        } catch (Throwable t) {
            Log.w("Mewgenics", "[wallet] 包内补丁失败", t);
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 启动时保证钱包上限是目标值 —— **不依赖玩家有没有点过「应用」**。
     *
     * <p>这个模组前后改过三版都没生效，中间变量太多（开关状态、有没有点应用、
     * 松散文件是不是旧的、引擎到底读哪一份）。这里把变量全部消掉：
     * 只要「更大的钱包」或「经济护肝」是开的，每次进游戏前都保证两份都是 999。
     *
     * <p>松散那份只在**已经存在**时才改：整棵 data/ 目录是「应用」时铺开的，
     * 这里凭空造一个孤立文件，可能让按目录枚举的加载器以为别的文件都不存在。
     */
    static void ensureWallet(File gameDir, File gpak, boolean on) {
        try {
            File loose = new File(gameDir, WALLET_PATH);
            if (loose.isFile() && loose.length() > 1024 && loose.length() < (1 << 20)) {
                byte[] b = readAll(loose);
                byte[] from = (on ? "\twallet_size 99\r\n" : "\twallet_size 999\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] to = (on ? "\twallet_size 999\r\n" : "\twallet_size 99\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (countOf(b, from) == 8) {
                    writeFile(loose, replaceAll(b, from, to));
                    Log.i("Mewgenics", "[wallet] 松散文件 -> " + (on ? "999" : "99"));
                }
            }
            patchWalletInGpak(gpak, on);
        } catch (Throwable t) {
            Log.w("Mewgenics", "[wallet] 启动校正失败", t);
        }
    }

    /** 等长替换（from/to 必须同长），返回新数组。 */
    private static byte[] replaceAll(byte[] b, byte[] from, byte[] to) {
        byte[] out = new byte[b.length];
        System.arraycopy(b, 0, out, 0, b.length);
        int p = 0;
        while (true) {
            int at = indexOf(b, from, p, b.length);
            if (at < 0) {
                return out;
            }
            System.arraycopy(to, 0, out, at, to.length);
            p = at + from.length;
        }
    }

    private static byte[] readAll(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.max(1024, f.length()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 数子串出现次数。 */
    static int countOf(byte[] b, byte[] k) {
        int n = 0;
        int p = 0;
        while (true) {
            int i = indexOf(b, k, p, b.length);
            if (i < 0) {
                return n;
            }
            n++;
            p = i + k.length;
        }
    }

    /**
     * 原版文本表里 5 处「只有 {@code [/s]}、没有 {@code [s:}」的错位闭合，全在 zh-cn 列
     * （表头最后一列）。
     *
     * <p>这几行用 {@code [a:shake]} / {@code [m:happy]} 开场，却用 {@code [/s]} 收尾，
     * 标签栈配不上对，渲染器把这一行后面的排版一起算错 —— 表现出来就是「描述挤成一行、
     * 字号被压小」。旧的数据包里是改好的（3 处 {@code [/s]}→{@code [/a]}，2 处直接删掉
     * {@code [/s]}）；v0.4.0 把数据包换成官方原版之后，这份修改跟着丢了。所以在写松散
     * 文件（游戏真正读的那份）时补回来。
     *
     * <p>按 KEY 定位、定位不到就跳过：官方已经自己改掉了其中一条（史蒂文那句），
     * 换版本时不会因此写坏。全部在字节层做、不转 String —— 12 MB 的 UTF-16 副本在低配机
     * 上是白给的压力，而且转码还可能动到 BOM。
     */
    private static final String[][] CSV_TAG_FIX = {
            {"BOSS_GUILLOTINA_3_QUOTE_2", "[/a]"},
            {"BOSS_GUILLOTINA_3_QUOTE_3", "[/a]"},
            {"BOSS_ZARATANA_QUOTE_2", "[/a]"},
            {"NPC_FRANK_FRANK_ENDING_1", ""},
            {"NPC_STEVEN_STEVEN_MILLIONTRASHED_5", ""},
    };

    /** 把 {@link #CSV_TAG_FIX} 里那几处错位闭合改掉（长度会变短，松散文件不受此约束）。 */
    static byte[] fixCsvTags(byte[] b) {
        if (b == null || b.length < 4096) {
            return b;
        }
        byte[] mark = "[/s]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int[] at = new int[CSV_TAG_FIX.length];
        byte[][] rep = new byte[CSV_TAG_FIX.length][];
        int n = 0;
        for (int k = 0; k < CSV_TAG_FIX.length; k++) {
            int rs = rowStartOf(b, CSV_TAG_FIX[k][0]);
            if (rs < 0) {
                continue;                       // 这一版没有这条 KEY
            }
            int hit = lastOf(b, mark, rs, rowEndOf(b, rs));
            if (hit < 0) {
                continue;                       // 官方已经改好了
            }
            at[n] = hit;
            rep[n] = CSV_TAG_FIX[k][1].getBytes(java.nio.charset.StandardCharsets.UTF_8);
            n++;
        }
        if (n == 0) {
            return b;
        }
        for (int i = 1; i < n; i++) {           // 最多 5 条，插入排序
            int a = at[i];
            byte[] r = rep[i];
            int j = i - 1;
            while (j >= 0 && at[j] > a) {
                at[j + 1] = at[j];
                rep[j + 1] = rep[j];
                j--;
            }
            at[j + 1] = a;
            rep[j + 1] = r;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(b.length + 16);
        int p = 0;
        for (int i = 0; i < n; i++) {
            out.write(b, p, at[i] - p);
            out.write(rep[i], 0, rep[i].length);
            p = at[i] + mark.length;
        }
        out.write(b, p, b.length - p);
        byte[] out2 = out.toByteArray();
        Log.i("Mewgenics", "[csvfix] 修掉 " + n + " 处错位标签，" + b.length + " -> " + out2.length + " 字节");
        return out2;
    }

    /** KEY 必须正好在行首（前面是换行），否则可能命中 notes 列里的同名引用。 */
    private static int rowStartOf(byte[] b, String key) {
        byte[] k = (key + ",").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int from = 0;
        while (true) {
            int p = indexOf(b, k, from, b.length);
            if (p < 0) {
                return -1;
            }
            if (p == 0 || b[p - 1] == '\n') {
                return p;
            }
            from = p + 1;
        }
    }

    /** 行尾（不含换行）。必须认引号：有些单元格里带真实的换行。 */
    private static int rowEndOf(byte[] b, int from) {
        boolean q = false;
        for (int i = from; i < b.length; i++) {
            byte c = b[i];
            if (c == '"') {
                if (q && i + 1 < b.length && b[i + 1] == '"') {
                    i++;                        // "" 是转义的双引号，不切换状态
                } else {
                    q = !q;
                }
            } else if (c == '\n' && !q) {
                return i;
            }
        }
        return b.length;
    }

    private static int indexOf(byte[] b, byte[] k, int from, int to) {
        outer:
        for (int i = Math.max(0, from); i + k.length <= to; i++) {
            for (int j = 0; j < k.length; j++) {
                if (b[i + j] != k[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static int lastOf(byte[] b, byte[] k, int from, int to) {
        for (int i = to - k.length; i >= from; i--) {
            boolean ok = true;
            for (int j = 0; j < k.length; j++) {
                if (b[i + j] != k[j]) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return i;
            }
        }
        return -1;
    }

    static String readAssetText(AssetManager am, String path) throws IOException {
        return new String(readAssetBytes(am, path), "UTF-8");
    }

    static byte[] readAssetBytes(AssetManager am, String path) throws IOException {
        InputStream in = am.open(path);
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, n);
            }
            return b.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    static byte[] readAssetQuiet(AssetManager am, String path) {
        try {
            return readAssetBytes(am, path);
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class Report {
        final Progress p;
        float last = -1f;

        Report(Progress p) {
            this.p = p;
        }

        void step(String msg, float f) {
            if (p == null) {
                return;
            }
            if (f < 1f && f - last < 0.01f) {
                return;
            }
            last = f;
            p.step(msg, f);
        }
    }
}
