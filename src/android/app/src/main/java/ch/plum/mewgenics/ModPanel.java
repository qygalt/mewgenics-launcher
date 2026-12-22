package ch.plum.mewgenics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 模组管理器：一屏列全部 mod，开关写 SharedPreferences，点「应用」才真正
 * 写回 resources.gpak（重写头部 + 末尾 data 段，约 18MB，秒级）。
 */
public final class ModPanel {

    private static final String TAG = "MewMods";
    private static final int BG = 0xFF080808;
    private static final int TEXT = 0xFFF2F2F2;
    private static final int MUTED = 0xFF8C8C8C;
    private static final int FAINT = 0xFF5A5A5A;
    private static final int LINE = 0xFF1E1E1E;

    private static Activity act;
    private static File gpak;
    private static Runnable onClose;
    private static List<Mods.Item> mods;
    /** 互斥组 id -> 显示名（清单里的 groups 段）。 */
    private static java.util.Map<String, String> groupNames = new java.util.HashMap<String, String>();

    private static FrameLayout root;
    private static FrameLayout mask;
    private static TextView maskTitle, maskBody, maskGo, maskCancel, applyBtn;
    private static Runnable maskAction;
    private static boolean isReady;
    /** 资源包现在是「data 段在末尾」的改造布局（游戏不接受，必须还原）。 */
    private static boolean layoutMod;
    /** 游戏目录（resources.gpak 所在目录），松散模组文件写在这里。 */
    private static File gameDir;
    /** 资源包诊断信息（条目数 / 大小 / 尾部异常字节），出问题时给用户看的。 */
    private static String pkgInfo = "";
    /** 资源包结构已损坏（条目表错乱/长度对不上），只能在界面上引导重新导入。 */
    private static boolean broken;
    private static boolean upgrading;
    private static boolean busy;
    /** 打开面板时解析好的条目表，供状态栏统计松散文件数量用（避免在 UI 线程重复解析）。 */
    private static Mods.Index ixCache;
    /** 烘焙内容的版本号。合并规则一改就 +1，装了新版会自动把 data 段重写一遍。 */
    private static final int MOD_BUILD = 28;

    private ModPanel() {
    }

    /**
     * 打开模组管理面板。
     *
     * <p>0.4.56：资源包解析（条目表 + data 段内容自检）挪到后台线程，先显示「正在读取资源包 …」。
     * 以前这段在 UI 线程同步跑，存储慢的机型上打开模组页会卡住几秒甚至 ANR。
     */
    public static void show(final Activity a, final File g, Runnable close) {
        act = a;
        gpak = g;
        gameDir = g == null ? null : g.getAbsoluteFile().getParentFile();
        onClose = close;
        upgrading = false;
        busy = false;
        ixCache = null;
        try {
            mods = Mods.load(a);
            try {
                groupNames = Mods.loadGroups(a);
            } catch (Throwable ignored) {
            }
            normalizeGroups();
            showLoading(a);
            new Thread(new Runnable() {
                public void run() {
                    Mods.Index got = null;
                    boolean ready = false, layout = false, brk = false;
                    String info = "";
                    try {
                        got = Mods.readIndex(g);
                        ready = true;
                        layout = got.ready;
                        info = pkgLine(got, g);
                        // 结构对不代表内容对：以前中断搬移过的包可能字节已经错位
                        String dataWarn = Mods.checkData(g, got);
                        if (dataWarn != null) {
                            brk = true;
                            info = dataWarn;
                        }
                    } catch (Mods.BrokenException e) {
                        ready = false;
                        layout = false;
                        brk = true;
                        info = e.getMessage();
                        Log.w(TAG, "broken", e);
                        Log.w(TAG, "mod broken", e);
                    } catch (Throwable t) {
                        ready = false;
                        layout = false;
                        brk = false;
                        info = "资源包读取失败：" + t.getMessage();
                        Log.w(TAG, "index", t);
                        Log.w(TAG, "mod index", t);
                    }
                    final Mods.Index fix = got;
                    final boolean fr = ready, fl = layout, fb = brk;
                    final String fi = info;
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (act != a || a.isFinishing()) return;
                            ixCache = fix;
                            isReady = fr;
                            layoutMod = fl;
                            broken = fb;
                            pkgInfo = fi;
                            try {
                                build();
                                a.setContentView(root);
                            } catch (Throwable t) {
                                Log.w(TAG, "build", t);
                                Log.w(TAG, "mod panel", t);
                                Toast.makeText(a, "模组管理器打开失败", Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
                }
            }, "mod-read").start();
        } catch (Throwable t) {
            Log.w(TAG, "show", t);
            Log.w(TAG, "mod panel", t);
            Toast.makeText(a, "模组管理器打开失败", Toast.LENGTH_SHORT).show();
        }
    }

    /** 读包期间先给一屏提示，避免白屏/卡住还以为死了。 */
    private static void showLoading(Activity a) {
        FrameLayout v = new FrameLayout(a);
        v.setBackgroundColor(BG);
        TextView t = new TextView(a);
        t.setText("正在读取资源包 …");
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        v.addView(t, lp);
        a.setContentView(v);
    }

    // ---------------------------------------------------------------- 界面

    private static String pkgLine(Mods.Index ix, File g) {
        String s = "资源包 " + String.format(java.util.Locale.US, "%.2f GB", g.length() / 1073741824.0)
                + " · " + ix.paths.size() + " 个文件";
        if (ix.tailExtra > 0) {
            s += " · 尾部附加 " + ix.tailExtra + " 字节";
        }
        return s;
    }

    private static void build() {
        root = new FrameLayout(act);
        root.setBackgroundColor(BG);

        final LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        final int padH = dp(22);
        final int padTop = dp(14);
        col.setPadding(padH, padTop, padH, dp(18));
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 游戏是沉浸式全屏，内容被画到状态栏底下，标题栏的「关闭」会被系统
        // 下拉条挡着点不到。按真实 inset 让出顶部（状态栏隐藏时 inset 为 0）。
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets ins) {
                int top = 0;
                try {
                    top = ins.getSystemWindowInsetTop();
                } catch (Throwable ignored) {
                }
                // 有些机型在沉浸式下上报的 inset 是 0，但顶部边缘仍被系统手势/
                // 下拉条拦着，所以最少也让 18dp
                // 有些 ROM 在沉浸式下上报的 inset 大得离谱，会把列表压成一小条；
                // 状态栏实际高度不会超过 48dp，这里上下都夹一下
                int add = Math.min(Math.max(top, dp(18)), dp(48));
                col.setPadding(padH, padTop + add, padH, dp(18));
                return ins;
            }
        });

        // 标题行：标题 + 全开 / 全关 / 关闭 —— 全塞进一行，底部不再占两行
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(act);
        t.setText("模组管理");
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(link("全开", new Runnable() {
            public void run() {
                setAll(true);
            }
        }));
        bar.addView(link("全关", new Runnable() {
            public void run() {
                setAll(false);
            }
        }));
        bar.addView(link("关闭", new Runnable() {
            public void run() {
                if (busy) {
                    return;
                }
                if (onClose != null) {
                    onClose.run();
                }
            }
        }));
        col.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 只留一行的说明（原来两段长文本，窄屏上会吃掉四五行高度）
        TextView hint = new TextView(act);
        hint.setText("点「应用」写入游戏目录，重进游戏生效 · 不修改资源包本体");
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hint.setSingleLine(true);
        hint.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.topMargin = dp(6);
        col.addView(hint, hl);

        // 列表
        ScrollView sv = new ScrollView(act);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (mods == null || mods.isEmpty()) {
            TextView empty = new TextView(act);
            empty.setText("没有找到模组清单（assets/mods/manifest.json）");
            empty.setTextColor(MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            list.addView(empty);
        } else {
            // 互斥组合成一行：同组只在第一次出现的位置画一行「选项」，其余成员不占行
            java.util.HashSet<String> drew = new java.util.HashSet<String>();
            for (int i = 0; i < mods.size(); i++) {
                Mods.Item m = mods.get(i);
                View v;
                if (m.inGroup()) {
                    if (!drew.add(m.group)) {
                        continue;
                    }
                    v = groupRow(m.group);
                } else {
                    v = row(m);
                }
                list.addView(v, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sl.topMargin = dp(6);
        col.addView(sv, sl);

        // 状态行 + 应用按钮
        TextView state = new TextView(act);
        state.setText("");
        state.setTextColor(FAINT);
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        state.setLineSpacing(0, 1.15f);
        state.setTag("state");
        LinearLayout.LayoutParams stl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stl.topMargin = dp(7);
        col.addView(state, stl);

        applyBtn = pill("应用", true, 15, new Runnable() {
            public void run() {
                onApply();
            }
        });
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        al.topMargin = dp(7);
        col.addView(applyBtn, al);

        refreshState();

        // 遮罩（确认 / 进度）
        mask = new FrameLayout(act);
        mask.setBackgroundColor(0xF2080808);
        mask.setVisibility(View.GONE);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(22), dp(24), dp(18));
        box.setBackground(round(0xFF121212, dp(12), dp(1), 0xFF2A2A2A));
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.leftMargin = dp(30);
        bl.rightMargin = dp(30);
        bl.gravity = Gravity.CENTER;
        mask.addView(box, bl);

        maskTitle = new TextView(act);
        maskTitle.setTextColor(TEXT);
        maskTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        maskTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(maskTitle);

        maskBody = new TextView(act);
        maskBody.setTextColor(MUTED);
        maskBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        maskBody.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.topMargin = dp(10);
        box.addView(maskBody, ml);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        btl.topMargin = dp(18);
        box.addView(btns, btl);

        maskCancel = pill("取消", false, 13, new Runnable() {
            public void run() {
                maskAction = null;
                hideMask();
            }
        });
        btns.addView(maskCancel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        maskGo = pill("确定", true, 13, new Runnable() {
            public void run() {
                Runnable r = maskAction;
                maskAction = null;
                hideMask();
                if (r != null) {
                    r.run();
                }
            }
        });
        LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        goLp.leftMargin = dp(10);
        btns.addView(maskGo, goLp);

        root.addView(mask, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private static View row(final Mods.Item m) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        // 上下 7dp：一行约 34dp，一屏能放十来个（原来 12dp＋大字号，一行近 50dp）
        box.setPadding(0, dp(7), 0, dp(7));

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        // 只要名字：描述、作者、版本这些文字都去掉，一屏能看清所有模组
        TextView name = new TextView(act);
        name.setText(m.name);
        name.setTextColor(0xFFDEDEDE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final FrameLayout sw = new FrameLayout(act);
        LinearLayout.LayoutParams swl = new LinearLayout.LayoutParams(dp(44), dp(24));
        swl.leftMargin = dp(12);
        sw.setLayoutParams(swl);
        final View knob = new View(act);
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(dp(18), dp(18));
        klp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        klp.leftMargin = dp(3);
        sw.addView(knob, klp);
        top.addView(sw);

        final Runnable paint = new Runnable() {
            public void run() {
                boolean on = pref(m.id, m.def);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(12));
                bg.setColor(on ? 0xFFFFFFFF : 0xFF2A2A2A);
                sw.setBackground(bg);
                GradientDrawable kd = new GradientDrawable();
                kd.setShape(GradientDrawable.OVAL);
                kd.setColor(on ? 0xFF0A0A0A : 0xFF8C8C8C);
                knob.setBackground(kd);
                knob.setTranslationX(on ? dp(20) : 0f);
            }
        };
        paint.run();

        View.OnClickListener flip = new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) {
                    return;
                }
                boolean on = !pref(m.id, m.def);
                setPref(m.id, on);
                paint.run();
                refreshState();
            }
        };
        box.setOnClickListener(flip);
        sw.setOnClickListener(flip);

        box.addView(top);
        box.addView(line());
        return box;
    }

    /**
     * 互斥组：一行里放「关 + 各档」的选项，点哪个就开哪个，其余自动关。
     * 组内成员改的是同一份数据的同一处，同时开只会互相覆盖，所以从界面上
     * 直接不给多选的机会（写盘那边也只会按最后生效的那档算）。
     */
    private static View groupRow(final String gid) {
        final List<Mods.Item> members = membersOf(gid);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(7), 0, dp(7));

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(act);
        String gn = groupNames.get(gid);
        name.setText(gn == null || gn.length() == 0 ? gid : gn);
        name.setTextColor(0xFFDEDEDE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 第 0 个是「关」（组内全关），后面依次是各档
        final List<TextView> chips = new ArrayList<TextView>();
        final List<Mods.Item> slots = new ArrayList<Mods.Item>();
        slots.add(null);
        for (int i = 0; i < members.size(); i++) {
            slots.add(members.get(i));
        }

        final Runnable paint = new Runnable() {
            public void run() {
                boolean anyOn = false;
                for (int i = 0; i < members.size(); i++) {
                    if (pref(members.get(i).id, members.get(i).def)) {
                        anyOn = true;
                        break;
                    }
                }
                for (int i = 0; i < chips.size(); i++) {
                    Mods.Item it = slots.get(i);
                    boolean sel = it == null ? !anyOn : pref(it.id, it.def);
                    styleChip(chips.get(i), sel);
                }
            }
        };

        View.OnClickListener pick = new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) {
                    return;
                }
                int idx = chips.indexOf(v);
                if (idx < 0) {
                    return;
                }
                Mods.Item want = slots.get(idx);
                for (int i = 0; i < members.size(); i++) {
                    Mods.Item it = members.get(i);
                    setPref(it.id, it == want);
                }
                paint.run();
                refreshState();
            }
        };

        for (int i = 0; i < slots.size(); i++) {
            TextView c = chipView(slots.get(i) == null ? "关" : slots.get(i).tag());
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(26));
            if (i > 0) {
                cl.leftMargin = dp(4);
            }
            c.setOnClickListener(pick);
            chips.add(c);
            top.addView(c, cl);
        }
        paint.run();

        box.addView(top);
        box.addView(line());
        return box;
    }

    private static List<Mods.Item> membersOf(String gid) {
        List<Mods.Item> out = new ArrayList<Mods.Item>();
        if (mods == null) {
            return out;
        }
        for (int i = 0; i < mods.size(); i++) {
            Mods.Item m = mods.get(i);
            if (m.inGroup() && gid.equals(m.group)) {
                out.add(m);
            }
        }
        return out;
    }

    private static TextView chipView(String text) {
        TextView v = new TextView(act);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setPadding(dp(8), 0, dp(8), 0);
        v.setClickable(true);
        v.setFocusable(true);
        return v;
    }

    private static void styleChip(TextView v, boolean on) {
        if (on) {
            v.setTextColor(0xFF0A0A0A);
            v.setBackground(round(0xFFFFFFFF, dp(8), 0, 0));
        } else {
            v.setTextColor(0xFFAFAFAF);
            v.setBackground(round(0xFF141414, dp(8), dp(1), 0xFF2E2E2E));
        }
    }

    /** 标题行右侧的小字按钮。 */
    private static TextView link(String text, final Runnable click) {
        TextView v = new TextView(act);
        v.setText(text);
        v.setTextColor(MUTED);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        v.setPadding(dp(8), dp(8), dp(2), dp(8));
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnClickListener(new View.OnClickListener() {
            public void onClick(View x) {
                click.run();
            }
        });
        return v;
    }

    /** 底部小字：显示资源包状态 / 已选数量。 */
    private static void refreshState() {
        View state = root == null ? null : root.findViewWithTag("state");
        if (!(state instanceof TextView)) {
            return;
        }
        TextView st = (TextView) state;
        if (broken) {
            st.setTextColor(0xFFB08040);
            st.setText(pkgInfo + "\n需要重新导入一次游戏数据（Mewgenics.exe 与 resources.gpak）");
            applyBtn.setText("重新导入游戏数据");
            return;
        }
        if (pkgInfo.startsWith("资源包读取失败")) {
            st.setTextColor(0xFFB08040);
            st.setText(pkgInfo + "\n点下方按钮重试；仍失败请重新导入游戏数据");
            applyBtn.setText("重新检查");
            return;
        }
        int on = 0;
        int rows = 0;
        java.util.HashSet<String> seenGroup = new java.util.HashSet<String>();
        if (mods != null) {
            for (int i = 0; i < mods.size(); i++) {
                Mods.Item m = mods.get(i);
                if (pref(m.id, m.def)) {
                    on++;
                }
                // 一组只算一行
                if (!m.inGroup() || seenGroup.add(m.group)) {
                    rows++;
                }
            }
        }
        if (layoutMod) {
            st.setTextColor(0xFFB08040);
            st.setText("资源包被改成了「data 段在末尾」的布局，游戏不认这种布局（会闪退）。\n"
                    + "点下面按钮把它还原成原版，约 1 分钟；还原后模组改用松散文件生效。");
            applyBtn.setText("还原原版布局");
            return;
        }
        st.setTextColor(FAINT);
        int loose = 0;
        try {
            loose = Mods.looseFiles(gameDir, ixCache);
        } catch (Throwable ignored) {
        }
        // 换过数据包（gpak 比上次应用模组的时间新）：游戏目录里那批松散文件还是
        // 上一版的，而松散文件优先于资源包生效。不重新应用一次，玩家看到的其实
        // 还是旧数据 —— 包括旧的钱包上限。这是「换了新包却没变化」的根因。
        long applied = Mods.looseStamp(gameDir);
        boolean stale = loose > 0 && gpak != null && applied > 0
                && gpak.lastModified() > applied + 2000L;
        /* 换的是**安装包**（不是数据包）时上面那条判断永远不会触发：
         * gpak 没动，可 APK 里的模组内容已经变了。玩家装上新版却「看不到新增内容」，
         * 原因就在这里 —— 游戏读的是游戏目录那批松散文件，它们还是上一版的。
         * 所以把「应用时的 APK versionCode」也存下来比一比，换了包就提示重新应用。
         * 老版本没存过这个值（默认 0）→ 也算不一致，提示一次，之后就准了。 */
        boolean apkStale = loose > 0 && sp().getInt("mod_applied_code", 0) != apkVersionCode();
        if (stale || apkStale) {
            st.setTextColor(0xFFB08040);
            st.setText((apkStale ? "安装包更新过了" : "数据包换过了")
                    + "，但游戏目录里还是上一版的 " + loose + " 个模组文件。\n"
                    + "这些文件优先于资源包生效 —— 不重写一次，玩到的其实还是旧数据"
                    + "（新加的模组内容、新加的说明文字都不会出现）。\n"
                    + "点下面的「重新应用」重写一遍（约半分钟）。");
            applyBtn.setText("重新应用");
            return;
        }
        st.setText("已开启 " + on + " 项 / 共 " + rows + " 项"
                + (loose > 0 ? " · 游戏目录里有 " + loose + " 个模组文件" : ""));
        applyBtn.setText("应用");
    }

    // ---------------------------------------------------------------- 动作

    /**
     * 旧版本可能把同组开了好几个：进来时收敛成一档。
     * 优先保留玩家亲手点过的那一档（偏好里有记录），都没点过才留第一个（默认档）——
     * 否则「选了 ×3 的人」升级后会被默默改回 1 次。
     */
    private static void normalizeGroups() {
        if (mods == null) {
            return;
        }
        java.util.LinkedHashMap<String, List<Mods.Item>> groups =
                new java.util.LinkedHashMap<String, List<Mods.Item>>();
        for (int i = 0; i < mods.size(); i++) {
            Mods.Item m = mods.get(i);
            if (!m.inGroup()) {
                continue;
            }
            List<Mods.Item> l = groups.get(m.group);
            if (l == null) {
                l = new ArrayList<Mods.Item>();
                groups.put(m.group, l);
            }
            l.add(m);
        }
        for (List<Mods.Item> l : groups.values()) {
            int onCount = 0;
            Mods.Item keep = null;
            for (int i = 0; i < l.size(); i++) {
                Mods.Item m = l.get(i);
                if (!pref(m.id, m.def)) {
                    continue;
                }
                onCount++;
                if (keep == null || (!explicit(keep.id) && explicit(m.id))) {
                    keep = m;
                }
            }
            if (onCount <= 1) {
                continue;
            }
            for (int i = 0; i < l.size(); i++) {
                Mods.Item m = l.get(i);
                if (m != keep) {
                    setPref(m.id, false);
                }
            }
        }
    }

    /** 这个模组的开关是否被玩家亲手动过（有偏好记录）。 */
    private static boolean explicit(String id) {
        try {
            return sp().contains("mod_" + id);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void setAll(boolean on) {
        if (busy || mods == null) {
            return;
        }
        java.util.HashSet<String> handled = new java.util.HashSet<String>();
        for (int i = 0; i < mods.size(); i++) {
            Mods.Item m = mods.get(i);
            if (!on) {
                setPref(m.id, false);
                continue;
            }
            if (!m.inGroup()) {
                setPref(m.id, true);
                continue;
            }
            if (!handled.add(m.group)) {
                continue;   // 这一组已经处理过
            }
            // 组内：保留当前选中的那一档；一档都没选才开第一个（默认档）
            List<Mods.Item> l = membersOf(m.group);
            Mods.Item keep = null;
            for (int k = 0; k < l.size(); k++) {
                if (pref(l.get(k).id, l.get(k).def)) {
                    keep = l.get(k);
                    break;
                }
            }
            if (keep == null && !l.isEmpty()) {
                keep = l.get(0);
            }
            for (int k = 0; k < l.size(); k++) {
                setPref(l.get(k).id, l.get(k) == keep);
            }
        }
        show(act, gpak, onClose);
    }

    private static void onApply() {
        if (busy) {
            return;
        }
        if (broken) {
            reimport();
            return;
        }
        if (pkgInfo.startsWith("资源包读取失败")) {
            show(act, gpak, onClose);
            return;
        }
        if (layoutMod) {
            askRestore();
            return;
        }
        checkVersionThenLoose();
    }

    /**
     * 应用前先核对数据版本。
     *
     * 模组里的 gon 是拿某个版本的 data 段烘焙出来的完整文件，写到 data/ 下会
     * 整份盖掉游戏自己的同名文件。版本不同时，游戏读到的就是「旧版结构」，
     * 事件 / 精英怪这些入口一进去就崩 —— 作者自己那台机器版本对得上，所以不崩。
     *
     * 比对用 dataHash（227 条的路径+长度），不用 dataOffset：后者会随条目重排
     * 整段变化，同一份数据在原版布局和重排布局下差 1.6 GB，拿它比必然误报。
     */
    private static void checkVersionThenLoose() {
        String need = Mods.expectedDataHash(act);
        String have = "";
        try {
            have = Mods.dataFingerprint(Mods.readIndex(gpak));
        } catch (Throwable ignored) {
        }
        // 清单里没有指纹（老版本 APK 的资产）或本地读不出来时，不拦
        if (need.length() == 0 || have.length() == 0 || need.equalsIgnoreCase(have)) {
            doLoose();
            return;
        }
        new AlertDialog.Builder(act)
                .setTitle("游戏数据版本对不上")
                .setMessage("这套模组是给另一个版本的 resources.gpak 做的。\n\n"
                        + "模组要求：" + need + "（data 段 " + Mods.expectedDataOffset(act) + " 起）\n"
                        + "你导入的：" + have + "\n\n"
                        + "版本不同时，进事件、遇到精英怪很可能直接闪退。\n"
                        + "建议换成和作者同一版本的游戏数据再导入；确认要用就点「仍然应用」。")
                .setPositiveButton("仍然应用", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        doLoose();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 把模组写成松散文件（只管 gameDir/data/...，不动资源包）。 */
    private static void doLoose() {
        showMask("正在应用模组", "把合并好的文件写到游戏目录…", false, null);
        busy = true;
        final boolean[] on = new boolean[mods.size()];
        for (int i = 0; i < mods.size(); i++) {
            on[i] = pref(mods.get(i).id, mods.get(i).def);
        }
        final List<Mods.Item> list = mods;
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                String msg = null;
                try {
                    msg = Mods.writeLoose(act, gameDir, gpak, list, on, new Mods.Progress() {
                        public void step(final String m, final float frac) {
                            act.runOnUiThread(new Runnable() {
                                public void run() {
                                    if (maskBody != null) {
                                        maskBody.setText(m + "\n" + Math.round(frac * 100) + "%");
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable t) {
                    Log.w(TAG, "loose", t);
                    Log.w(TAG, "mod loose", t);
                    err = t.getMessage();
                }
                final String e = err;
                final String ok = msg;
                act.runOnUiThread(new Runnable() {
                    public void run() {
                        busy = false;
                        if (e == null) {
                            for (int i = 0; i < list.size(); i++) {
                                setApplied(list.get(i).id, pref(list.get(i).id, list.get(i).def));
                            }
                            sp().edit().putString("mod_build", String.valueOf(MOD_BUILD))
                                    .putInt("mod_applied_code", apkVersionCode()).apply();
                            hideMask();
                            refreshState();
                            Toast.makeText(act, ok + "\n重进游戏生效", Toast.LENGTH_LONG).show();
                        } else {
                            showMask("应用失败", String.valueOf(e), false, null);
                        }
                    }
                });
            }
        }, "mod-loose").start();
    }

    private static void askRestore() {
        showMask("还原原版布局",
                "资源包现在是「data 段挪到末尾」的布局，游戏启动时会闪退。\n\n"
                        + "· 先把 data 段内容还原成原文件\n"
                        + "· 再把 data 段搬回原位、条目表恢复原版顺序\n"
                        + "· 约 1 分钟，不额外占用存储\n\n"
                        + "还原后游戏就能正常启动，模组改成松散文件生效。继续吗？",
                true, new Runnable() {
                    public void run() {
                        doRestore();
                    }
                });
    }

    private static void doRestore() {
        if (upgrading) {
            return;
        }
        upgrading = true;
        busy = true;
        showMask("正在还原资源包", "把 data 段搬回原位…\n0%", false, null);
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                boolean dead = false;
                try {
                    Mods.restore(act, gpak, new Mods.Progress() {
                        public void step(final String msg, final float frac) {
                            act.runOnUiThread(new Runnable() {
                                public void run() {
                                    if (maskBody != null) {
                                        maskBody.setText(msg + "\n" + Math.round(frac * 100) + "%");
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable t) {
                    Log.w(TAG, "restore", t);
                    Log.w(TAG, "mod restore", t);
                    dead = t instanceof Mods.BrokenException;
                    err = t.getMessage();
                }
                final String e = err;
                final boolean b = dead;
                act.runOnUiThread(new Runnable() {
                    public void run() {
                        upgrading = false;
                        busy = false;
                        if (e == null) {
                            layoutMod = false;
                            isReady = true;
                            try {
                                Mods.Index cix = Mods.readIndex(gpak);
                                pkgInfo = pkgLine(cix, gpak);
                            } catch (Throwable ignored) {
                            }
                            hideMask();
                            refreshState();
                            Toast.makeText(act, "资源包已还原成原版，现在可以进游戏了",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            if (b) {
                                broken = true;
                                pkgInfo = e;
                                refreshState();
                            }
                            showMask("还原失败", String.valueOf(e), false, null);
                        }
                    }
                });
            }
        }, "mod-restore").start();
    }

    // ---------------------------------------------------------------- 遮罩

    private static void showMask(String title, String body, boolean showCancel, Runnable action) {
        if (mask == null) {
            return;
        }
        maskTitle.setText(title);
        maskBody.setText(body);
        maskCancel.setVisibility(showCancel ? View.VISIBLE : View.GONE);
        maskGo.setText(showCancel ? "继续" : "好");
        maskAction = action;
        mask.setVisibility(View.VISIBLE);
        mask.bringToFront();
    }

    private static void hideMask() {
        if (mask != null) {
            mask.setVisibility(View.GONE);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static void reimport() {
        if (onClose != null) {
            onClose.run();
        }
        // 回到启动器后直接拉起「选文件夹」导入（原 mewlauncher.MewHome.importData 的等价物）
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
            act.startActivityForResult(i, 1);
        } catch (Throwable t) {
            Log.w(TAG, "reimport", t);
        }
    }

    private static boolean ready() {
        return isReady;
    }

    private static SharedPreferences sp() {
        return act.getSharedPreferences("mewgenics", Context.MODE_PRIVATE);
    }

    /** 当前安装包的 versionCode —— 用来判断「应用过模组之后又换了新包」。 */
    private static int apkVersionCode() {
        try {
            return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean pref(String id, boolean def) {
        try {
            return sp().getBoolean("mod_" + id, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static void setPref(String id, boolean on) {
        try {
            sp().edit().putBoolean("mod_" + id, on).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 上次真正写进包里的状态，用来判断要不要再写一遍。 */
    private static boolean lastApplied(String id, boolean def) {
        try {
            return sp().getBoolean("modapp_" + id, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static void setApplied(String id, boolean on) {
        try {
            sp().edit().putBoolean("modapp_" + id, on).apply();
        } catch (Throwable ignored) {
        }
    }

    private static TextView pill(String text, boolean solid, float size, final Runnable click) {
        TextView v = new TextView(act);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setClickable(true);
        v.setFocusable(true);
        int radius = dp(10);
        if (solid) {
            v.setTextColor(0xFF0A0A0A);
            v.setBackground(round(0xFFFFFFFF, radius, 0, 0));
        } else {
            v.setTextColor(0xFFE9E9E9);
            v.setBackground(round(0xFF141414, radius, dp(1), 0xFF2C2C2C));
        }
        v.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                click.run();
            }
        });
        return v;
    }

    private static View line() {
        View v = new View(act);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        return v;
    }

    private static GradientDrawable round(int color, int radius, int strokeW, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        if (strokeW > 0) {
            d.setStroke(strokeW, strokeColor);
        }
        return d;
    }

    private static int dp(float v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
