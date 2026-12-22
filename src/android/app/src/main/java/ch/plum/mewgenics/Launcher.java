package ch.plum.mewgenics;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.ApplicationExitInfo;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.util.Locale;

/**
 * 启动器：黑白极简版（对齐旧版 MewHome 的观感）。
 *
 * 只留三件事：① 数据状态 ② 开始游戏 / 导入 ③ 三个入口（存档、诊断、分辨率）。
 * 界面全部代码构建，不依赖 layout xml；aapt2 打包时把 assets/ 一起塞进去（mew_logo.png）。
 */
public class Launcher extends Activity {
    private static final int PICK_FOLDER = 1;
    private static final int PICK_SAVE_EXPORT = 3;
    private static final int PICK_SAVE_FILES = 4;   // 多选存档文件
    private static final int PICK_SAVE_TREE = 5;    // 选存档文件夹（整个 saves 目录）
    private static final int PICK_DATA_FILES = 6;   // 直接选数据包两个文件（绕开目录枚举）

    static final String PREFS = "mewgenics";
    /** 游戏进程（:game）自己写的偏好（首次提示、猫爪位置）。与启动器主偏好分开存，
     *  否则 Android 的 SharedPreferences 各自缓存，跨进程写会互相覆盖（0.4.39 进程隔离）。 */
    static final String PREFS_GAME = "mewgenics_game";
    static final String PREF_FULL_RES = "full_res";          // legacy boolean
    static final String PREF_RENDER_MODE = "render_mode";    // 0 = 1280p Perf, 1 = 1920p Std, 2 = Native
    static final String PREF_LOWMEM = "lowmem";              // 0 = 关, 1 = 省显存(半尺寸), 2 = 极省(+16位色), 3 = 极限(+贴图 0.25)
    /** 帧率：0 = 跟随屏幕刷新率, 1 = 60（默认）, 2 = 90, 3 = 120, 4 = 不限。 */
    static final String PREF_FPS_MODE = "fps_mode";
    static final String PREF_FILL = "fill_screen";           // 画面铺满（拉伸全屏），默认关：20:9 屏上等比放大必须裁上下 10%，玩家判定「没法玩」，已停用
    static final int FPS_FOLLOW = 0;
    /**
     * 默认 60。
     *
     * <p>v0.3.53 把默认设成「跟随屏幕」，本意是 120Hz 屏自动吃满，但实际后果是
     * **所有人都被推到了屏幕刷新率**：120Hz 机跑 120 帧，发热翻倍、很快降频，
     * 玩家感受到的反而是「比之前卡了」。高刷应该是一个主动选项，不是默认值。
     */
    static final int FPS_60 = 1;
    static final int FPS_UNLIMITED = 4;
    /** 帧率默认值从「跟随屏幕」改回 60 的一次性迁移标记。 */
    static final String PREF_FPS_MIGRATED = "fps_default_v56";
    static final String PREF_TOUCH_PILL = "touch_pill";      // floating R / M helper pill
    static final String PREF_RENDER_RESET = "render_reset_v43";  // one-shot: force native render
    static final String PREF_PILL_X = "pill_x";
    static final String PREF_PILL_Y = "pill_y";

    // 旧版配色
    private static final int BG = 0xFF080808;
    private static final int TEXT = 0xFFF3F3F3;
    private static final int MUTED = 0xFF8C8C8C;
    private static final int FAINT = 0xFF5C5C5C;

    private TextView status;          // 内部状态载体（不显示，sync() 转到界面上）
    private ProgressBar bar;          // 导入进度载体（不显示）
    private TextView titleView, subView, play, importBtn, foot1, foot2;
    private LinearLayout track;
    private View fill, rest;
    private GameImporter importer;
    private int pendingExportSlot = 0;
    private AlertDialog saveDialog;   // 存档面板（选完动作要主动关掉）
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** Where the game data is imported to (Launcher import, USB copy). */
    static File importDir(Activity a) { return new File(a.getExternalFilesDir(null), "game"); }
    /** Where Plum Hub's store puts the app's companion files (its OBB folder). */
    static File obbDir(Activity a) { return a.getObbDir(); }
    /**
     * The game data the game runs from: the imported copy, else the Plum Hub download.
     *
     * <p>0.4.56：先在导入目录里找（含多套了一层的子目录，如 game/Mewgenics/ —— 解压软件
     * 或文件管理器放数据时很常见），再找 Plum Hub 的 OBB 目录。只认最外层会表现为
     * 「文件明明在，启动器却一直显示尚未导入游戏数据」。
     */
    static File gameDir(Activity a) {
        File imp = importDir(a);
        File found = GameImporter.findGameDir(imp);
        if (found != null) return found;
        File obb = obbDir(a);
        if (obb != null) {
            found = GameImporter.findGameDir(obb);
            if (found != null) return found;
        }
        return imp;
    }
    static File userDir(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }

    /**
     * 帧率档位。0 = 跟随屏幕刷新率，1/2/3 = 60/90/120，4 = 不限。**默认 1（60）**。
     *
     * <p>v0.3.53 曾把默认设成「跟随屏幕」，结果 120Hz 机一律跑 120 帧，发热降频之后
     * 反而更卡 —— 高刷要留给愿意开的人自己选，默认必须是 60。
     * 老玩家 prefs 里没有这个键，等于保持以前锁 60 的手感，无回归。
     */
    static int getFpsMode(SharedPreferences prefs) {
        /* 一次性迁移：v0.3.53/54 把「跟随屏幕」当默认值，120Hz 机因此被推到 120 帧，
         * 发热降频后反而更卡。升级上来的机器如果还是 0（跟随），改回 60；
         * 迁移只跑一次，之后玩家自己选「跟随」不会被改回去。 */
        if (!prefs.getBoolean(PREF_FPS_MIGRATED, false)) {
            SharedPreferences.Editor e = prefs.edit().putBoolean(PREF_FPS_MIGRATED, true);
            if (prefs.getInt(PREF_FPS_MODE, FPS_60) == FPS_FOLLOW) {
                e.putInt(PREF_FPS_MODE, FPS_60);
            }
            e.apply();
        }
        int v = prefs.getInt(PREF_FPS_MODE, FPS_60);
        return (v < 0 || v > FPS_UNLIMITED) ? FPS_60 : v;
    }

    static int getRenderMode(SharedPreferences prefs) {
        if (prefs.contains(PREF_RENDER_MODE)) return prefs.getInt(PREF_RENDER_MODE, 2);
        // 全新安装默认「原生」：1920 档要把 Surface 钉死成 1920xN，一旦和窗口实际尺寸对不上，
        // 引擎按窗口重建渲染目标就会失败、画面大面积空白。先保证能显示，再让玩家自己往上调。
        return 2;
    }

    /**
     * v0.3.26 一次性迁移：把渲染分辨率强制重置为「原生」。
     * 只改默认值救不了老玩家 —— prefs 里只要存过 render_mode（哪怕误触过一次设置），
     * 默认值就永远轮不到。而 1920 档在部分机型上会把 Surface 钉成和窗口不一致的尺寸，
     * 导致主菜单和游戏内大面积空白。
     */
    static void migrateRenderMode(SharedPreferences prefs) {
        if (prefs.getBoolean(PREF_RENDER_RESET, false)) return;
        prefs.edit()
                .putInt(PREF_RENDER_MODE, 2)
                .putBoolean(PREF_FULL_RES, true)
                .putBoolean(PREF_RENDER_RESET, true)
                .apply();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Relaunched from the home screen while the game runs further up the same task: show the game.
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        importDir(this).mkdirs();
        userDir(this).mkdirs();
        // 一次性把渲染分辨率迁到原生，界面显示和实际生效才对得上
        migrateRenderMode(getSharedPreferences(PREFS, MODE_PRIVATE));
        // 旧版遗留的「画面铺满」键：0.4.39 起由启动器进程自己清（游戏在 :game 进程，不再跨进程写 prefs）
        try {
            SharedPreferences mp = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (mp.contains(PREF_FILL) || mp.contains("fill_buffer")) {
                mp.edit().remove(PREF_FILL).remove("fill_buffer").apply();
            }
        } catch (Throwable ignored) {
        }

        try {
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
            getWindow().getDecorView().setSystemUiVisibility(0);
        } catch (Throwable ignored) {}

        buildUi();
        refresh();
        noticeStaleMods();
        noticeLoadFailure();
    }

    /**
     * 装上新版安装包后，游戏目录里的模组松散文件还是上一版的 —— 它们优先于资源包，
     * 于是「新加的模组内容 / 新加的说明文字」在游戏里一概看不到（0.4.24 就栽在这）。
     * 这里只在启动器提示一次，真正的重写仍然由「模组」页那个按钮做（约半分钟）。
     */
    private void noticeStaleMods() {
        try {
            if (Mods.looseStamp(gameDir(this)) <= 0) {
                return;                              /* 从没应用过模组：游戏读资源包，不存在旧副本 */
            }
            int code;
            try {
                code = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
            } catch (Throwable t) {
                return;
            }
            if (getSharedPreferences("mewgenics", MODE_PRIVATE).getInt("mod_applied_code", 0) == code) {
                return;                              /* 应用时的包就是当前包 */
            }
            final SharedPreferences mp = getSharedPreferences("mewgenics", MODE_PRIVATE);
            if (mp.getInt("mod_stale_code", -1) == code) {
                return;                              /* 这一版已经提示过了，别每次开都弹 */
            }
            mp.edit().putInt("mod_stale_code", code).apply();
            new Handler().postDelayed(new Runnable() {
                public void run() {
                    Toast.makeText(Launcher.this,
                            "模组文件还是上一版的：请进「模组」页点一次「重新应用」，否则新内容不会生效",
                            Toast.LENGTH_LONG).show();
                }
            }, 700);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 界面

    private void buildUi() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(BG);
        col.setPadding(dp(24), dp(10), dp(24), dp(18));

        col.addView(space(12));

        // 官方白色字标
        ImageView logo = new ImageView(this);
        Bitmap bm = loadAsset("mew_logo.png");
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int maxW = Math.min(dp(190), (int) (dm.widthPixels * 0.5f));
        LinearLayout.LayoutParams llp =
                new LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (bm != null) {
            logo.setImageBitmap(bm);
            logo.setAdjustViewBounds(true);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            col.addView(logo, llp);
        } else {
            TextView t = new TextView(this);
            t.setText("MEWGENICS!");
            t.setTextColor(TEXT);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            col.addView(t, llp);
        }

        // 作者声明
        TextView tagline = new TextView(this);
        tagline.setText("此版本由B站UP主qygalt制作\n为爱发电 绝不收费\n如付费购买请立即申请退款");
        tagline.setTextColor(0xFF9A9A9A);
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tagline.setLineSpacing(dp(3), 1f);
        tagline.setIncludeFontPadding(false);
        LinearLayout.LayoutParams tagLp = wrap();
        tagLp.topMargin = dp(12);
        col.addView(tagline, tagLp);

        col.addView(divider(14, 4));

        // 状态标题
        titleView = new TextView(this);
        titleView.setTextColor(TEXT);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams t1 = wrap();
        t1.topMargin = dp(14);
        col.addView(titleView, t1);

        // 状态细节（等宽小字）
        subView = new TextView(this);
        subView.setTextColor(MUTED);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        subView.setTypeface(Typeface.MONOSPACE);
        subView.setLineSpacing(dp(3), 1f);
        subView.setMaxLines(2);
        subView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams t2 = wrap();
        t2.topMargin = dp(8);
        col.addView(subView, t2);

        // 3dp 细进度条
        track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(round(0xFF202020, 2));
        fill = new View(this);
        fill.setBackground(round(0xFFFFFFFF, 2));
        rest = new View(this);
        track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f));
        track.addView(rest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        LinearLayout.LayoutParams trl =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        trl.topMargin = dp(14);
        col.addView(track, trl);
        track.setVisibility(View.INVISIBLE);

        // 弹性空隙：内容不满一屏时把按钮压到底部
        col.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));

        // 主按钮
        play = pill("开始游戏", true, 16, new Runnable() {
            public void run() {
                if (importer != null) {
                    toast("正在导入游戏数据，稍等");
                    return;
                }
                if (!GameImporter.installed(gameDir(Launcher.this))) {
                    toast("请先导入游戏数据");
                    return;
                }
                startGame();
            }
        });
        col.addView(play, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        // 次按钮
        importBtn = pill("导入游戏数据", false, 14, new Runnable() {
            public void run() {
                if (importer != null) {
                    toast("正在导入游戏数据，稍等");
                    return;
                }
                pickImportMethod();
            }
        });
        LinearLayout.LayoutParams ilp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        ilp.topMargin = dp(12);
        col.addView(importBtn, ilp);

        // 存档管理：单入口，点开是槽位列表
        TextView saves = pill("存档管理（PC ↔ 手机）", false, 14, new Runnable() {
            public void run() {
                showSavePanel();
            }
        });
        LinearLayout.LayoutParams slp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        slp.topMargin = dp(10);
        col.addView(saves, slp);

        // 诊断信息：设备 / 数据 / 上次退出 / 日志尾巴，导出按钮在弹窗里
        TextView diag = pill("诊断信息（闪退排查）", false, 13, new Runnable() {
            public void run() {
                showDiag();
            }
        });
        LinearLayout.LayoutParams dlp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        dlp.topMargin = dp(8);
        col.addView(diag, dlp);

        // 模组管理：开关 mod、写松散文件（不碰 4.78 GB 资源包）
        TextView mods = pill("模组管理", false, 13, new Runnable() {
            public void run() {
                onMods();
            }
        });
        LinearLayout.LayoutParams mlp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        mlp.topMargin = dp(8);
        col.addView(mods, mlp);

        // 成就（0.4.50）：Steam 版同一套 326 项挑战的展示栏，进度来自游戏内的解锁记录
        TextView ach = pill(achLabel(), false, 13, new Runnable() {
            public void run() {
                onAchievements();
            }
        });
        LinearLayout.LayoutParams alp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        alp.topMargin = dp(8);
        col.addView(ach, alp);

        // 渲染分辨率：单行三态胶囊（1280 / 1920 / 原生）
        col.addView(renderRow(prefs),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 帧率：跟随屏幕 / 60 / 90 / 120 / 不限
        col.addView(fpsRow(prefs),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 低配兼容模式：给内存小的低端机更省内存的档位
        col.addView(lowmemRow(prefs),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 操作模式：标准（两段式左键）/ 虚拟鼠标（拖动式触摸板）
        final View clickRuleView = clickRuleRow(prefs);
        col.addView(modeRow(prefs, clickRuleView),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 点击判定：只是标准模式的细分档位，选虚拟鼠标时整行隐藏
        col.addView(clickRuleView,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 振动开关：单击 / 长按 / 右键等触感反馈
        col.addView(vibrateRow(prefs),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 隐藏猫爪：手柄玩家不需要屏幕上的右键钮，关掉更清爽
        col.addView(hidePadRow(prefs),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 史蒂文背景图：游戏画面两侧黑边换成史蒂文图装饰（只在宽屏有黑边时出现）
        // 画面铺满打开后就没有黑边了，这一行跟着隐藏 —— 两个开关是互斥的。
        final View stevenRow = sideBarRow(prefs);
        col.addView(stevenRow,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        // 画面铺满：整条实验作废（等比放大必须裁掉上下 10%，玩家判定没法玩），入口一并隐藏。
        // fillRow() 的实现和 native 那段代码都还留着，只在源码里开调试用，界面不再露出。
        View fillEntry = fillRow(prefs, stevenRow);
        fillEntry.setVisibility(View.GONE);
        col.addView(fillEntry,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), 0f));

        col.addView(divider(14, 0));

        foot1 = foot();
        foot1.setMaxLines(2);
        foot1.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams f1 = wrap();
        f1.topMargin = dp(12);
        col.addView(foot1, f1);

        foot2 = foot();
        LinearLayout.LayoutParams f2 = wrap();
        f2.topMargin = dp(5);
        col.addView(foot2, f2);

        status = new TextView(this);   // 只当字符串容器用
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setBackgroundColor(BG);
        sv.addView(col, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);
    }

    /** 单行三态：点一下在 1280 / 1920 / 原生 之间轮转。 */
    private View renderRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("渲染分辨率");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final int[] idx = {Math.max(0, Math.min(2, getRenderMode(prefs)))};
        final String[] labels = {"1280", "1920", "原生"};
        final String[] hints = {
            "宽度上限 1280，雨/大战最流畅；画面略软",
            "宽度上限 1920，清晰与流畅折中",
            "按屏幕原生像素渲染，最清晰也最吃 GPU"
        };
        chip.setText(labels[idx[0]]);
        hint.setText(hints[idx[0]]);

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                idx[0] = (idx[0] + 1) % 3;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putInt(PREF_RENDER_MODE, idx[0])
                        .putBoolean(PREF_FULL_RES, idx[0] == 2)
                        .apply();
                chip.setText(labels[idx[0]]);
                hint.setText(hints[idx[0]]);
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /**
     * 帧率：跟随屏幕 / 60 / 90 / 120 / 不限，点一下轮转。
     *
     * <p>以前是写死 60（那时为了压发热），但高刷屏的玩家想跑满，所以放回设置里。
     * 默认「跟随屏幕」：60 Hz 屏等于原来的 60，120 Hz 屏直接 120，不用任何人去改。
     */
    private View fpsRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("帧率");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final int[] idx = {getFpsMode(prefs)};
        final String[] labels = {"跟随", "60", "90", "120", "不限"};
        final String[] hints = {
            "跟着屏幕刷新率走：60Hz 屏 60 帧，120Hz 屏 120 帧",
            "锁 60 帧：最省电、最不烫，画面和以前一样",
            "锁 90 帧：比 60 顺一点，发热居中",
            "锁 120 帧：需要 120Hz 屏幕才看得出来，比较烫",
            "不限帧率：能跑多快跑多快，最烫、最费电"
        };
        chip.setText(labels[idx[0]]);
        hint.setText(hints[idx[0]]);

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                idx[0] = (idx[0] + 1) % 5;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putInt(PREF_FPS_MODE, idx[0]).apply();
                chip.setText(labels[idx[0]]);
                hint.setText(hints[idx[0]]);
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /**
     * 低配兼容模式：给内存小的低端机（4/6 GB）三档，点一下轮转。
     *
     * <p>0 = 关（标准省内存：贴图 0.5、曲线 2.5）；
     * 1 = 省显存（再开大纹理半尺寸，显存约 1/4）；
     * 2 = 极省（大纹理再降到 16 位色，显存约 1/8）。
     * 「省显存 / 极省」同时把贴图精度降到 0.25 —— 老版本「开」就是这个档，所以老用户的
     * 开关状态直接对上新档位，不用重设。
     */
    private View lowmemRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("低配兼容模式");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(64), dp(28)));

        /* 两档就够：第三、第四档（16 位色 / 贴图解析率 0.25）在真机上只多省
         * 二三十 MB，却各自能单独把场景画黑（图集是预乘 alpha，4 位 alpha 会让
         * rgb/=a 炸成黑白噪点；0.25 会让引擎按 0.25 烘焙地砖）。全部撤掉，
         * 老用户存的 2/3 直接归到「省显存」。 */
        final int[] idx = {Math.max(0, Math.min(1, prefs.getInt(PREF_LOWMEM, 0)))};
        final String[] labels = {"关", "省显存"};
        final String[] hints = {
            "标准省内存：画质最保真（纹理一点不动）",
            "图集边长减半：显存约 1/4，画面略软"
        };
        chip.setText(labels[idx[0]]);
        hint.setText(hints[idx[0]]);

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                idx[0] = (idx[0] + 1) % 2;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putInt(PREF_LOWMEM, idx[0]).apply();
                chip.setText(labels[idx[0]]);
                hint.setText(hints[idx[0]]);
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /** 操作模式：标准（两段式左键 + 猫爪右键）/ 虚拟鼠标（整屏触摸板）。 */
    private View modeRow(SharedPreferences prefs, final View clickRuleView) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("操作模式");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(76), dp(28)));

        final String[] values = {"standard", "virtual"};
        final String[] labels = {"标准", "虚拟鼠标"};
        final String[] hints = {
            "轻点=点击，长按看说明，猫爪=右键（推荐）",
            "整屏当触摸板：滑动移箭头，轻点=左键，按住再滑=拖动，猫爪按住=右键"
        };
        final boolean[] virtual = {"virtual".equals(prefs.getString("touch_mode", "standard"))};
        chip.setText(labels[virtual[0] ? 1 : 0]);
        hint.setText(hints[virtual[0] ? 1 : 0]);
        // 「点击判定」只是标准模式的细分档位：虚拟鼠标下整行没有意义，直接藏起来
        if (clickRuleView != null) {
            clickRuleView.setVisibility(virtual[0] ? View.GONE : View.VISIBLE);
        }

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                virtual[0] = !virtual[0];
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("touch_mode", values[virtual[0] ? 1 : 0]).apply();
                chip.setText(labels[virtual[0] ? 1 : 0]);
                hint.setText(hints[virtual[0] ? 1 : 0]);
                if (clickRuleView != null) {
                    clickRuleView.setVisibility(virtual[0] ? View.GONE : View.VISIBLE);
                }
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /** 点击判定：智能（地图一次、战斗先瞄再点，默认）/ 两段式（一律先瞄后点）/ 立即（按下就点）。 */
    private View clickRuleRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("点击判定");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final String[] labels = {"智能", "两段式", "立即"};
        final String[] hints = {
            "面板、按钮（含移动/技能/结束回合）、世界地图、家园都点一下就生效；只有战斗里点画面（地格、猫、敌人）才先瞄一下、同位置再点执行；按住拖动=拖拽；按住超 0.5 秒再松手只是看说明",
            "连面板也要点两下（最防误触，平时不建议）",
            "全部按下就点，不做任何防误触（觉得点两次烦就选这个，按住拖拽会变成按下即抓）"
        };
        final int[] idx = {Math.max(0, Math.min(2, prefs.getInt("click_rule", 0)))};
        chip.setText(labels[idx[0]]);
        hint.setText(hints[idx[0]]);

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                idx[0] = (idx[0] + 1) % 3;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putInt("click_rule", idx[0]).apply();
                chip.setText(labels[idx[0]]);
                hint.setText(hints[idx[0]]);
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /** 振动开关：触感反馈（单击 / 长按 / 右键等）。 */
    private View vibrateRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("触感振动");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final boolean[] on = {prefs.getBoolean("vibrate", true)};
        chip.setText(on[0] ? "开" : "关");
        hint.setText(on[0] ? "点按、右键有震动反馈" : "静默，不震动（更省电）");

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                on[0] = !on[0];
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean("vibrate", on[0]).apply();
                chip.setText(on[0] ? "开" : "关");
                hint.setText(on[0] ? "点按、右键有震动反馈" : "静默，不震动（更省电）");
            }
        });
        return row;
    }

    /** 隐藏猫爪：手柄玩家不需要屏幕上的右键钮。 */
    private View hidePadRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("隐藏猫爪");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        // show = 是否显示猫爪；hide_pad=true 表示隐藏。chip 直接反映「猫爪在不在」。
        final boolean[] show = {!prefs.getBoolean("hide_pad", false)};
        chip.setText(show[0] ? "开" : "关");
        hint.setText(show[0] ? "显示猫爪右键钮" : "已隐藏猫爪（适合手柄）");

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                show[0] = !show[0];
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean("hide_pad", !show[0]).apply();
                chip.setText(show[0] ? "开" : "关");
                hint.setText(show[0] ? "显示猫爪右键钮" : "已隐藏猫爪（适合手柄）");
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /**
     * 画面铺满（拉伸全屏）：宽屏手机上游戏只出 16:9，两侧黑边很大。
     *
     * <p>这版由 native 层把游戏自己算出来的那块「居中、比表面小」的视口改写成整块表面
     * （{@code W64_FILL_SCREEN}），画面被横向拉满 —— 黑边彻底没有，代价是横向多拉伸
     * 约 25%（20:9 的屏），2D 卡通画风几乎看不出来。
     *
     * <p>和「史蒂文背景图」互斥：铺满之后没有黑边可铺，那一行直接隐藏。
     */
    private View fillRow(SharedPreferences prefs, final View stevenRow) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("画面铺满全屏");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final boolean[] on = {prefs.getBoolean(PREF_FILL, false)};
        chip.setText(on[0] ? "开" : "关");
        hint.setText(on[0] ? "拉伸铺满 · 无黑边（横向轻微拉伸）" : "保持 16:9 · 两侧留黑边");
        if (stevenRow != null) {
            stevenRow.setVisibility(on[0] ? View.GONE : View.VISIBLE);
        }

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                on[0] = !on[0];
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(PREF_FILL, on[0]).apply();
                chip.setText(on[0] ? "开" : "关");
                hint.setText(on[0] ? "拉伸铺满 · 无黑边（横向轻微拉伸）" : "保持 16:9 · 两侧留黑边");
                if (stevenRow != null) {
                    stevenRow.setVisibility(on[0] ? View.GONE : View.VISIBLE);
                }
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    /** 史蒂文背景图：宽屏时把游戏画面两侧黑边换成史蒂文图装饰条。 */
    private View sideBarRow(SharedPreferences prefs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("史蒂文背景图");
        label.setTextColor(0xFFD6D6D6);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        texts.addView(label);
        final TextView hint = new TextView(this);
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hint.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams hl = wrap();
        hl.topMargin = dp(4);
        texts.addView(hint, hl);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chip = new TextView(this);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(0xFFE9E9E9);
        chip.setBackground(state(round(0xFF141414, dp(8)), round(0xFF242424, dp(8)),
                dp(1), 0xFF2C2C2C));
        row.addView(chip, new LinearLayout.LayoutParams(dp(56), dp(28)));

        final boolean[] on = {prefs.getBoolean("side_bars", true)};
        chip.setText(on[0] ? "开" : "关");
        hint.setText(on[0] ? "两侧黑边铺史蒂文图（渐变淡入）" : "黑边保持纯黑");

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                on[0] = !on[0];
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean("side_bars", on[0]).apply();
                chip.setText(on[0] ? "开" : "关");
                hint.setText(on[0] ? "两侧黑边铺史蒂文图（渐变淡入）" : "黑边保持纯黑");
                toast("下次进入游戏生效");
            }
        });
        return row;
    }

    @Override protected void onResume() {
        super.onResume();
        if (play != null && importer == null) refresh();
    }

    // ------------------------------------------------------------- 状态同步

    private void refresh() {
        File gd = gameDir(this);
        boolean ok = GameImporter.installed(gd);
        if (ok) {
            File g = new File(gd, "resources.gpak");
            String src = gd.getAbsolutePath().startsWith(importDir(this).getAbsolutePath())
                    ? "已导入" : "来自 Plum Hub";
            status.setText(String.format(Locale.ROOT, "已找到游戏数据（resources.gpak %.2f GB，%s）。",
                    g.length() / 1e9, src));
        } else {
            status.setText("还没有游戏数据，点「导入游戏数据」选 Mewgenics 文件夹。");
        }
        sync();
    }

    /** 把 status / bar 的内容搬到界面上（旧版是靠反射轮询，现在同包直接读）。 */
    private void sync() {
        if (titleView == null) return;
        boolean importing = bar.getVisibility() == View.VISIBLE;
        File gd = gameDir(this);
        boolean ok = GameImporter.installed(gd);

        if (importing) {
            titleView.setText("正在导入游戏数据");
            float f = bar.getMax() > 0 ? (float) bar.getProgress() / bar.getMax() : 0f;
            setFraction(f);
            track.setVisibility(View.VISIBLE);
            subView.setText(status.getText());
        } else {
            track.setVisibility(View.INVISIBLE);
            if (ok) {
                titleView.setText("准备就绪");
                subView.setText(status.getText());
            } else {
                titleView.setText("尚未导入游戏数据");
                subView.setText("需要 Mewgenics.exe 与 resources.gpak（约 5.1 GB）");
            }
        }

        play.setAlpha(!ok || importing ? 0.34f : 1f);
        importBtn.setAlpha(importing ? 0.4f : 1f);

        foot1.setText("存档 " + userDir(this).getAbsolutePath());
        File gpak = new File(gd, "resources.gpak");
        foot2.setText(String.format(Locale.ROOT, "v%s · 启动器 v20 · 数据 %.2f GB",
                versionName(), gpak.length() / 1073741824.0));
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "0.2.6";
        }
    }

    private void setFraction(float f) {
        if (f < 0f) f = 0f;
        if (f > 1f) f = 1f;
        ((LinearLayout.LayoutParams) fill.getLayoutParams()).weight = Math.max(f, 0.0001f);
        ((LinearLayout.LayoutParams) rest.getLayoutParams()).weight = Math.max(1f - f, 0.0001f);
        fill.requestLayout();
    }

    // ------------------------------------------------------------------ 面板

    /**
     * 存档：打开一个能看见按钮的面板。
     *
     * <p>以前用 AlertDialog 的「正文 + 列表项」，正文一长，列表就被挤没了 ——
     * 表现就是"打开了但找不到导入按钮"。现在改成自绘的一列按钮，每一行都带一行说明，
     * 而且导入成功会单独弹一个结果框（写清导入到哪个槽位）。
     */
    private void showSavePanel() {
        final File user = userDir(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(8), dp(16), dp(2));

        TextView head = new TextView(this);
        head.setText(SaveManager.allSlotsSummary(user));
        head.setTextColor(0xFFD6D6D6);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        head.setTypeface(Typeface.MONOSPACE);
        head.setLineSpacing(dp(3), 1f);
        col.addView(head, wrap());

        TextView note = new TextView(this);
        note.setText("导入会自动对齐 Steam ID、清掉 -wal/-shm 残留，旧存档先备份到 backups/。\n"
                + "导入前请先完全退出游戏（从最近任务划掉），否则新存档可能被游戏覆盖。\n"
                + "手动拷进来的文件若被系统加了 (1)，用最后一行「修复文件名」扶正。");
        note.setTextColor(FAINT);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        LinearLayout.LayoutParams nlp = wrap();
        nlp.topMargin = dp(6);
        nlp.bottomMargin = dp(10);
        col.addView(note, nlp);

        col.addView(saveRow("导入存档文件（.sav）",
                "选一个直接导入；一次选多个会按文件名自动分槽位", true,
                new Runnable() {
                    public void run() {
                        closeSaveDialog();
                        pickSaveFiles();
                    }
                }));
        col.addView(saveRow("导入整个 saves 文件夹",
                "选文件夹，自动找出里面所有 .sav，可挑一个或全部导入", false,
                new Runnable() {
                    public void run() {
                        closeSaveDialog();
                        pickSaveTree();
                    }
                }));
        col.addView(saveRow("导出存档到文件",
                "把某个槽位存成 .sav，给 PC 或旧版启动器用", false,
                new Runnable() {
                    public void run() {
                        closeSaveDialog();
                        pickSaveExportSlot();
                    }
                }));
        col.addView(saveRow("查看当前槽位",
                "看三个槽位的时间、大小和存档目录", false,
                new Runnable() {
                    public void run() {
                        closeSaveDialog();
                        showSlotInfo();
                    }
                }));
        col.addView(saveRow("修复文件名（手动拷进来的存档）",
                "把 steamcampaign01 (1).sav 这类带括号的名字扶正，游戏才认", false,
                new Runnable() {
                    public void run() {
                        closeSaveDialog();
                        fixStraySaves();
                    }
                }));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF0E0E0E);
        sv.addView(col, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        try {
            saveDialog = new AlertDialog.Builder(this)
                    .setTitle("存档管理")
                    .setView(sv)
                    .setPositiveButton("关闭", null)
                    .show();
        } catch (Throwable t) {
            toast("打不开存档面板：" + t);
        }
    }

    /** 存档面板里的一个动作行：标题 + 说明，整块可点。 */
    private View saveRow(String title, String sub, boolean primary, final Runnable click) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClickable(true);
        box.setFocusable(true);
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        int r = dp(10);
        if (primary) {
            box.setBackground(state(round(0xFFFFFFFF, r), round(0xFFCFCFCF, r), 0, 0));
        } else {
            box.setBackground(state(round(0xFF141414, r), round(0xFF242424, r),
                    dp(1), 0xFF2C2C2C));
        }

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(primary ? 0xFF0A0A0A : 0xFFE9E9E9);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(t, wrap());

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(primary ? 0xFF3D3D3D : FAINT);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        s.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams slp = wrap();
        slp.topMargin = dp(3);
        box.addView(s, slp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        box.setLayoutParams(lp);
        box.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                click.run();
            }
        });
        return box;
    }

    private void closeSaveDialog() {
        try {
            if (saveDialog != null) {
                saveDialog.dismiss();
                saveDialog = null;
            }
        } catch (Throwable ignored) {
        }
    }

    private void showSlotInfo() {
        File user = userDir(this);
        new AlertDialog.Builder(this)
                .setTitle("当前存档")
                .setMessage(SaveManager.allSlotsSummary(user)
                        + "\n\n目录：\n" + SaveManager.savesDir(user).getAbsolutePath())
                .setPositiveButton("知道了", null)
                .show();
    }

    /**
     * 扶正手动拷进来的存档：saves 目录里被系统改名成 "steamcampaign01 (1).sav" 的文件，
     * 游戏只认标准名，所以看起来"导入了但没生效"。这里让用户挑一个、按槽位扶正。
     */
    private void fixStraySaves() {
        final File user = userDir(this);
        final java.util.List<File> stray = SaveManager.straySaves(user);
        if (stray.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("没有需要修复的文件")
                    .setMessage("存档目录里没有名字不规范的 .sav。\n\n目录：\n"
                            + SaveManager.savesDir(user).getAbsolutePath())
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        final String[] items = new String[stray.size()];
        for (int i = 0; i < items.length; i++) {
            int slot = SaveManager.guessSlot(stray.get(i).getName());
            items[i] = stray.get(i).getName() + "\n→ 扶正为槽位 " + (slot + 1);
        }
        new AlertDialog.Builder(this)
                .setTitle("要扶正哪个文件？")
                .setMessage("槽位里原来的存档会先备份到 saves/backups/。")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        File f = stray.get(which);
                        int slot = SaveManager.guessSlot(f.getName());
                        SaveManager.Result r = SaveManager.adoptStray(user, f, slot);
                        refresh();
                        new AlertDialog.Builder(Launcher.this)
                                .setTitle(r.ok ? "已扶正" : "扶正失败")
                                .setMessage(r.message + "\n\n" + SaveManager.allSlotsSummary(user))
                                .setPositiveButton("好", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 模组管理：打开面板，关闭时重建启动器界面。 */
    private void onMods() {
        if (!GameImporter.installed(gameDir(this))) {
            toast("请先导入游戏数据");
            return;
        }
        ModPanel.show(this, new File(gameDir(this), "resources.gpak"), new Runnable() {
            public void run() {
                buildUi();
                refresh();
            }
        });
    }

    /** 成就展示栏（0.4.50）：目录 assets/ach/catalog.json + 游戏写的 user/achievements.txt。 */
    private void onAchievements() {
        AchievementPanel.show(this, new Runnable() {
            public void run() {
                buildUi();
                refresh();
            }
        });
    }

    private String achLabel() {
        try {
            Achievements.Catalog cat = Achievements.catalog(this);
            java.util.Map<String, Long> un = Achievements.readUnlocked(userDir(this));
            int n = 0;
            for (int i = 0; i < cat.items.size(); i++) {
                if (un.containsKey(cat.items.get(i).id)) n++;
            }
            return "成就（已解锁 " + n + " / " + cat.items.size() + "）";
        } catch (Throwable t) {
            return "成就";
        }
    }

    /** 诊断面板：设备 / 数据 / 上次退出 / 日志尾巴，导出按钮并进来。 */
    private void showDiag() {
        TextView tv = new TextView(this);
        tv.setText(diagText());
        tv.setTextColor(0xFFD6D6D6);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        int p = dp(16);
        tv.setPadding(p, p, p, p);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF111111);
        sv.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("诊断信息")
                .setView(sv)
                .setPositiveButton("导出诊断文件", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        exportLog();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * GPU / OpenGL ES 信息：启动器进程里临时建一个 1x1 pbuffer 上下文查询，用完立刻销毁。
     * 纯诊断用；任何设备/驱动失败都吞掉，返回一句「读不到」，绝不挡导出。
     */
    private String gpuInfo() {
        StringBuilder sb = new StringBuilder();
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                android.content.pm.ConfigurationInfo ci = am.getDeviceConfigurationInfo();
                if (ci != null) {
                    int v = ci.reqGlEsVersion;
                    sb.append("GLES ").append((v >> 16) & 0xffff).append('.').append(v & 0xffff);
                }
            }
        } catch (Throwable ignored) {
        }
        String gl = null;
        android.opengl.EGLDisplay dpy = null;
        android.opengl.EGLContext ctx = null;
        android.opengl.EGLSurface surf = null;
        try {
            dpy = android.opengl.EGL14.eglGetDisplay(0);   /* EGL_DEFAULT_DISPLAY */
            if (dpy != null && dpy != android.opengl.EGL14.EGL_NO_DISPLAY) {
                int[] maj = new int[2];
                if (android.opengl.EGL14.eglInitialize(dpy, maj, 0, maj, 1)) {
                    int[] cfgAttr = {
                            0x3040 /* EGL_RENDERABLE_TYPE */, 0x0040 /* EGL_OPENGL_ES3_BIT */,
                            0x3033 /* EGL_SURFACE_TYPE */, 0x0001 /* EGL_PBUFFER_BIT */,
                            0x3024 /* EGL_RED_SIZE */, 8, 0x3023 /* EGL_GREEN_SIZE */, 8,
                            0x3022 /* EGL_BLUE_SIZE */, 8, 0x3038 /* EGL_NONE */ };
                    android.opengl.EGLConfig[] cfgs = new android.opengl.EGLConfig[1];
                    int[] ncfg = new int[1];
                    if (android.opengl.EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, ncfg, 0) && ncfg[0] > 0) {
                        int[] ctxAttr = { 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 3, 0x3038 /* EGL_NONE */ };
                        ctx = android.opengl.EGL14.eglCreateContext(dpy, cfgs[0],
                                android.opengl.EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
                        int[] pb = { 0x3057 /* EGL_WIDTH */, 1, 0x3056 /* EGL_HEIGHT */, 1, 0x3038 /* EGL_NONE */ };
                        surf = android.opengl.EGL14.eglCreatePbufferSurface(dpy, cfgs[0], pb, 0);
                        if (ctx != null && ctx != android.opengl.EGL14.EGL_NO_CONTEXT && surf != null
                                && surf != android.opengl.EGL14.EGL_NO_SURFACE
                                && android.opengl.EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                            String vd = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_VENDOR);
                            String r = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_RENDERER);
                            String vv = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_VERSION);
                            gl = vd + " | " + r + " | " + vv;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            gl = "读取失败: " + t;
        } finally {
            try {
                if (dpy != null && dpy != android.opengl.EGL14.EGL_NO_DISPLAY) {
                    android.opengl.EGL14.eglMakeCurrent(dpy, android.opengl.EGL14.EGL_NO_SURFACE,
                            android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_CONTEXT);
                    if (surf != null) android.opengl.EGL14.eglDestroySurface(dpy, surf);
                    if (ctx != null) android.opengl.EGL14.eglDestroyContext(dpy, ctx);
                    android.opengl.EGL14.eglTerminate(dpy);
                }
            } catch (Throwable ignored) {
            }
        }
        if (gl != null) {
            if (sb.length() > 0) sb.append("  ");
            sb.append(gl);
        }
        return sb.length() == 0 ? "读不到" : sb.toString();
    }

    /** 一份 SharedPreferences 的全部键值（排序后输出）。 */
    private String prefsDump(String name) {
        StringBuilder sb = new StringBuilder();
        try {
            SharedPreferences p = getSharedPreferences(name, MODE_PRIVATE);
            java.util.Map<String, ?> m = p.getAll();
            if (m.isEmpty()) return "(空)\n";
            java.util.TreeMap<String, Object> t = new java.util.TreeMap<String, Object>(m);
            for (java.util.Map.Entry<String, Object> e : t.entrySet()) {
                sb.append("  ").append(e.getKey()).append(" = ").append(String.valueOf(e.getValue())).append('\n');
            }
        } catch (Throwable e) {
            sb.append("读取失败: ").append(e).append('\n');
        }
        return sb.toString();
    }

    /** 诊断包里不随日志变化的部分：设备 / 应用 / 游戏数据 / 设置 / 模组 / 存档。 */
    private String diagStaticText() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("【设备】\n");
            sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
            sb.append("Android ").append(Build.VERSION.RELEASE)
                    .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
                sb.append("ABI ").append(android.text.TextUtils.join("/", Build.SUPPORTED_ABIS)).append('\n');
            }
            DisplayMetrics dm = new DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            sb.append("屏幕 ").append(dm.widthPixels).append('x').append(dm.heightPixels)
                    .append("  dpi ").append(dm.densityDpi).append("  density ")
                    .append(String.format(Locale.ROOT, "%.2f", dm.density)).append('\n');
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                sb.append("内存 ").append(mi.totalMem / 1048576L).append(" MB，可用 ")
                        .append(mi.availMem / 1048576L).append(" MB，Java 堆 ")
                        .append(am.getMemoryClass()).append(" MB")
                        .append("，largeHeap+进程隔离(:game)")
                        .append('\n');
            }
            sb.append("GPU ").append(gpuInfo()).append('\n');
            sb.append("应用 v").append(versionName()).append("（code ").append(versionCode()).append("）\n");
            int mode = getRenderMode(getSharedPreferences(PREFS, MODE_PRIVATE));
            sb.append("渲染分辨率 ").append(mode == 0 ? "1280（性能）" : mode == 1 ? "1920（标准）" : "原生")
                    .append('\n');
        } catch (Throwable t) {
            sb.append("设备信息读取失败: ").append(t).append('\n');
        }

        sb.append("\n【游戏数据】\n");
        try {
            File g = new File(gameDir(this), "resources.gpak");
            sb.append(g.getAbsolutePath()).append('\n');
            sb.append("大小 ").append(String.format(Locale.ROOT, "%.2f GB", g.length() / 1073741824.0))
                    .append(g.isFile() ? "" : "（不存在）").append('\n');
            File exe = new File(gameDir(this), "Mewgenics.exe");
            sb.append("Mewgenics.exe ").append(exe.isFile() ? "已找到" : "缺失").append('\n');
            try {
                Mods.Index ix = Mods.readIndex(g);
                sb.append("条目表 ").append(ix.paths.size()).append(" 条，可读\n");
            } catch (Throwable t) {
                sb.append("条目表 读取失败：").append(t).append('\n');
            }
        } catch (Throwable t) {
            sb.append("资源包读取失败: ").append(t).append('\n');
        }

        sb.append("\n【模组】\n");
        try {
            long st = Mods.looseStamp(gameDir(this));
            sb.append("松散文件戳 ").append(st > 0 ? new java.util.Date(st).toString() : "无（未应用模组）")
                    .append("；当前包 code=").append(versionCode()).append('\n');
        } catch (Throwable t) {
            sb.append("读取失败: ").append(t).append('\n');
        }

        sb.append("\n【存档】\n");
        try {
            sb.append(SaveManager.allSlotsSummary(userDir(this))).append('\n');
        } catch (Throwable t) {
            sb.append("读取失败: ").append(t).append('\n');
        }

        sb.append("\n【设置（启动器进程）】\n").append(prefsDump(PREFS));
        sb.append("\n【设置（游戏进程 :game）】\n").append(prefsDump(PREFS_GAME));
        return sb.toString();
    }

    private String diagText() {
        StringBuilder sb = new StringBuilder(diagStaticText());

        sb.append("\n【上次退出】\n");
        if (Build.VERSION.SDK_INT >= 30) sb.append(ExitProbe.summary(this));
        else sb.append("Android 10 及以下读不到退出记录\n");

        sb.append("\n【运行日志】\n");
        sb.append(logTail(1200));

        sb.append("\n【上一局（卡死 / 闪退现场）】\n");
        sb.append(fileTail(new File(userDir(this), "runtime.prev.log"), 3000,
                "没有上一局日志（这是第一次启动）"));

        sb.append("\n【历史记录 keep.log（重启多次也不会丢）】\n");
        sb.append(fileTail(new File(userDir(this), "keep.log"), 2600,
                "还没有历史记录"));

        sb.append("\n【点击判定】\n");
        sb.append(fileTail(UiProbe.logFile(this), 900, "还没有判定记录（进一次游戏后才有）"));
        return sb.toString();
    }

    /** 读文件末尾若干字节，文件不存在时给一句人话。 */
    static String fileTail(File f, int max, String missing) {
        if (f == null || !f.isFile()) return missing + "\n";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long from = Math.max(0, len - max);
            byte[] buf = new byte[(int) (len - from)];
            raf.seek(from);
            raf.readFully(buf);
            String s = new String(buf, "UTF-8");
            return s.length() == 0 ? "(空)\n" : s + "\n";
        } catch (Throwable t) {
            return "日志读取失败: " + t + "\n";
        }
    }

    private String logTail(int max) {
        File f = new File(userDir(this), "runtime.log");
        if (!f.isFile()) return "没有 runtime.log（native 层可能还没跑到就退出了）\n";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long from = Math.max(0, len - max);
            byte[] buf = new byte[(int) (len - from)];
            raf.seek(from);
            raf.readFully(buf);
            String s = new String(buf, "UTF-8");
            return s.length() == 0 ? "(空)\n" : s + "\n";
        } catch (Throwable t) {
            return "日志读取失败: " + t + "\n";
        }
    }

    /** 把 native 运行日志 + 系统记录的进程退出原因写到「下载」目录。
     *  退出原因的 trace 是 protobuf 二进制，这里按原始字节写入，绝不按字符串解码，
     *  否则地址之类的二进制会被替换成 U+FFFD，就查不出崩溃点了。 */
    private void exportLog() {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(1 << 20);
        StringBuilder head = new StringBuilder();
        head.append("== Mewgenics 运行诊断包 ==\n");
        head.append("时间: ").append(new java.util.Date()).append("\n\n");
        head.append(diagStaticText());
        head.append("\n== 系统记录的退出原因（trace 为原始字节，保留地址）==\n");
        writeUtf8(bo, head.toString());
        if (Build.VERSION.SDK_INT >= 30) ExitProbe.write(this, bo);
        else writeUtf8(bo, "(Android 10 及以下拿不到)\n");
        writeUtf8(bo, "\n");

        File rlog = new File(userDir(this), "runtime.log");
        writeUtf8(bo, "== runtime.log (" + (rlog.isFile() ? rlog.length() : 0) + " 字节) ==\n");
        if (rlog.isFile()) {
            try (java.io.InputStream in = new java.io.FileInputStream(rlog)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            } catch (Exception e) {
                writeUtf8(bo, "(读取失败: " + e + ")\n");
            }
        } else {
            writeUtf8(bo, "(没有 runtime.log：native 层可能还没跑到就退出了)\n");
        }

        File plog = UiProbe.logFile(this);
        writeUtf8(bo, "\n== probe.log（点击判定原始数值，u=颜色数 d=主色占比 e=边缘比例 s=饱和度）("
                + (plog.isFile() ? plog.length() : 0) + " 字节) ==\n");
        if (plog.isFile()) {
            try (java.io.InputStream in = new java.io.FileInputStream(plog)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            } catch (Exception e) {
                writeUtf8(bo, "(读取失败: " + e + ")\n");
            }
        } else {
            writeUtf8(bo, "(还没有判定记录)\n");
        }

        /* 引擎真正编译的 GLSL 源码（v0.3.61 起 native 会 dump 到 user/shdump）。
         * 「水还是紫的」修了三轮，唯一说不清的就是「补丁到底有没有进显卡」——
         * 这里只列含水判定的那几个，一眼就能看出是修补版还是原版。 */
        File dump = MewActivity.shaderDumpDir(this);
        File[] gls = dump.listFiles();
        int gcount = gls == null ? 0 : gls.length;
        writeUtf8(bo, "\n== shader dump（引擎真正送进 glShaderSource 的 GLSL）(" + gcount + " 个文件) ==\n");
        if (gcount == 0) {
            writeUtf8(bo, "(没有 dump：native 没收到 W64_SHADER_DUMP，或这一局还没编译过 shader)\n");
        } else {
            int water = 0;
            StringBuilder sb = new StringBuilder();
            for (File f : gls) {
                String src = null;
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    byte[] buf = new byte[(int) Math.min(raf.length(), 65536)];
                    raf.readFully(buf);
                    src = new String(buf, "UTF-8");
                } catch (Throwable ignored) {
                }
                if (src == null || !src.contains("iswater")) continue;
                water++;
                sb.append(f.getName()).append(" · ").append(src.length()).append(" 字符 · ");
                /* v0.4.4 起两套判据都叫 purple()，靠标记区分是哪一代：
                 * v1 = r>.85 && b>.85 && g<.20（绝对阈值，稀释过的洋红会漏判 → 水是紫的）
                 * v2 = min(r,b)>.35 && g<min(r,b)*.5（比率判据，暗紫灰的墙不会误判）
                 * 分辨不出来的话，"水紫了"和"地板黑了"这两件事的复盘会一直混在一起。 */
                if (src.contains("WPFIX2") || src.contains("min(c.r,c.b)")) sb.append("已修补(v2 比率判据)");
                else if (src.contains("purple(")) sb.append("已修补(v1 绝对阈值)");
                else sb.append("原版（没补丁）");
                sb.append(src.contains(".99 && frag_color_main.g < .01") ? " · 仍含 .99/.01 判定" : " · 已无 .99 判定");
                sb.append('\n');
                /* es_ 版是 150→ES 3.20 翻译后的文本，格式会被重排，所以这里按
                 * 「判定那一行 / purple() 定义那一行」两种落点去找，别只认一种写法。 */
                int at = src.indexOf("purple(frag_color_main)");
                if (at < 0) at = src.indexOf("frag_color_main.r > .99");
                if (at < 0) at = src.indexOf("iswater = 1");
                if (at >= 0) {
                    int e = src.indexOf('\n', at);
                    if (e < 0 || e > at + 120) e = Math.min(src.length(), at + 120);
                    sb.append("    ").append(src.substring(at, e).trim()).append('\n');
                }
                int pd = src.indexOf("min(c.r,c.b)");
                if (pd >= 0) {
                    int b0 = src.lastIndexOf('\n', pd);
                    int e = src.indexOf('\n', pd);
                    if (b0 < 0) b0 = 0;
                    if (e < 0) e = Math.min(src.length(), pd + 90);
                    sb.append("    ").append(src.substring(b0, e).trim()).append('\n');
                }
            }
            writeUtf8(bo, "含 iswater 判定的 shader：" + water + " 个\n");
            writeUtf8(bo, sb.toString());
        }

        /* The hang scene lives in the previous session's log: this run already
         * renamed it to runtime.prev.log before touching runtime.log. */
        File prev = new File(userDir(this), "runtime.prev.log");
        writeUtf8(bo, "\n== runtime.prev.log（上一局，含卡死时的 [watch] 现场）("
                + (prev.isFile() ? prev.length() : 0) + " 字节) ==\n");
        if (prev.isFile()) {
            try (java.io.InputStream in = new java.io.FileInputStream(prev)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            } catch (Exception e) {
                writeUtf8(bo, "(读取失败: " + e + ")\n");
            }
        } else {
            writeUtf8(bo, "(没有上一局日志)\n");
        }

        /* Append-only copy: survives any number of relaunches, so a hang scene is
         * still here even if the player restarted a few times before exporting. */
        File keep = new File(userDir(this), "keep.log");
        writeUtf8(bo, "\n== keep.log（历史记录，永不删除；含每次卡死的 [watch] 现场）("
                + (keep.isFile() ? keep.length() : 0) + " 字节) ==\n");
        if (keep.isFile()) {
            try (java.io.InputStream in = new java.io.FileInputStream(keep)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            } catch (Exception e) {
                writeUtf8(bo, "(读取失败: " + e + ")\n");
            }
        } else {
            writeUtf8(bo, "(还没有历史记录)\n");
        }

        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, "Mewgenics-runtime.log");
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) { Toast.makeText(this, "无法创建文件", Toast.LENGTH_LONG).show(); return; }
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(bo.toByteArray());
            }
            Toast.makeText(this, "已导出到「下载」：Mewgenics-runtime.log", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e, Toast.LENGTH_LONG).show();
        }
    }

    static void writeUtf8(java.io.ByteArrayOutputStream bo, String s) {
        try { bo.write(s.getBytes("UTF-8")); } catch (Exception ignored) {}
    }

    /** 单独一层：ApplicationExitInfo 是 API 30 才有的类，放在内部类里避免低版本加载。 */
    static final class ExitProbe {
        static String summary(Activity a) {
            try {
                ActivityManager am = (ActivityManager) a.getSystemService(ACTIVITY_SERVICE);
                java.util.List<ApplicationExitInfo> list =
                        am.getHistoricalProcessExitReasons(a.getPackageName(), 0, 6);
                if (list == null || list.isEmpty()) return "(无记录)\n";
                StringBuilder sb = new StringBuilder();
                int n = 0;
                for (ApplicationExitInfo ei : list) {
                    int r = ei.getReason();
                    /* EXIT_SELF with status 0 is just "we quit normally"; status 3
                     * is the runtime's own w64_fatal() path (unknown guest address,
                     * untranslated instruction, ...) and is the most useful entry
                     * in the whole list -- never hide it. */
                    if (r == ApplicationExitInfo.REASON_EXIT_SELF) {
                        if (ei.getStatus() == 0) continue;
                    } else if (r == ApplicationExitInfo.REASON_USER_REQUESTED
                            || r == ApplicationExitInfo.REASON_USER_STOPPED) {
                        continue;
                    }
                    sb.append(reasonName(r));
                    if (r == ApplicationExitInfo.REASON_EXIT_SELF)
                        sb.append("(运行时主动退出，见日志里的 FATAL 行)");
                    try {
                        sb.append(" proc=").append(ei.getProcessName());
                    } catch (Throwable ignored) {
                    }
                    sb.append(" status=").append(ei.getStatus());
                    String d = ei.getDescription();
                    if (d != null && d.length() > 0) sb.append("  ").append(d);
                    sb.append('\n');
                    if (++n >= 4) break;
                }
                return n == 0 ? "只有正常退出记录\n" : sb.toString();
            } catch (Throwable t) {
                return "读取失败：" + t + "\n";
            }
        }

        static void write(Activity a, java.io.ByteArrayOutputStream bo) {
            try {
                ActivityManager am = (ActivityManager) a.getSystemService(ACTIVITY_SERVICE);
                java.util.List<ApplicationExitInfo> list =
                        am.getHistoricalProcessExitReasons(a.getPackageName(), 0, 5);
                if (list == null || list.isEmpty()) { writeUtf8(bo, "(无记录)\n"); return; }
                int i = 0;
                for (ApplicationExitInfo ei : list) {
                    writeUtf8(bo, "#" + (++i)
                            + " reason=" + reasonName(ei.getReason())
                            + " proc=" + ei.getProcessName()
                            + " status=" + ei.getStatus()
                            + " desc=" + ei.getDescription()
                            + " time=" + new java.util.Date(ei.getTimestamp()) + "\n");
                    try (java.io.InputStream in = ei.getTraceInputStream()) {
                        if (in != null) {
                            byte[] b = new byte[8192];
                            int n;
                            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                        }
                    } catch (Exception ignored) {}
                    writeUtf8(bo, "\n");
                }
            } catch (Exception e) {
                writeUtf8(bo, "(读取失败: " + e + ")\n");
            }
        }

        static String reasonName(int r) {
            switch (r) {
                case 1: return "EXIT_SELF";
                case 2: return "SIGNALED_native_crash";
                case 3: return "LOW_MEMORY";
                case 4: return "CRASH_java";
                case 5: return "CRASH_NATIVE";
                case 6: return "ANR";
                case 7: return "INITIALIZATION_FAILURE";
                case 8: return "PERMISSION_CHANGE";
                case 9: return "EXCESSIVE_RESOURCE_USAGE";
                case 10: return "USER_REQUESTED";
                case 11: return "USER_STOPPED";
                case 12: return "DEPENDENCY_DIED";
                case 13: return "OTHER";
                default: return "REASON_" + r;
            }
        }
    }

    // ------------------------------------------------------------- 控件小工具

    private TextView pill(String text, boolean solid, float size, final Runnable click) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setClickable(true);
        v.setFocusable(true);
        int radius = dp(10);
        if (solid) {
            v.setTextColor(0xFF0A0A0A);
            v.setBackground(state(round(0xFFFFFFFF, radius), round(0xFFCFCFCF, radius), 0, 0));
        } else {
            v.setTextColor(0xFFE9E9E9);
            v.setBackground(state(round(0xFF141414, radius), round(0xFF242424, radius),
                    dp(1), 0xFF2C2C2C));
        }
        v.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                click.run();
            }
        });
        return v;
    }

    private TextView foot() {
        TextView v = new TextView(this);
        v.setTextColor(0xFF4A4A4A);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        v.setTypeface(Typeface.MONOSPACE);
        v.setSingleLine(true);
        v.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        return v;
    }

    private View divider(int top, int bottom) {
        View v = new View(this);
        v.setBackgroundColor(0xFF202020);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        lp.topMargin = dp(top);
        lp.bottomMargin = dp(bottom);
        v.setLayoutParams(lp);
        return v;
    }

    private View space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private GradientDrawable round(int color, int radius, int strokeW, int strokeColor) {
        GradientDrawable d = round(color, radius);
        if (strokeW > 0) d.setStroke(strokeW, strokeColor);
        return d;
    }

    private StateListDrawable state(GradientDrawable normal, GradientDrawable pressed,
                                    int strokeW, int strokeColor) {
        StateListDrawable s = new StateListDrawable();
        if (strokeW > 0) {
            normal.setStroke(strokeW, strokeColor);
            pressed.setStroke(strokeW, strokeColor);
        }
        s.addState(new int[]{android.R.attr.state_pressed}, pressed);
        s.addState(new int[]{}, normal);
        return s;
    }

    private Bitmap loadAsset(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            return BitmapFactory.decodeStream(in);
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {}
        }
    }

    private void toast(String s) {
        try {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------- 交互动作

    /**
     * 开玩前的内存预检。
     *
     * <p>三份玩家日志里有两份死在「加载期被系统 LOW_MEMORY 杀掉」，共同点是**启动时系统
     * 就没剩下多少可用内存**（3.5 GB 机 avail 1482 MB、5.6 GB 机 avail 2406 MB），而游戏
     * 光加载就要 ~1.8 GB 堆 / ~3.3 GB RSS。以前的做法是硬着头皮加载 20 秒再被杀，玩家只
     * 看到「闪一下就回桌面」，还以为是自己装错了包。
     *
     * <p>所以这里在点「开始游戏」时先看一眼 MemAvailable：低于 2.9 GB 就直说清楚，
     * 让玩家先重启手机 / 清后台，也留一个「仍然进入」的口子给愿意赌的人。
     */
    private void startGame() {
        long availMb = -1, totalMb = -1;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            availMb = mi.availMem >> 20;
            totalMb = mi.totalMem >> 20;
        } catch (Throwable ignored) {
        }
        if (availMb >= 0 && availMb < 2900) {
            final boolean hopeless = availMb < 2100;
            new AlertDialog.Builder(this)
                    .setTitle(hopeless ? "内存不够，多半进不去" : "可用内存偏少")
                    .setMessage("现在系统只剩 " + availMb + " MB 可用内存（这台机器共 "
                            + totalMb + " MB）。\n\n"
                            + "游戏光是加载就要 3 GB 上下，内存不够时系统会在加载到一半时"
                            + "直接把游戏杀掉（桌面闪一下，没有报错）。\n\n"
                            + "建议先「重启手机」再进，重启后可用内存通常能到 "
                            + Math.max(3000, totalMb - 1400) + " MB 左右。\n\n"
                            + "仍然进入的话，请别切后台、别开小窗。")
                    .setPositiveButton("仍然进入", new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface d, int w) {
                            reallyStartGame();
                        }
                    })
                    .setNegativeButton("先不玩了", null)
                    .show();
            return;
        }
        reallyStartGame();
    }

    private void reallyStartGame() {
        startActivity(new Intent(this, MewActivity.class));
    }

    /**
     * 上一局如果连游戏镜像都没加载起来（旧安装包在 HarmonyOS 上 MAP_FIXED_NOREPLACE 返回
     * EEXIST 就是这种），native 会写一张便条；这里用对话框说清楚，而不是让玩家对着
     * 「闪一下回桌面」发呆。
     */
    private void noticeLoadFailure() {
        try {
            File f = new File(userDir(this), "load_failed.txt");
            if (!f.isFile()) return;
            f.delete();
            new AlertDialog.Builder(this)
                    .setTitle("上次没能启动游戏")
                    .setMessage("本地游戏镜像加载失败了。常见原因有两个：\n\n"
                            + "① 安装包不是最新的 —— 老版本在某些系统上会卡在镜像映射这一步"
                            + "（现在早已修好，装上最新安装包即可）；\n"
                            + "② 游戏目录里的 Mewgenics.exe 被换过或没拷全。\n\n"
                            + "先确认装的是最新安装包；如果刚更新过还是这样，用「诊断」导一份日志。")
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 选数据包的两种方式：
     * ① 选文件夹（常规做法，SAF 目录树）；
     * ② 直接选两个文件（0.4.56）—— 部分机型的文件管理器 SAF 实现不完整（列目录失败/返回空），
     *    选完文件夹会提示缺文件；改成直接勾选 Mewgenics.exe 与 resources.gpak 就绕开了目录枚举。
     */
    private void pickImportMethod() {
        new AlertDialog.Builder(this)
                .setTitle("导入游戏数据")
                .setMessage("① 选文件夹（推荐）：进到解压后的 Mewgenics 文件夹，点「使用此文件夹」。\n\n"
                        + "② 直接选文件：一次同时勾选 Mewgenics.exe 和 resources.gpak —— "
                        + "选文件夹提示缺文件、或文件管理器读不到目录时用这个。")
                .setPositiveButton("选文件夹", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        pickFolder();
                    }
                })
                .setNeutralButton("直接选文件", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        pickDataFiles();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, PICK_FOLDER);
        } catch (Throwable t) {
            toast("这台手机打不开文件夹选择器，请改用「直接选文件」");
            pickDataFiles();
        }
    }

    private void pickDataFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, PICK_DATA_FILES);
        } catch (Throwable t) {
            toast("打不开文件选择器：" + t);
        }
    }

    /** 选一个或多个 .sav 文件（换机 / 旧版启动器迁移用）。 */
    private void pickSaveFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK_SAVE_FILES);
    }

    /** 选整个 saves 文件夹，自动把里面的 .sav 都找出来。 */
    private void pickSaveTree() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(i, PICK_SAVE_TREE);
    }

    /** 多个存档逐个导入：按文件名自动对号入座（steamcampaign0N → 槽位 N）。 */
    private void importSaveUris(java.util.List<Uri> uris) {
        if (uris == null || uris.isEmpty()) {
            toast("没有选中文件。");
            return;
        }
        // 只选了一个：按文件名直接定槽位，导完再弹「导入成功」（不再先弹一次选槽位）
        if (uris.size() == 1) {
            importOneSave(uris.get(0));
            return;
        }
        toast("正在导入 " + uris.size() + " 个存档 …");
        new Thread(() -> {
            StringBuilder good = new StringBuilder();
            StringBuilder bad = new StringBuilder();
            boolean[] used = new boolean[SaveManager.SLOT_FILES.length];
            for (Uri u : uris) {
                String name = SaveManager.displayName(getContentResolver(), u);
                int slot = SaveManager.guessSlot(name);
                // 两个文件猜中同一个槽位时，后一个挪到下一个空位，别互相覆盖
                while (slot < used.length && used[slot]) slot++;
                if (slot >= used.length) slot = 0;
                used[slot] = true;
                SaveManager.Result r = SaveManager.importSave(getContentResolver(), u, userDir(this), slot);
                if (r.ok) {
                    if (good.length() > 0) good.append("、");
                    good.append("槽位 ").append(slot + 1);
                } else {
                    if (bad.length() > 0) bad.append("\n");
                    bad.append(name).append("：").append(r.message);
                }
            }
            final String okMsg = good.toString();
            final String badMsg = bad.toString();
            ui.post(() -> {
                refresh();
                String msg = okMsg.isEmpty() ? "没有导入成功。"
                        : "已导入 " + okMsg + "。";
                new AlertDialog.Builder(this)
                        .setTitle(badMsg.isEmpty() ? "存档已导入" : "导入结果")
                        .setMessage(msg + (badMsg.isEmpty() ? "" : "\n\n失败：\n" + badMsg))
                        .setPositiveButton("好", null)
                        .show();
                if (badMsg.isEmpty()) toast("导入成功");
            });
        }, "save-import").start();
    }

    /**
     * 选一个 .sav：按文件名（steamcampaign0N）自动定槽位，直接导入。
     * 成功弹「存档已导入」并写清是哪个槽位、多大、什么时候，还可以原地换个槽位。
     */
    private void importOneSave(final Uri uri) {
        final String name = SaveManager.displayName(getContentResolver(), uri);
        final int slot = SaveManager.guessSlot(name);
        toast("正在导入「" + name + "」到槽位 " + (slot + 1) + " …");
        new Thread(() -> {
            final SaveManager.Result r =
                    SaveManager.importSave(getContentResolver(), uri, userDir(this), slot);
            ui.post(() -> {
                refresh();
                if (!r.ok) {
                    new AlertDialog.Builder(this)
                            .setTitle("导入失败")
                            .setMessage(name + "\n\n" + r.message)
                            .setPositiveButton("知道了", null)
                            .setNeutralButton("选别的槽位", (d, w) -> askImportSlotAndRun(uri))
                            .show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("存档已导入")
                        .setMessage(r.message
                                + "\n\n" + SaveManager.slotSummary(userDir(this), slot)
                                + "\n\n打开游戏，在「继续」里选槽位 " + (slot + 1) + " 即可。")
                        .setPositiveButton("好", null)
                        .setNeutralButton("换个槽位", (d, w) -> askImportSlotAndRun(uri))
                        .show();
                toast("导入成功（槽位 " + (slot + 1) + "）");
            });
        }, "save-import").start();
    }

    /** 扫描选中的文件夹，列出里面所有 .sav 让用户选，或一次全导。 */
    private void scanTreeAndAsk(final Uri tree) {
        toast("正在扫描文件夹 …");
        new Thread(() -> {
            final java.util.List<Uri> found = SaveManager.findSaves(getContentResolver(), tree, 3);
            ui.post(() -> {
                if (found.isEmpty()) {
                    toast("这个文件夹（含子文件夹）里没找到 .sav 存档。");
                    return;
                }
                String[] items = new String[found.size()];
                for (int i = 0; i < found.size(); i++) {
                    items[i] = SaveManager.displayName(getContentResolver(), found.get(i));
                }
                try {
                    new AlertDialog.Builder(this)
                            .setTitle("找到 " + found.size() + " 个存档")
                            .setItems(items, (d, w) ->
                                    importSaveUris(java.util.Collections.singletonList(found.get(w))))
                            .setPositiveButton("全部导入", (d, w) -> importSaveUris(found))
                            .setNegativeButton("取消", null)
                            .show();
                } catch (Throwable t) {
                    toast("打不开列表：" + t);
                }
            });
        }, "save-scan").start();
    }

    private void pickSaveExportSlot() {
        String[] items = new String[SaveManager.SLOT_FILES.length];
        for (int i = 0; i < items.length; i++) items[i] = SaveManager.slotSummary(userDir(this), i);
        new AlertDialog.Builder(this)
                .setTitle("要导出哪个存档？")
                .setItems(items, (d, which) -> {
                    File f = SaveManager.slotFile(userDir(this), which);
                    if (!f.isFile() || f.length() == 0) {
                        toast("槽位 " + (which + 1) + " 是空的。");
                        return;
                    }
                    pendingExportSlot = which;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/octet-stream");
                    i.putExtra(Intent.EXTRA_TITLE, SaveManager.SLOT_FILES[which]);
                    startActivityForResult(i, PICK_SAVE_EXPORT);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askImportSlotAndRun(Uri srcUri) {
        final String name = SaveManager.displayName(getContentResolver(), srcUri);
        int suggested = SaveManager.guessSlot(name);
        String[] items = new String[SaveManager.SLOT_FILES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = SaveManager.slotSummary(userDir(this), i) + (i == suggested ? "  ★" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("把「" + name + "」导入到…")
                .setItems(items, (d, which) -> {
                    toast("正在导入存档到槽位 " + (which + 1) + " …");
                    new Thread(() -> {
                        final SaveManager.Result r =
                                SaveManager.importSave(getContentResolver(), srcUri, userDir(this), which);
                        ui.post(() -> {
                            refresh();
                            new AlertDialog.Builder(this)
                                    .setTitle(r.ok ? "存档已导入" : "导入失败")
                                    .setMessage(r.ok
                                            ? r.message + "\n\n" + SaveManager.slotSummary(userDir(this), which)
                                            : name + "\n\n" + r.message)
                                    .setPositiveButton("好", null)
                                    .show();
                            if (r.ok) toast("导入成功（槽位 " + (which + 1) + "）");
                        });
                    }, "save-import").start();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (req == PICK_SAVE_FILES) {
            // 多选时 getData() 是空的，文件都在 clipData 里
            java.util.ArrayList<Uri> list = new java.util.ArrayList<>();
            android.content.ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount(); i++) list.add(cd.getItemAt(i).getUri());
            } else if (uri != null) {
                list.add(uri);
            }
            importSaveUris(list);
            return;
        }
        if (req == PICK_DATA_FILES) {
            java.util.ArrayList<Uri> list = new java.util.ArrayList<>();
            android.content.ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount(); i++) list.add(cd.getItemAt(i).getUri());
            } else if (uri != null) {
                list.add(uri);
            }
            if (list.isEmpty()) {
                toast("没有选中文件");
                return;
            }
            runImport(false, null, list);
            return;
        }
        if (req == PICK_SAVE_TREE) {
            if (uri == null) return;
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {}
            scanTreeAndAsk(uri);
            return;
        }
        if (uri == null) return;
        if (req == PICK_SAVE_EXPORT) {
            int slot = pendingExportSlot;
            new Thread(() -> {
                SaveManager.Result r = SaveManager.exportSave(getContentResolver(), userDir(this), slot, uri);
                ui.post(() -> toast(r.message));
            }, "save-export").start();
            return;
        }
        if (req != PICK_FOLDER) return;
        runImport(true, uri, null);
    }

    /**
     * 跑一次导入（文件夹方式或直接选文件方式共用）。进度条按真实读到的字节走；
     * 失败弹完整说明（状态栏只有一行，长文案会被截掉），成功刷新主界面。
     */
    private void runImport(final boolean treeMode, final Uri treeUri, final java.util.List<Uri> files) {
        play.setAlpha(0.4f);
        importBtn.setAlpha(0.4f);
        bar.setVisibility(View.VISIBLE);
        bar.setProgress(0);
        sync();
        importer = new GameImporter(this, importDir(this), (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) Math.min(1000, done * 1000 / total) : 0);
            status.setText(String.format(Locale.ROOT, "正在复制 %s … %.2f%s%s", file, done / 1e9,
                    total > 0 ? String.format(Locale.ROOT, " / %.2f GB", total / 1e9) : " GB",
                    bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : ""));
            sync();
        }));
        new Thread(() -> {
            GameImporter.Result r = treeMode ? importer.importTree(treeUri) : importer.importFiles(files);
            ui.post(() -> {
                importer = null;
                bar.setVisibility(View.GONE);
                importBtn.setAlpha(1f);
                boolean ok = r.ok && GameImporter.installed(gameDir(Launcher.this));
                refresh();
                if (ok) {
                    status.setText(r.message + " 可以开始游戏了。");
                    sync();
                } else {
                    String msg = GameImporter.installed(gameDir(Launcher.this))
                            ? r.message + "\n\n数据文件其实还在，可以直接点「开始游戏」。"
                            : r.message;
                    try {
                        new AlertDialog.Builder(Launcher.this)
                                .setTitle("导入没成功")
                                .setMessage(msg)
                                .setPositiveButton("知道了", null)
                                .show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }, "import").start();
    }
}
