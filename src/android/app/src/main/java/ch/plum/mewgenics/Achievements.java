package ch.plum.mewgenics;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Steam 成就目录与本地解锁记录（0.4.50）。
 *
 * <p>目录来自 Steam 客户端的本地 schema 缓存（开发机上用 build_ach_assets.py 导出成
 * assets/ach/catalog.json + 652 张图标）：326 条，apiname / 中文名 / 中文描述 / 隐藏标记 /
 * 分组（0 = 本体 281 条，1 = Butch Jobs 45 条）/ 彩色与灰度图标。游戏本体调用
 * ISteamUserStats013::SetAchievement(apiname) 时由 native（steam.c）拦下并写进
 * &lt;user&gt;/achievements.txt，这里读同一个文件 —— 启动器在主进程、游戏在 :game 进程，
 * 两个进程共用应用的外部 files 目录。
 */
public final class Achievements {
    private static final String TAG = "MewAch";
    public static final String FILE = "achievements.txt";
    public static final String ASSET_DIR = "ach";

    /** 一条成就（字段名与 catalog.json 精简对应）。 */
    public static final class Entry {
        public String id;
        public int group;
        public String name;
        public String desc;
        public boolean hidden;
        public String icon;      // 彩色图标（已解锁）
        public String gray;      // 灰度图标（未解锁）
    }

    public static final class Catalog {
        public final List<Entry> items = new ArrayList<Entry>();
        public final Map<String, Entry> byId = new HashMap<String, Entry>();
        public final List<String> groupNames = new ArrayList<String>();

        public int countGroup(int g) {
            int n = 0;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).group == g) n++;
            }
            return n;
        }

        public String groupName(int g) {
            return g >= 0 && g < groupNames.size() ? groupNames.get(g) : ("分组 " + g);
        }
    }

    private static Catalog catalog;

    private Achievements() {
    }

    /** 解析 assets/ach/catalog.json（只做一次，结果跨进程内复用）。 */
    public static synchronized Catalog catalog(Context ctx) {
        if (catalog != null) return catalog;
        Catalog c = new Catalog();
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_DIR + "/catalog.json");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject o = new JSONObject(new String(bo.toByteArray(), "UTF-8"));
            JSONArray gs = o.optJSONArray("groups");
            if (gs != null) {
                for (int i = 0; i < gs.length(); i++) {
                    JSONObject g = gs.getJSONObject(i);
                    int gid = g.optInt("id", i);
                    while (c.groupNames.size() <= gid) c.groupNames.add("分组 " + c.groupNames.size());
                    c.groupNames.set(gid, g.optString("name", "分组 " + gid));
                }
            }
            JSONArray arr = o.getJSONArray("items");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.getJSONObject(i);
                Entry e = new Entry();
                e.id = it.getString("id");
                e.group = it.optInt("g", 0);
                e.name = it.optString("n", e.id);
                e.desc = it.optString("d", "");
                e.hidden = it.optInt("h", 0) != 0;
                e.icon = it.optString("i", "");
                e.gray = it.optString("ig", "");
                c.items.add(e);
                c.byId.put(e.id, e);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "catalog parse failed", t);
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
        catalog = c;
        return c;
    }

    /**
     * 读 &lt;user&gt;/achievements.txt：每行 "apiname&lt;TAB&gt;unix秒"。native 只追加，
     * 这里返回 apiname -> 解锁时间毫秒（0 表示没记时间）。文件不存在 = 还没解锁过。
     */
    public static Map<String, Long> readUnlocked(File userDir) {
        Map<String, Long> m = new HashMap<String, Long>();
        if (userDir == null) return m;
        File f = new File(userDir, FILE);
        if (!f.isFile()) return m;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            String all = new String(bo.toByteArray(), "UTF-8");
            String[] lines = all.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.isEmpty()) continue;
                int tab = ln.indexOf('\t');
                String id = tab < 0 ? ln : ln.substring(0, tab);
                long ts = 0;
                if (tab >= 0) {
                    try {
                        ts = Long.parseLong(ln.substring(tab + 1).trim()) * 1000L;
                    } catch (Throwable ignored) {
                    }
                }
                if (!id.isEmpty()) m.put(id, ts);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "unlocked read failed", t);
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
        return m;
    }

    public static String date(long ms) {
        if (ms <= 0) return "";
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
        } catch (Throwable t) {
            return "";
        }
    }

    /* ---------------- 图标解码 + LRU 缓存（列表与弹窗共用） ---------------- */

    private static LruCache<String, Bitmap> icons;

    private static synchronized LruCache<String, Bitmap> cache() {
        if (icons == null) {
            int maxKb = (int) Math.min(Runtime.getRuntime().maxMemory() / 1024L / 8L, 24L * 1024L);
            if (maxKb < 2048) maxKb = 2048;
            icons = new LruCache<String, Bitmap>(maxKb) {
                @Override protected int sizeOf(String k, Bitmap b) {
                    return b == null ? 0 : b.getByteCount() / 1024;
                }
            };
        }
        return icons;
    }

    /** 只看缓存里有没有，不触发解码（列表滚动时先用它，没命中再丢到后台线程）。 */
    public static Bitmap peek(String hash) {
        if (hash == null || hash.isEmpty()) return null;
        return cache().get(hash);
    }

    /** 取图标（同步解码一张 8 KB 的 JPEG，调用方别在主线程循环里对 300 张这么干）。 */
    public static Bitmap icon(Context ctx, String hash) {
        if (hash == null || hash.isEmpty()) return null;
        LruCache<String, Bitmap> c = cache();
        Bitmap b = c.get(hash);
        if (b != null) return b;
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_DIR + "/i/" + hash + ".jpg");
            b = BitmapFactory.decodeStream(in);
            if (b != null) c.put(hash, b);
        } catch (Throwable ignored) {
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
        return b;
    }
}
