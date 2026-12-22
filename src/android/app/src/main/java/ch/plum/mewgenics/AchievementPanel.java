package ch.plum.mewgenics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 启动器里的成就展示栏（0.4.50 起；0.4.52 改版）——照 Steam 库里的成就页做。
 *
 * <p>0.4.52：按「已解锁 / 未解锁 / 全部」三个页签分开看，已解锁的按解锁时间从新到旧排、
 * 带彩色图标 + 勾选徽标 + 解锁时间；未解锁的按分组（Mewgenics / Butch Jobs）排、灰度图标、
 * 隐藏成就只显示「隐藏成就」和一句占位说明。顶部有总数、完成度进度条和已解锁/未解锁两个数字。
 * 右上角「初始化成就」清空 &lt;user&gt;/achievements.txt（先弹确认框防误触），
 * 所有成就回到未解锁状态；游戏进程的 native 侧按文件签名自动重载，不用重启也能重新记录/弹窗。
 * 0.4.54：native 每帧把游戏自己存的已触发成就表（AppBase+0x758）里「不在记录中」的条目剪掉，
 * 所以初始化后之前拿过的成就再达成一次也会重新记录并再次弹窗。
 * （0.4.52 的「测试弹窗」入口已在 0.4.53 移除。）
 *
 * 数据：assets/ach/catalog.json（Steam schema 导出）+ &lt;user&gt;/achievements.txt
 * （游戏进程 :game 由 native 写入，这里主进程读写）。
 */
public final class AchievementPanel {
    private static final String TAG = "MewAch";
    private static final int BG = 0xFF080808;
    private static final int TEXT = 0xFFF2F2F2;
    private static final int MUTED = 0xFF8C8C8C;
    private static final int FAINT = 0xFF5A5A5A;
    private static final int LINE = 0xFF1E1E1E;
    private static final int CARD = 0xFF101010;

    private static final int TAB_ALL = 0, TAB_ON = 1, TAB_OFF = 2;

    private static Activity act;
    private static Runnable onClose;
    private static FrameLayout root;
    private static ExecutorService pool;

    private static Achievements.Catalog cat;
    private static Map<String, Long> unlocked;
    private static boolean[] on;
    private static int totalOn;
    private static int tab = TAB_ALL;

    private static final List<Object> rows = new ArrayList<Object>();
    private static BaseAdapter adapter;
    private static ListView list;
    private static final TextView[] tabViews = new TextView[3];

    private AchievementPanel() {
    }

    public static void show(Activity a, Runnable close) {
        act = a;
        onClose = close;
        tab = TAB_ALL;
        try {
            build();
            a.setContentView(root);
        } catch (Throwable t) {
            Log.w(TAG, "show", t);
            if (onClose != null) onClose.run();
        }
    }

    private static void build() {
        cat = Achievements.catalog(act);
        unlocked = Achievements.readUnlocked(Launcher.userDir(act));
        final int total = cat.items.size();
        on = new boolean[total];
        totalOn = 0;
        for (int i = 0; i < total; i++) {
            on[i] = unlocked.containsKey(cat.items.get(i).id);
            if (on[i]) totalOn++;
        }
        final int totalOff = total - totalOn;

        root = new FrameLayout(act);
        root.setBackgroundColor(BG);

        final LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        final int padH = dp(20);
        final int padTop = dp(12);
        col.setPadding(padH, padTop, padH, dp(14));
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets ins) {
                int top = 0;
                try {
                    top = ins.getSystemWindowInsetTop();
                } catch (Throwable ignored) {
                }
                int add = Math.min(Math.max(top, dp(16)), dp(46));
                col.setPadding(padH, padTop + add, padH, dp(14));
                return ins;
            }
        });

        // ---- 标题行：成就 … 测试弹窗 关闭 ----
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(act);
        t.setText("成就");
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(link("初始化成就", new Runnable() {
            public void run() {
                onResetAll();
            }
        }));
        bar.addView(link("关闭", new Runnable() {
            public void run() {
                if (onClose != null) onClose.run();
            }
        }));
        col.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 总进度：X / 326 + 完成度 + 已解锁/未解锁 ----
        int permille = total > 0 ? Math.round(totalOn * 1000f / total) : 0;
        String pctS = (permille % 10 == 0)
                ? ((permille / 10) + "") : String.format(java.util.Locale.US, "%.1f", permille / 10f);
        LinearLayout sum = new LinearLayout(act);
        sum.setOrientation(LinearLayout.HORIZONTAL);
        sum.setGravity(Gravity.BOTTOM);
        TextView big = new TextView(act);
        big.setText(totalOn + " / " + total);
        big.setTextColor(TEXT);
        big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        big.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        big.setIncludeFontPadding(false);
        sum.addView(big, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView pctView = new TextView(act);
        pctView.setText("完成度 " + pctS + "%");
        pctView.setTextColor(MUTED);
        pctView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pctView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pl.leftMargin = dp(10);
        pl.bottomMargin = dp(2);
        sum.addView(pctView, pl);
        View spacer = new View(act);
        sum.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView duo = new TextView(act);
        duo.setText("已解锁 " + totalOn + " · 未解锁 " + totalOff);
        duo.setTextColor(FAINT);
        duo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        duo.setIncludeFontPadding(false);
        LinearLayout.LayoutParams dol = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dol.bottomMargin = dp(3);
        sum.addView(duo, dol);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = dp(12);
        col.addView(sum, sl);

        // 4dp 细进度条
        LinearLayout track = new LinearLayout(act);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(round(0xFF202020, 2));
        float frac = total > 0 ? (float) totalOn / total : 0f;
        if (frac > 0f) {
            View fill = new View(act);
            fill.setBackground(round(0xFFFFFFFF, 2));
            track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, frac));
        }
        if (frac < 1f) {
            View rest = new View(act);
            track.addView(rest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - frac));
        }
        LinearLayout.LayoutParams trl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        trl.topMargin = dp(9);
        col.addView(track, trl);

        TextView hint = new TextView(act);
        hint.setText("和 Steam 版同一套 " + total + " 项挑战 · 游戏里完成会自动弹出提示并记在这里");
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hint.setSingleLine(true);
        hint.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.topMargin = dp(8);
        col.addView(hint, hl);

        if (total == 0) {
            TextView empty = new TextView(act);
            empty.setText("没有读到成就目录（assets/ach/catalog.json 缺失）");
            empty.setTextColor(MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            col.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return;
        }

        // ---- 分段页签：全部 / 已解锁 / 未解锁 ----
        LinearLayout tabs = new LinearLayout(act);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tbl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbl.topMargin = dp(12);
        String[] labels = { "全部 " + total, "已解锁 " + totalOn, "未解锁 " + totalOff };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = new TextView(act);
            tv.setText(labels[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setPadding(dp(4), dp(8), dp(4), dp(8));
            tv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    selectTab(idx);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            tabs.addView(tv, lp);
            tabViews[i] = tv;
        }
        col.addView(tabs, tbl);

        // ---- 列表 ----
        if (pool == null) pool = Executors.newFixedThreadPool(2);
        list = new ListView(act);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setSelector(android.R.color.transparent);
        list.setCacheColorHint(0);
        list.setClipToPadding(false);
        list.setPadding(0, dp(4), 0, dp(8));
        adapter = new BaseAdapter() {
            public int getCount() {
                return rows.size();
            }

            public Object getItem(int pos) {
                return rows.get(pos);
            }

            public long getItemId(int pos) {
                return pos;
            }

            @Override public int getViewTypeCount() {
                return 3;
            }

            @Override public int getItemViewType(int pos) {
                Object o = rows.get(pos);
                if (o instanceof Row) return 1;
                if (o instanceof Empty) return 2;
                return 0;
            }

            public View getView(int pos, View reuse, ViewGroup parent) {
                Object o = rows.get(pos);
                if (o instanceof Header) return headerView((Header) o);
                if (o instanceof Empty) return emptyView((Empty) o, reuse);
                Row r = (Row) o;
                Holder hold = (reuse != null && reuse.getTag() instanceof Holder) ? (Holder) reuse.getTag() : null;
                LinearLayout row;
                if (hold != null) {
                    row = (LinearLayout) reuse;
                } else {
                    row = buildRowView();
                    hold = (Holder) row.getTag();
                }
                bindRow(hold, r);
                return row;
            }
        };
        list.setAdapter(adapter);
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        ll.topMargin = dp(8);
        col.addView(list, ll);

        selectTab(TAB_ALL);
    }

    /* ---------------- 页签切换 ---------------- */

    private static void selectTab(int which) {
        tab = which;
        for (int i = 0; i < 3; i++) {
            TextView tv = tabViews[i];
            if (tv == null) continue;
            boolean sel = i == which;
            tv.setBackground(round(sel ? 0xFFFFFFFF : 0xFF161616, dp(17), 1, sel ? 0xFFFFFFFF : 0xFF262626));
            tv.setTextColor(sel ? 0xFF0A0A0A : 0xFF9A9A9A);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        rebuildRows();
        if (adapter != null) adapter.notifyDataSetChanged();
        if (list != null) list.setSelection(0);
    }

    private static void rebuildRows() {
        rows.clear();
        if (cat.items.isEmpty()) return;
        List<Integer> unlockedIdx = new ArrayList<Integer>();
        for (int i = 0; i < cat.items.size(); i++) if (on[i]) unlockedIdx.add(i);
        Collections.sort(unlockedIdx, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) {
                Achievements.Entry ea = cat.items.get(a), eb = cat.items.get(b);
                long wa = unlocked.containsKey(ea.id) && unlocked.get(ea.id) != null ? unlocked.get(ea.id) : 0L;
                long wb = unlocked.containsKey(eb.id) && unlocked.get(eb.id) != null ? unlocked.get(eb.id) : 0L;
                if (wa != wb) return wa > wb ? -1 : 1;
                int ga = ea.group, gb = eb.group;
                if (ga != gb) return ga < gb ? -1 : 1;
                return a < b ? -1 : (a > b ? 1 : 0);
            }
        });
        int totalOff = cat.items.size() - unlockedIdx.size();

        if (tab == TAB_ALL || tab == TAB_ON) {
            if (tab == TAB_ON && unlockedIdx.isEmpty()) {
                rows.add(new Empty("还没有解锁的成就",
                        "去游戏里完成挑战——解锁时会从顶部弹出提示，\n并带着解锁时间出现在这里。"));
            } else if (!unlockedIdx.isEmpty()) {
                rows.add(new Header(Header.SECTION_ON, "已解锁", unlockedIdx.size() + " 项 · 最近解锁在前"));
                for (int k = 0; k < unlockedIdx.size(); k++) {
                    int i = unlockedIdx.get(k);
                    Achievements.Entry e = cat.items.get(i);
                    rows.add(new Row(e, true, unlocked.get(e.id)));
                }
            }
        }

        if (tab == TAB_ALL || tab == TAB_OFF) {
            if (tab == TAB_OFF && totalOff == 0) {
                rows.add(new Empty("全部成就都已解锁", cat.items.size() + " / " + cat.items.size() + "，一只猫都不欠。"));
            } else {
                if (tab == TAB_ALL && totalOff > 0) {
                    rows.add(new Header(Header.SECTION_OFF, "未解锁", totalOff + " 项"));
                }
                List<Integer> groups = new ArrayList<Integer>();
                for (int i = 0; i < cat.items.size(); i++) {
                    int g = cat.items.get(i).group;
                    if (!groups.contains(g)) groups.add(g);
                }
                Collections.sort(groups);
                for (int gi = 0; gi < groups.size(); gi++) {
                    int g = groups.get(gi);
                    int gOn = 0, gAll = 0;
                    List<Integer> locked = new ArrayList<Integer>();
                    for (int i = 0; i < cat.items.size(); i++) {
                        Achievements.Entry e = cat.items.get(i);
                        if (e.group != g) continue;
                        gAll++;
                        if (on[i]) gOn++;
                        else locked.add(i);
                    }
                    if (locked.isEmpty()) continue;
                    rows.add(new Header(Header.GROUP, cat.groupName(g), "已解锁 " + gOn + " / " + gAll));
                    for (int k = 0; k < locked.size(); k++) {
                        Achievements.Entry e = cat.items.get(locked.get(k));
                        rows.add(new Row(e, false, null));
                    }
                }
            }
        }
    }

    /* ---------------- 头部 / 空状态 / 行 ---------------- */

    private static View headerView(Header h) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(2), h.kind == Header.GROUP ? dp(12) : dp(16), dp(2), dp(6));
        if (h.kind != Header.GROUP) {
            View bar = new View(act);
            bar.setBackground(round(h.kind == Header.SECTION_ON ? 0xFFFFFFFF : 0xFF4A4A4A, 2));
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(dp(3), dp(13));
            bl.rightMargin = dp(8);
            box.addView(bar, bl);
        }
        TextView title = new TextView(act);
        title.setText(h.title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, h.kind == Header.GROUP ? 12.5f : 13.5f);
        title.setTextColor(h.kind == Header.SECTION_ON ? 0xFFEDEDED
                : (h.kind == Header.SECTION_OFF ? 0xFF9C9C9C : 0xFFC4C4C4));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View sp = new View(act);
        box.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView sub = new TextView(act);
        sub.setText(h.sub);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        sub.setTextColor(FAINT);
        sub.setSingleLine(true);
        box.addView(sub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private static View emptyView(Empty em, View reuse) {
        LinearLayout box;
        TextView title, sub;
        if (reuse instanceof LinearLayout && reuse.getTag() instanceof TextView[]) {
            box = (LinearLayout) reuse;
            TextView[] tv = (TextView[]) reuse.getTag();
            title = tv[0];
            sub = tv[1];
        } else {
            box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(8), dp(56), dp(8), dp(24));
            title = new TextView(act);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            title.setTextColor(0xFFD2D2D2);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setGravity(Gravity.CENTER);
            box.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            sub = new TextView(act);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sub.setTextColor(0xFF6E6E6E);
            sub.setGravity(Gravity.CENTER);
            sub.setLineSpacing(dp(4), 1f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(10);
            box.addView(sub, slp);
            box.setTag(new TextView[] { title, sub });
        }
        title.setText(em.title);
        sub.setText(em.sub);
        return box;
    }

    private static LinearLayout buildRowView() {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(9), dp(2), dp(9));

        FrameLayout iconBox = new FrameLayout(act);
        ImageView iv = new ImageView(act);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iconBox.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView badge = new TextView(act);
        badge.setText("✓");
        badge.setTextColor(0xFF0A0A0A);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        badge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        badge.setGravity(Gravity.CENTER);
        badge.setIncludeFontPadding(false);
        badge.setBackground(round(0xFFFFFFFF, dp(9), dp(1), 0xFF080808));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(dp(18), dp(18));
        badgeLp.gravity = Gravity.BOTTOM | Gravity.END;
        badgeLp.rightMargin = -dp(3);
        badgeLp.bottomMargin = -dp(3);
        iconBox.addView(badge, badgeLp);

        TextView mark = new TextView(act);
        mark.setText("?");
        mark.setTextColor(0xFF8A8A8A);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        mark.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mark.setGravity(Gravity.CENTER);
        iconBox.addView(mark, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        row.addView(iconBox, new LinearLayout.LayoutParams(dp(56), dp(56)));

        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(act);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView desc = new TextView(act);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        desc.setLineSpacing(dp(1.5f), 1f);
        desc.setMaxLines(2);
        desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dl.topMargin = dp(2);
        texts.addView(desc, dl);

        TextView meta = new TextView(act);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        meta.setTextColor(0xFF7A7A7A);
        meta.setSingleLine(true);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.topMargin = dp(4);
        texts.addView(meta, ml);

        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tl.leftMargin = dp(14);
        row.addView(texts, tl);

        row.setTag(new Holder(iconBox, iv, badge, mark, name, desc, meta));
        return row;
    }

    private static void bindRow(Holder h, Row r) {
        final Achievements.Entry e = r.e;
        final boolean hidden = e.hidden;
        final String hash = r.on ? e.icon : e.gray;

        // 图标底：已解锁亮色描边，未解锁暗色
        h.iconBox.setBackground(round(r.on ? CARD : 0xFF0B0B0B, dp(10), 1, r.on ? 0xFF343434 : 0xFF1B1B1B));
        int ip = dp(5);
        h.icon.setPadding(ip, ip, ip, ip);
        h.icon.setAlpha(r.on ? 1f : (hidden ? 0.32f : 0.9f));
        h.badge.setVisibility(r.on ? View.VISIBLE : View.GONE);
        h.mark.setVisibility(!r.on && hidden ? View.VISIBLE : View.GONE);

        boolean showReal = r.on || !hidden;
        h.name.setText(showReal ? e.name : "隐藏成就");
        h.name.setTextColor(r.on ? 0xFFF5F5F5 : (hidden ? 0xFF7E7E7E : 0xFF8E8E8E));
        if (showReal) {
            h.desc.setText(e.desc == null ? "" : e.desc);
            h.desc.setTextColor(r.on ? 0xFFADADAD : 0xFF5D5D5D);
        } else {
            h.desc.setText("继续游玩以解锁此成就。");
            h.desc.setTextColor(0xFF5D5D5D);
        }
        if (r.on) {
            String when = (r.when != null && r.when > 0) ? ("解锁于 " + Achievements.date(r.when)) : "已解锁";
            h.meta.setText(when);
            h.meta.setVisibility(View.VISIBLE);
        } else {
            h.meta.setVisibility(View.GONE);
        }

        h.icon.setTag(hash);
        Bitmap b = Achievements.peek(hash);
        if (b != null) {
            h.icon.setImageBitmap(b);
        } else {
            h.icon.setImageDrawable(null);
            final ImageView iv = h.icon;
            final android.content.Context ctx = act.getApplicationContext();
            pool.execute(new Runnable() {
                public void run() {
                    final Bitmap bm = Achievements.icon(ctx, hash);
                    if (bm == null || act == null) return;
                    act.runOnUiThread(new Runnable() {
                        public void run() {
                            if (hash.equals(iv.getTag())) iv.setImageBitmap(bm);
                        }
                    });
                }
            });
        }
    }

    /* ---------------- 初始化成就（0.4.53） ---------------- */

    /** 右上角「初始化成就」：先弹确认框（红色「确认初始化」/「取消」），确认后才清空记录。 */
    private static void onResetAll() {
        final int n = totalOn;
        if (n <= 0) {
            toast("还没有解锁任何成就，无需初始化");
            return;
        }
        try {
            AlertDialog dlg = new AlertDialog.Builder(act)
                    .setTitle("初始化成就记录？")
                    .setMessage("将清空本机已解锁的 " + n + " 项成就记录（含解锁时间），"
                            + "所有成就回到未解锁状态；之前拿过的成就重新达成时也会再次记录并弹窗。"
                            + "此操作不可恢复。\n\n"
                            + "只影响本机、不联网；游戏内存的旧解锁记录会在进入游戏后自动同步清理。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认初始化", new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface d, int w) {
                            doReset(n);
                        }
                    })
                    .create();
            dlg.show();
            try {
                android.widget.Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
                if (ok != null) ok.setTextColor(0xFFFF5555);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "reset dialog failed", t);
        }
    }

    private static void doReset(int n) {
        try {
            File f = new File(Launcher.userDir(act), Achievements.FILE);
            boolean gone = !f.exists() || f.delete();
            if (!gone) {
                FileOutputStream o = new FileOutputStream(f, false);
                try {
                    o.write(new byte[0]);
                } finally {
                    o.close();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "reset achievements failed", t);
            toast("初始化失败：无法删除 user/achievements.txt");
            return;
        }
        try {
            build();
            act.setContentView(root);
        } catch (Throwable t) {
            Log.w(TAG, "rebuild after reset failed", t);
        }
        toast("已初始化：清空了 " + n + " 项成就记录");
    }

    private static void toast(String s) {
        try {
            Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    /* ---------------- 数据与工具 ---------------- */

    private static final class Header {
        static final int SECTION_ON = 0, SECTION_OFF = 1, GROUP = 2;
        final int kind;
        final String title, sub;

        Header(int kind, String title, String sub) {
            this.kind = kind;
            this.title = title;
            this.sub = sub;
        }
    }

    private static final class Row {
        final Achievements.Entry e;
        final boolean on;
        final Long when;

        Row(Achievements.Entry e, boolean on, Long when) {
            this.e = e;
            this.on = on;
            this.when = when;
        }
    }

    private static final class Empty {
        final String title, sub;

        Empty(String title, String sub) {
            this.title = title;
            this.sub = sub;
        }
    }

    private static final class Holder {
        final FrameLayout iconBox;
        final ImageView icon;
        final TextView badge, mark, name, desc, meta;

        Holder(FrameLayout box, ImageView i, TextView b, TextView m, TextView n, TextView d, TextView t) {
            this.iconBox = box;
            this.icon = i;
            this.badge = b;
            this.mark = m;
            this.name = n;
            this.desc = d;
            this.meta = t;
        }
    }

    private static TextView link(String s, final Runnable r) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextColor(0xFFB8B8B8);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setPadding(dp(10), dp(6), dp(2), dp(6));
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                r.run();
            }
        });
        return t;
    }

    private static GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private static GradientDrawable round(int color, int radius, int strokeW, int strokeColor) {
        GradientDrawable d = round(color, radius);
        if (strokeW > 0) d.setStroke(strokeW, strokeColor);
        return d;
    }

    private static int dp(float v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
