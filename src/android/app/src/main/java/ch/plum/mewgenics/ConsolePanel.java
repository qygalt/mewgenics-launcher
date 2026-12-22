package ch.plum.mewgenics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Random;

/**
 * 调试控制台（0.4.44 起，0.4.45 改成黑白涂鸦风，0.4.46 恢复分类页签 + 外框缩进）。
 *
 * <p>游戏内置了开发者控制台（glaiel::DebugConsole），PC 上在 settings.txt 写
 * {@code enable_debugconsole true} 后按 ` 键呼出、键盘输入命令回车执行。安卓上
 * 没有键盘、游戏自己的控制台字体也太小，所以这里只借用游戏的<strong>命令执行入口</strong>
 * （native 侧 console_bridge.c 调 DebugConsole::execute），界面用原生 View 自己画：
 * 纸白底 + 墨黑手绘边框（Doodle Drawable）+ 角色 logo，输出区 + 分类常用中文命令按钮 +
 * 自绘 ASCII 键盘 + 命令补全（不弹输入法，避免窗口被 IME 改尺寸把游戏的 Surface 搅乱）。
 *
 * <p>面板整体不从屏幕边到边：四周留出一圈空隙、外框是圆角粗墨线，避开手机屏幕的圆角，
 * 免得边角内容被系统裁掉。
 *
 * <p>唤醒：长按右上角的暂停/返回键（TouchController 里改的）。面板打开期间
 * TouchController.dispatch 直接放行触摸，由视图树把事件交给本面板。
 */
public final class ConsolePanel {
    private static final String TAG = "MewConsole";

    // ---- 黑白涂鸦调色板：纸白 + 墨黑，不再用彩色强调色
    private static final int PAPER = 0xFFF4F1E8;
    private static final int PAPER_HI = 0xFFFFFDF6;
    private static final int PAPER_LO = 0xFFE0DACB;
    private static final int INK = 0xFF161616;
    private static final int INK_SOFT = 0xFF514C44;
    private static final int INK_FAINT = 0xFF8C8679;
    private static final int SCRIM = 0x8C000000;

    private static final int OUT_MAX = 12000;

    private static Activity act;
    private static ViewGroup host;
    private static FrameLayout panel;
    private static Runnable onClose;

    private static TextView outView;
    private static ScrollView outScroll;
    private static final StringBuilder outBuf = new StringBuilder();
    private static TextView inputView;
    private static final StringBuilder cmdBuf = new StringBuilder();
    private static boolean busy;

    private static LinearLayout tabRow;
    private static FrameLayout midArea;
    private static ScrollView chipsScroll;
    private static Flow chipsFlow;
    private static LinearLayout kbBox;
    private static LinearLayout rowsBox;
    private static LinearLayout suggRow;
    private static HorizontalScrollView suggScroll;
    private static int tab;
    private static boolean keyboardUp;
    private static boolean shift;
    private static boolean symMode;

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ArrayList<String> history = new ArrayList<String>();
    private static int histPos;

    private static BitmapShader pawShader;

    private ConsolePanel() {
    }

    static boolean isOpen() {
        return panel != null;
    }

    // ------------------------------------------------------------------ 数据

    private static final class Cmd {
        final String label;
        final String cmd;
        final boolean confirm;

        Cmd(String label, String cmd) {
            this(label, cmd, false);
        }

        Cmd(String label, String cmd, boolean confirm) {
            this.label = label;
            this.cmd = cmd;
            this.confirm = confirm;
        }
    }

    private static final String[] CAT_NAMES = {"全局", "冒险", "战斗", "事件", "家园", "其他"};

    /** 常用命令（按页签分类，每个分类里越靠前越常用）：点一下直接执行，长按填进输入框改参数。 */
    private static final Cmd[][] CATS = {
            {
                    new Cmd("金币 +100", "ObtainCoins 100"),
                    new Cmd("金币 +1000", "ObtainCoins 1000"),
                    new Cmd("食物 +100", "ObtainFood 100"),
                    new Cmd("食物 +1000", "ObtainFood 1000"),
                    new Cmd("随机物品 ×5", "ObtainRandomItems 5"),
                    new Cmd("随机装备 ×5", "ObtainRandomItems bone_armor 5"),
                    new Cmd("解锁全部职业", "UnlockClass all"),
                    new Cmd("解锁冒险内容", "UnlockAllAdventureContent"),
                    new Cmd("解锁全部进度", "TriggerAllProgressionUnlocks", true),
                    new Cmd("跳过新手教程", "skip_tutorial"),
                    new Cmd("天数设为 12", "set_day 12"),
                    new Cmd("返回主菜单", "soft_reset", true),
                    new Cmd("列出全部命令", "listcmds"),
            },
            {
                    new Cmd("冒险成功", "debug_adventure_success"),
                    new Cmd("冒险失败", "debug_adventure_fail"),
                    new Cmd("解锁困难路线", "set_mapflag HardPathUnlocked"),
                    new Cmd("解锁下一章", "set_mapflag JunkyardUnlocked"),
                    new Cmd("下次事件成功", "force_next_event_result success"),
                    new Cmd("下次事件大失败", "force_next_event_result crit_fail"),
            },
            {
                    new Cmd("直接胜利", "win"),
                    new Cmd("秒杀全部敌人", "killall"),
                    new Cmd("敌人全部 1 血", "1hp"),
                    new Cmd("敌方 999 伤害", "999"),
                    new Cmd("一键神装", "swagout"),
                    new Cmd("无限行动/法力", "wtf"),
                    new Cmd("生成枪猫", "spawn GunCat"),
                    new Cmd("生成精英枪猫", "spawn GunCat elite"),
                    new Cmd("生成冠军枪猫", "spawn GunCat champion"),
                    new Cmd("控制全部敌人", "takeover"),
                    new Cmd("交还控制权", "untakeover"),
                    new Cmd("立刻结束大回合", "refresh_turns"),
                    new Cmd("召唤天气·雨", "weather rain"),
                    new Cmd("全局天气·热浪", "global HeatWave"),
            },
            {
                    new Cmd("事件成功", "force_result success"),
                    new Cmd("事件大失败", "force_result crit_fail"),
                    new Cmd("显示全部事件选项", "show_all_options"),
            },
            {
                    new Cmd("解锁全部房间", "upgrade_all_nobasement"),
                    new Cmd("房间 + 地下室", "upgrade_all"),
                    new Cmd("NPC 好感全满", "max_npc_favor all"),
                    new Cmd("房屋天气·雨", "house_weather Rain"),
                    new Cmd("播放结束日场景", "interstitial_test breed0"),
            },
            {
                    new Cmd("清除事件效果", "DebugClearCatTempEffects"),
                    new Cmd("列出全部命令", "listcmds"),
                    new Cmd("抓取现场日志", "#dump"),
                    new Cmd("清空本面板", "#clear"),
            },
    };

    /** 全部命令名（wiki Debug Console 页 + listcmds），用于输入时补全。 */
    private static final String[] ALL_CMDS = {
            "AddChapterWeather", "ObtainCoins", "ObtainFood", "ObtainItem", "ObtainItemSet",
            "ObtainRandomItems", "TriggerAllProgressionUnlocks", "TriggerProgressionUnlock",
            "UnlockAllAdventureContent", "UnlockClass", "calculate_combat_reward_averages_coins",
            "calculate_combat_reward_averages_food", "clear", "clear_history", "clear_macros",
            "crash", "crash_silent", "debug_bitmap_atlas_cpu_memory_use", "debug_deconstruct_item_pools",
            "debug_list_loaded_files", "debug_memory_tesselate_everything",
            "debug_output_loaded_bitmap_atlas_pages", "debug_sfx_memory_use", "end_recording_macro",
            "english_word_count", "freeze", "hidedebug", "list_steam_friends", "listcmds", "macro",
            "nofilter", "record_macro", "save_commands_as_macro", "set_day", "set_language",
            "showdebug", "skip_tutorial", "soft_reset", "soundevent_debug", "toggle_cursor_mode",
            "toggle_filter", "trigger_butterfly_effect", "vsync",
            "set_mapflag", "clear_mapflag", "debug_adventure_fail", "debug_adventure_success",
            "force_next_event", "force_next_event_result",
            "1hp", "999", "benchmark", "bind", "bind_passive", "equip", "fuzz_test", "fuzz_test_fast",
            "gen_character_tags_list", "gen_status_missing_icons_file",
            "gen_status_tooltips_placeholder_file", "global", "killall", "load", "music", "mutate",
            "nohud", "passive", "play_sound", "refresh_turns", "replay_test", "replay_test_fast",
            "replay_test_full", "spawn", "spawntile", "status", "stress_test", "stress_test_fast",
            "swagout", "takeover", "tileset", "untakeover", "voice", "weather", "win", "wtf", "zoomout",
            "force_result", "show_all_options",
            "get_furniture", "get_rare_furniture", "house_boss_event", "house_weather",
            "interstitial_test", "max_npc_favor", "spawn_custom_stray", "upgrade", "upgrade_all",
            "upgrade_all_nobasement",
            "DebugClearCatTempEffects", "noui", "sequence", "movieclip", "go", "lookup",
    };

    /** 输入参数时的常用词（工程里最常敲的那几个）。 */
    private static final String[] TOKENS = {
            "100", "1000", "10", "5", "7", "all", "Rain", "success", "crit_fail", "true", "false",
            "on", "off", "elite", "champion", "GunCat", "Baby", "Ankh", "bone_armor",
            "HardPathUnlocked", "JunkyardUnlocked", "HealTile", "FireTile",
    };

    // ------------------------------------------------------------------ 开关

    static void show(Activity a, ViewGroup layout, Runnable closed) {
        if (panel != null || a == null || layout == null) return;
        act = a;
        host = layout;
        onClose = closed;
        tab = 0;
        keyboardUp = false;
        shift = false;
        symMode = false;
        busy = false;
        try {
            build();
            layout.addView(panel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            panel.bringToFront();
        } catch (Throwable t) {
            Log.w(TAG, "show failed", t);
            panel = null;
            act = null;
            host = null;
            onClose = null;
            return;
        }
        selectTab(0);
        setKeyboard(false);
        refreshInput();
        appendOut("Mewgenics 调试控制台\n点上方分类切页；点按钮直接执行，长按按钮把命令填进输入框，改完参数再点「执行」。\n");
        boolean ready = false;
        try {
            ready = MewActivity.nativeConsoleReady();
        } catch (Throwable ignored) {
        }
        if (!ready) appendOut("（还没找到游戏的控制台对象：游戏可能还在加载，等进入游戏后再试）\n");
        appendOut("手动输入：点输入框弹出键盘，敲命令/参数时上方会给补全；参数区分大小写。\n\n");
        Log.i(TAG, "console opened");
    }

    /** 视图树被重建时调用：把旧面板丢掉（不回调 onClose，不碰 TouchController 状态）。 */
    static void dismiss() {
        try {
            if (panel != null && panel.getParent() instanceof ViewGroup) {
                ((ViewGroup) panel.getParent()).removeView(panel);
            }
        } catch (Throwable ignored) {
        }
        panel = null;
        outView = null;
        outScroll = null;
        chipsFlow = null;
        chipsScroll = null;
        midArea = null;
        kbBox = null;
        rowsBox = null;
        suggRow = null;
        suggScroll = null;
        inputView = null;
        tabRow = null;
    }

    private static void close() {
        Runnable cb = onClose;
        try {
            if (panel != null && panel.getParent() instanceof ViewGroup) {
                ((ViewGroup) panel.getParent()).removeView(panel);
            }
        } catch (Throwable ignored) {
        }
        panel = null;
        act = null;
        host = null;
        onClose = null;
        Log.i(TAG, "console closed");
        if (cb != null) {
            try {
                cb.run();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ 界面

    private static void build() {
        outBuf.setLength(0);
        cmdBuf.setLength(0);
        panel = new FrameLayout(act);
        panel.setBackgroundColor(SCRIM);
        panel.setClickable(true);
        panel.setFocusable(true);

        // 外框：四周留空避开屏幕圆角，粗墨线圆角边框（纸面底纹用爪印 tile 填充）
        FrameLayout frame = new FrameLayout(act);
        frame.setBackground(new Doodle(PAPER, INK, dp(3.6f), dp(22), 0f, 9, pawShader()));
        frame.setPadding(dp(11), dp(10), dp(11), dp(11));
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        fl.leftMargin = dp(12);
        fl.topMargin = dp(12);
        fl.rightMargin = dp(12);
        fl.bottomMargin = dp(14);
        panel.addView(frame, fl);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        frame.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶栏：Mewgenics logo（描成墨黑）+ 「调试控制台」黑底白字贴纸 + 关闭
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        Drawable logo = loadTintedAsset("mew_logo.png", INK, 255);
        if (logo != null) {
            ImageView iv = new ImageView(act);
            iv.setImageDrawable(logo);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int lh = dp(24);
            int lw = Math.round(lh * 1162f / 240f);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(lw, lh);
            llp.rightMargin = dp(9);
            head.addView(iv, llp);
        } else {
            TextView lg = new TextView(act);
            lg.setText("Mewgenics!");
            lg.setTextColor(INK);
            lg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            lg.setTypeface(Typeface.create("sans-serif-black", Typeface.BOLD));
            lg.setSingleLine(true);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.rightMargin = dp(9);
            head.addView(lg, llp);
        }

        TextView tag = new TextView(act);
        tag.setText("调试控制台");
        tag.setTextColor(PAPER_HI);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tag.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        tag.setGravity(Gravity.CENTER);
        tag.setSingleLine(true);
        tag.setPadding(dp(9), dp(4), dp(9), dp(4));
        tag.setBackground(new Doodle(INK, INK, 0f, dp(4), 0f, 3));
        tag.setRotation(-2.5f);
        head.addView(tag);

        View spacer = new View(act);
        head.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView closeBtn = inkBtn("关闭", INK, PAPER_HI, new Runnable() {
            public void run() {
                close();
            }
        });
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        head.addView(closeBtn, cl);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        // 输出
        outScroll = new ScrollView(act);
        outScroll.setBackground(new Doodle(PAPER_HI, INK, dp(1.6f), dp(7), 0f, 5));
        outScroll.setVerticalScrollBarEnabled(true);
        outView = new TextView(act);
        outView.setTextColor(INK);
        outView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        outView.setTypeface(Typeface.MONOSPACE);
        outView.setLineSpacing(0f, 1.15f);
        outView.setPadding(dp(10), dp(8), dp(10), dp(8));
        outScroll.addView(outView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams ol = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        ol.topMargin = dp(8);
        card.addView(outScroll, ol);

        // 输入行
        LinearLayout inputRow = new LinearLayout(act);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputView = new TextView(act);
        inputView.setHint("点这里输入命令，如 spawn GunCat");
        inputView.setHintTextColor(INK_FAINT);
        inputView.setTextColor(INK);
        inputView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        inputView.setTypeface(Typeface.MONOSPACE);
        inputView.setSingleLine(true);
        inputView.setGravity(Gravity.CENTER_VERTICAL);
        inputView.setPadding(dp(10), 0, dp(10), 0);
        inputView.setBackground(new Doodle(PAPER_HI, INK, dp(1.6f), dp(6), 0f, 7));
        inputView.setClickable(true);
        inputView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                setKeyboard(!keyboardUp);
            }
        });
        inputRow.addView(inputView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        TextView execBtn = inkBtn("执行", INK, PAPER_HI, new Runnable() {
            public void run() {
                execInput();
            }
        });
        LinearLayout.LayoutParams el = new LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.MATCH_PARENT);
        el.leftMargin = dp(8);
        inputRow.addView(execBtn, el);
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        il.topMargin = dp(8);
        card.addView(inputRow, il);

        // 分类页签
        HorizontalScrollView tabScroll = new HorizontalScrollView(act);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabRow = new LinearLayout(act);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabScroll.addView(tabRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        for (int i = 0; i < CAT_NAMES.length; i++) {
            final int idx = i;
            TextView t = new TextView(act);
            t.setText(CAT_NAMES[i]);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setPadding(dp(13), 0, dp(13), 0);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            t.setClickable(true);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    selectTab(idx);
                }
            });
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
            tl.rightMargin = dp(7);
            tl.topMargin = dp(2);
            tl.bottomMargin = dp(5);
            tabRow.addView(t, tl);
        }
        LinearLayout.LayoutParams tsl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(35));
        tsl.topMargin = dp(8);
        card.addView(tabScroll, tsl);

        // 中区：当前分类的常用命令（可滚动） 或 键盘
        midArea = new FrameLayout(act);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.32f);
        ml.topMargin = dp(5);
        card.addView(midArea, ml);

        chipsScroll = new ScrollView(act);
        chipsScroll.setVerticalScrollBarEnabled(false);
        chipsFlow = new Flow(act);
        chipsFlow.setPadding(dp(2), dp(2), dp(2), dp(4));
        chipsScroll.addView(chipsFlow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        midArea.addView(chipsScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        kbBox = new LinearLayout(act);
        kbBox.setOrientation(LinearLayout.VERTICAL);
        suggScroll = new HorizontalScrollView(act);
        suggScroll.setHorizontalScrollBarEnabled(false);
        suggRow = new LinearLayout(act);
        suggRow.setOrientation(LinearLayout.HORIZONTAL);
        suggRow.setGravity(Gravity.CENTER_VERTICAL);
        suggScroll.addView(suggRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        kbBox.addView(suggScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(31)));
        rowsBox = new LinearLayout(act);
        rowsBox.setOrientation(LinearLayout.VERTICAL);
        kbBox.addView(rowsBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        midArea.addView(kbBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rebuildKeys();
    }

    /** 小号墨线按钮：白底或黑底，自带手绘边框和错位墨影。 */
    private static TextView inkBtn(String text, int fill, int textColor, final Runnable r) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(textColor);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(10), 0, dp(10), 0);
        t.setBackground(new Doodle(fill, INK, dp(1.5f), dp(6), dp(1.6f), 11 + (text.hashCode() & 0x3f)));
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    r.run();
                } catch (Throwable t) {
                    Log.w(TAG, "click failed", t);
                }
            }
        });
        return t;
    }

    private static void selectTab(int idx) {
        idx = Math.max(0, Math.min(CAT_NAMES.length - 1, idx));
        tab = idx;
        if (tabRow != null) {
            for (int i = 0; i < tabRow.getChildCount(); i++) {
                View v = tabRow.getChildAt(i);
                if (!(v instanceof TextView)) continue;
                TextView t = (TextView) v;
                if (i == idx) {
                    t.setTextColor(PAPER_HI);
                    t.setBackground(new Doodle(INK, INK, 0f, dp(6), dp(1.6f), 40 + i));
                    t.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
                } else {
                    t.setTextColor(INK);
                    t.setBackground(new Doodle(PAPER_HI, INK, dp(1.5f), dp(6), dp(1.4f), 40 + i));
                    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                }
            }
        }
        buildChips(idx);
    }

    private static void buildChips(int idx) {
        if (chipsFlow == null) return;
        chipsFlow.removeAllViews();
        Cmd[] list = CATS[Math.max(0, Math.min(CATS.length - 1, idx))];
        for (int i = 0; i < list.length; i++) {
            final Cmd c = list[i];
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(11), dp(6), dp(12), dp(7));
            box.setBackground(new Doodle(PAPER_HI, INK, dp(1.5f), dp(6), dp(2f), 100 + i));
            // 手绘贴纸感：每个按钮歪的角度不一样，但固定下来不抖
            box.setRotation((((i * 37) % 5) - 2) * 0.6f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(3), dp(3), dp(4), dp(4));
            box.setLayoutParams(lp);

            // 0.4.47：名称/命令都不再强制单行截断——放不下就换行（最多 2 行，真超了才加省略号），
            // 并且显式用 WRAP_CONTENT（LinearLayout 竖向默认会给 MATCH_PARENT 宽度）。
            TextView lab = new TextView(act);
            lab.setText(c.label);
            lab.setTextColor(INK);
            lab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            lab.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            lab.setSingleLine(false);
            lab.setMaxLines(2);
            lab.setMaxWidth(dp(206));
            lab.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(lab, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView sub = new TextView(act);
            sub.setText(c.cmd);
            sub.setTextColor(INK_SOFT);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            sub.setTypeface(Typeface.MONOSPACE);
            sub.setSingleLine(false);
            sub.setMaxLines(2);
            sub.setMaxWidth(dp(206));
            sub.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sl.topMargin = dp(1.5f);
            box.addView(sub, sl);

            box.setClickable(true);
            box.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    onChipClick(c);
                }
            });
            box.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    if (c.cmd.startsWith("#")) return true;
                    setInput(c.cmd);
                    setKeyboard(true);
                    vibrate(8);
                    return true;
                }
            });
            chipsFlow.addView(box);
        }
    }

    private static void onChipClick(final Cmd c) {
        if (c.cmd.startsWith("#")) {
            if ("#dump".equals(c.cmd)) {
                TouchController.requestDump();
                appendOut("已请求抓取现场（dump.req）\n");
            } else if ("#clear".equals(c.cmd)) {
                outBuf.setLength(0);
                if (outView != null) outView.setText("");
            }
            return;
        }
        if (c.confirm) {
            try {
                new AlertDialog.Builder(act)
                        .setTitle("执行 " + c.label + "？")
                        .setMessage("命令：" + c.cmd + "\n\n这条命令会影响存档进度，确定执行吗？")
                        .setPositiveButton("执行", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                exec(c.cmd);
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            } catch (Throwable t) {
                exec(c.cmd);
            }
            return;
        }
        exec(c.cmd);
    }

    private static void setKeyboard(boolean up) {
        keyboardUp = up;
        if (chipsScroll != null) chipsScroll.setVisibility(up ? View.GONE : View.VISIBLE);
        if (kbBox != null) kbBox.setVisibility(up ? View.VISIBLE : View.GONE);
        if (up) refreshSugg();
    }

    // ------------------------------------------------------------------ 自绘键盘

    private static void rebuildKeys() {
        if (rowsBox == null) return;
        rowsBox.removeAllViews();
        if (!symMode) {
            if (!shift) addKeyRow(new String[]{"q", "w", "e", "r", "t", "y", "u", "i", "o", "p"}, null);
            else addKeyRow(new String[]{"Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"}, null);
            if (!shift) addKeyRow(new String[]{"a", "s", "d", "f", "g", "h", "j", "k", "l"}, null);
            else addKeyRow(new String[]{"A", "S", "D", "F", "G", "H", "J", "K", "L"}, null);
            String[] zx = shift ? new String[]{"Z", "X", "C", "V", "B", "N", "M"}
                    : new String[]{"z", "x", "c", "v", "b", "n", "m"};
            addKeyRow(new String[]{"\u21e7", zx[0], zx[1], zx[2], zx[3], zx[4], zx[5], zx[6], "\u232b"},
                    new int[]{-2, 0, 0, 0, 0, 0, 0, 0, -3});
            addBottomRow("123");
        } else {
            addKeyRow(new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"}, null);
            addKeyRow(new String[]{"-", "_", ".", "/", ":", "+", "(", ")", "[", "]"}, null);
            addKeyRow(new String[]{",", ";", "'", "\"", "=", "{", "}", "!", "?", "\u232b"}, new int[]{0, 0, 0, 0, 0, 0, 0, 0, 0, -3});
            addBottomRow("ABC");
        }
    }

    /**
     * @param special 与 keys 等长；null = 全部按字面字符输入。
     *                -2 = Shift 切换，-3 = 退格。为空数组时按字面。
     */
    private static void addKeyRow(final String[] keys, final int[] special) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        rl.topMargin = dp(3);
        rowsBox.addView(row, rl);
        for (int i = 0; i < keys.length; i++) {
            final String k = keys[i];
            final int sp = special == null ? 0 : special[i];
            int fill = sp == -2 ? (shift ? INK : PAPER_LO) : (sp == -3 ? PAPER_LO : PAPER_HI);
            TextView key = makeKey(k, fill);
            key.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    onKey(k, sp);
                }
            });
            LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            kl.leftMargin = dp(1.6f);
            kl.rightMargin = dp(1.6f);
            row.addView(key, kl);
        }
    }

    private static void addBottomRow(String modeLabel) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        rl.topMargin = dp(3);
        rowsBox.addView(row, rl);

        TextView mode = makeKey(modeLabel, PAPER_LO);
        mode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                symMode = !symMode;
                rebuildKeys();
            }
        });
        row.addView(mode, keyLp(1f));

        TextView space = makeKey("空格", PAPER_LO);
        space.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                typeChar(' ');
            }
        });
        row.addView(space, keyLp(3.2f));

        final String[] extra = {"_", "-", ".", "/"};
        for (int i = 0; i < extra.length; i++) {
            final String c = extra[i];
            TextView key = makeKey(c, PAPER_HI);
            key.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    typeChar(c.charAt(0));
                }
            });
            row.addView(key, keyLp(1f));
        }

        TextView go = makeKey("执行", INK);
        go.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                execInput();
            }
        });
        row.addView(go, keyLp(1.9f));
    }

    private static LinearLayout.LayoutParams keyLp(float w) {
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w);
        kl.leftMargin = dp(1.6f);
        kl.rightMargin = dp(1.6f);
        return kl;
    }

    private static TextView makeKey(String label, int fill) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextColor(fill == INK ? PAPER_HI : INK);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, label.length() <= 2 ? 12.5f : 11f);
        t.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 0, 0, 0);
        t.setBackground(new Doodle(fill, INK, dp(1.4f), dp(5), 0f, 200 + (label.hashCode() & 0x3f)));
        t.setClickable(true);
        return t;
    }

    private static void onKey(String k, int sp) {
        if (sp == -2) {
            shift = !shift;
            rebuildKeys();
            return;
        }
        if (sp == -3) {
            backspace();
            return;
        }
        if (k.length() == 1) typeChar(k.charAt(0));
    }

    private static void typeChar(char c) {
        cmdBuf.append(c);
        refreshInput();
        vibrate(4);
    }

    private static void backspace() {
        if (cmdBuf.length() > 0) {
            cmdBuf.deleteCharAt(cmdBuf.length() - 1);
            refreshInput();
        }
    }

    // ------------------------------------------------------------------ 补全

    private static void refreshSugg() {
        if (suggRow == null) return;
        suggRow.removeAllViews();
        if (!keyboardUp) return;
        String t = cmdBuf.toString();
        if (t.length() == 0) return;
        int sp = t.indexOf(' ');
        ArrayList<String> hits = new ArrayList<String>();
        if (sp < 0) {
            String low = t.toLowerCase(Locale.US);
            for (int i = 0; i < ALL_CMDS.length && hits.size() < 10; i++) {
                String c = ALL_CMDS[i];
                if (c.toLowerCase(Locale.US).startsWith(low) && !c.equals(t)) hits.add(c);
            }
            for (int i = 0; i < hits.size(); i++) {
                final String cmd = hits.get(i);
                suggRow.addView(makeSugg(cmd, new Runnable() {
                    public void run() {
                        cmdBuf.setLength(0);
                        cmdBuf.append(cmd).append(' ');
                        refreshInput();
                    }
                }));
            }
        } else {
            String last = t.substring(t.lastIndexOf(' ') + 1);
            String low = last.toLowerCase(Locale.US);
            for (int i = 0; i < TOKENS.length && hits.size() < 10; i++) {
                String tok = TOKENS[i];
                if (!tok.toLowerCase(Locale.US).startsWith(low) || tok.equals(last)) continue;
                hits.add(tok);
                final String tt = tok;
                suggRow.addView(makeSugg(tok, new Runnable() {
                    public void run() {
                        int cut = cmdBuf.lastIndexOf(" ");
                        cmdBuf.setLength(cut + 1);
                        cmdBuf.append(tt).append(' ');
                        refreshInput();
                    }
                }));
            }
        }
    }

    private static TextView makeSugg(String text, final Runnable r) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(PAPER_HI);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        t.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(10), 0, dp(10), 0);
        t.setBackground(new Doodle(INK, INK, 0f, dp(5), dp(1.4f), 300 + (text.hashCode() & 0x3f)));
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                r.run();
                vibrate(5);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.rightMargin = dp(6);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(3);
        t.setLayoutParams(lp);
        return t;
    }

    // ------------------------------------------------------------------ 输入 / 执行

    private static void setInput(String s) {
        cmdBuf.setLength(0);
        cmdBuf.append(s == null ? "" : s);
        refreshInput();
    }

    private static void refreshInput() {
        if (inputView != null) inputView.setText(cmdBuf.toString());
        refreshSugg();
    }

    private static void execInput() {
        String c = cmdBuf.toString().trim();
        if (c.length() == 0) return;
        if (history.isEmpty() || !history.get(history.size() - 1).equals(c)) {
            history.add(c);
            if (history.size() > 60) history.remove(0);
        }
        histPos = history.size();
        exec(c);
    }

    private static void appendOut(final String s) {
        outBuf.append(s);
        if (outBuf.length() > OUT_MAX) outBuf.delete(0, outBuf.length() - OUT_MAX);
        if (outView != null) outView.setText(outBuf.toString());
        if (outScroll != null) {
            outScroll.post(new Runnable() {
                public void run() {
                    try {
                        outScroll.fullScroll(View.FOCUS_DOWN);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    private static void exec(final String raw) {
        final String cmd = raw == null ? "" : raw.trim();
        if (cmd.length() == 0) return;
        if (busy) {
            appendOut("（上一条命令还在执行，请稍候）\n");
            return;
        }
        busy = true;
        appendOut("> " + cmd + "\n");
        final long t0 = SystemClock.uptimeMillis();
        new Thread(new Runnable() {
            public void run() {
                String res;
                try {
                    res = MewActivity.nativeConsoleExec(cmd);
                } catch (Throwable t) {
                    res = "调用 native 失败：" + t;
                }
                if (res == null) res = "";
                res = res.trim();
                if (res.length() == 0) res = "(已执行，无输出)";
                final String out = res + "\n";
                final long dt = SystemClock.uptimeMillis() - t0;
                Log.i(TAG, "[console] " + cmd + " (" + dt + " ms)");
                UI.post(new Runnable() {
                    public void run() {
                        busy = false;
                        if (outView == null) return;
                        appendOut(out);
                    }
                });
            }
        }, "mew-console").start();
    }

    private static void vibrate(int ms) {
        try {
            TouchController.vibrate(ms);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 涂鸦素材

    /** 从 assets 读图并整体描成单色（SRC_IN 保留 alpha），用来把白色 logo / 猫爪变成墨黑。 */
    private static Bitmap tintAsset(String name, int color) {
        try {
            Bitmap src = BitmapFactory.decodeStream(act.getAssets().open(name));
            if (src == null) return null;
            Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            p.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
            c.drawBitmap(src, 0, 0, p);
            src.recycle();
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Drawable loadTintedAsset(String name, int color, int alpha) {
        try {
            Bitmap b = tintAsset(name, color);
            if (b == null) return null;
            BitmapDrawable d = new BitmapDrawable(act.getResources(), b);
            if (alpha < 255) d.setAlpha(alpha);
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 纸面底纹：暖纸白 + 很淡的猫爪印花（assets/paw.png 描黑压到约 7%），平铺给外框填充用。 */
    private static BitmapShader pawShader() {
        if (pawShader != null) return pawShader;
        try {
            Bitmap paw = tintAsset("paw.png", INK);
            if (paw == null) return null;
            int tile = Math.max(150, dp(86));
            Bitmap t = Bitmap.createBitmap(tile, tile, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(t);
            c.drawColor(PAPER);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            p.setAlpha(18);
            float size = tile * 0.42f;
            c.save();
            c.translate(tile * 0.10f, tile * 0.12f);
            c.rotate(-16f);
            c.drawBitmap(paw, null, new RectF(0, 0, size, size), p);
            c.restore();
            paw.recycle();
            pawShader = new BitmapShader(t, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        } catch (Throwable ignored) {
        }
        return pawShader;
    }

    /**
     * 手绘涂鸦风底：填充色（或平铺纹理）+ 抖动墨线边框（每边用固定的随机种子微微歪斜，不随重绘变化），
     * 可选右下角错位墨影（像印章/贴纸）。全部在 View 自己的 bounds 内，不会被裁掉。
     */
    static final class Doodle extends Drawable {
        private final int fill;
        private final int stroke;
        private final float strokeW;
        private final float radius;
        private final float shadow;
        private final int seed;
        private final Shader fillShader;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Path path;

        Doodle(int fill, int stroke, float strokeW, float radius, float shadow, int seed) {
            this(fill, stroke, strokeW, radius, shadow, seed, null);
        }

        Doodle(int fill, int stroke, float strokeW, float radius, float shadow, int seed, Shader fillShader) {
            this.fill = fill;
            this.stroke = stroke;
            this.strokeW = strokeW;
            this.radius = radius;
            this.shadow = shadow;
            this.seed = seed;
            this.fillShader = fillShader;
        }

        @Override public void draw(Canvas c) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float half = strokeW * 0.5f;
            float l = b.left + half, t = b.top + half;
            float r = b.right - half - shadow, bt = b.bottom - half - shadow;
            if (r <= l || bt <= t) return;
            float rad = Math.max(0f, Math.min(radius, Math.min(r - l, bt - t) * 0.5f));
            float amp = Math.max(0.6f, Math.min(strokeW * 0.4f, 1.5f));
            path = rough(new RectF(l, t, r, bt), rad, new Random(seed), amp);

            if (shadow > 0f) {
                c.save();
                c.translate(shadow, shadow);
                p.setShader(null);
                p.setStyle(Paint.Style.FILL);
                p.setColor(stroke);
                c.drawPath(path, p);
                c.restore();
            }
            p.setStyle(Paint.Style.FILL);
            if (fillShader != null) {
                if (fillShader instanceof BitmapShader) {
                    Matrix m = new Matrix();
                    m.setTranslate(b.left, b.top);
                    ((BitmapShader) fillShader).setLocalMatrix(m);
                }
                p.setShader(fillShader);
            } else {
                p.setShader(null);
                p.setColor(fill);
            }
            c.drawPath(path, p);
            p.setShader(null);
            if (strokeW > 0f) {
                p.setStyle(Paint.Style.STROKE);
                p.setColor(stroke);
                p.setStrokeWidth(strokeW);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setStrokeCap(Paint.Cap.ROUND);
                c.drawPath(path, p);
            }
        }

        @Override public void setAlpha(int alpha) {
        }

        @Override public void setColorFilter(ColorFilter cf) {
        }

        @Override public int getOpacity() {
            return fillShader != null ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT;
        }

        private static float j(Random rnd, float amp) {
            return (rnd.nextFloat() * 2f - 1f) * amp;
        }

        /** 圆角矩形的"手绘"轮廓：四条边按固定步数取点并加少量抖动，四个角用圆弧连上。 */
        private static Path rough(RectF rc, float rad, Random rnd, float amp) {
            Path pt = new Path();
            float x0 = rc.left, y0 = rc.top, x1 = rc.right, y1 = rc.bottom;
            float w = x1 - x0, h = y1 - y0;
            int n = Math.max(2, Math.round((w - 2 * rad) / 28f));
            int m = Math.max(2, Math.round((h - 2 * rad) / 28f));
            pt.moveTo(x0 + rad, y0 + j(rnd, amp * 0.5f));
            for (int i = 1; i <= n; i++) {
                pt.lineTo(x0 + rad + (w - 2 * rad) * i / n, y0 + j(rnd, amp));
            }
            if (rad > 0.5f) pt.arcTo(new RectF(x1 - 2 * rad, y0, x1, y0 + 2 * rad), -90, 90, false);
            for (int i = 1; i <= m; i++) {
                pt.lineTo(x1 + j(rnd, amp), y0 + rad + (h - 2 * rad) * i / m);
            }
            if (rad > 0.5f) pt.arcTo(new RectF(x1 - 2 * rad, y1 - 2 * rad, x1, y1), 0, 90, false);
            for (int i = 1; i <= n; i++) {
                pt.lineTo(x1 - rad - (w - 2 * rad) * i / n, y1 + j(rnd, amp));
            }
            if (rad > 0.5f) pt.arcTo(new RectF(x0, y1 - 2 * rad, x0 + 2 * rad, y1), 90, 90, false);
            for (int i = 1; i <= m; i++) {
                pt.lineTo(x0 + j(rnd, amp), y1 - rad - (h - 2 * rad) * i / m);
            }
            if (rad > 0.5f) pt.arcTo(new RectF(x0, y0, x0 + 2 * rad, y0 + 2 * rad), 180, 90, false);
            pt.close();
            return pt;
        }
    }

    // ------------------------------------------------------------------ 小工具

    private static int dp(float v) {
        try {
            return Math.round(v * act.getResources().getDisplayMetrics().density);
        } catch (Throwable t) {
            return Math.round(v * 2.75f);
        }
    }

    /** 简单的流式布局：命令按钮按宽度自动换行（0.4.47 起会算上子 View 的外边距）。 */
    static final class Flow extends ViewGroup {
        Flow(Context c) {
            super(c);
            setClipChildren(false);
            setClipToPadding(false);
        }

        @Override protected LayoutParams generateDefaultLayoutParams() {
            return new MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        }

        @Override public LayoutParams generateLayoutParams(ViewGroup.LayoutParams p) {
            return p instanceof MarginLayoutParams ? p : new MarginLayoutParams(p);
        }

        @Override public LayoutParams generateLayoutParams(android.util.AttributeSet attrs) {
            return new MarginLayoutParams(getContext(), attrs);
        }

        @Override protected boolean checkLayoutParams(ViewGroup.LayoutParams p) {
            return p instanceof MarginLayoutParams;
        }

        private static MarginLayoutParams mp(View ch) {
            ViewGroup.LayoutParams p = ch.getLayoutParams();
            return p instanceof MarginLayoutParams ? (MarginLayoutParams) p : new MarginLayoutParams(p);
        }

        @Override protected void onMeasure(int ws, int hs) {
            int width = MeasureSpec.getSize(ws);
            if (width <= 0) width = 1;
            int inner = Math.max(0, width - getPaddingLeft() - getPaddingRight());
            int x = 0, y = getPaddingTop(), rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                MarginLayoutParams lp = mp(ch);
                int maxChild = Math.max(0, inner - lp.leftMargin - lp.rightMargin);
                ch.measure(MeasureSpec.makeMeasureSpec(maxChild, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = ch.getMeasuredWidth() + lp.leftMargin + lp.rightMargin;
                int chh = ch.getMeasuredHeight() + lp.topMargin + lp.bottomMargin;
                if (x > 0 && x + cw > inner) {
                    x = 0;
                    y += rowH;
                    rowH = 0;
                }
                x += cw;
                if (chh > rowH) rowH = chh;
            }
            int total = y + rowH + getPaddingBottom();
            setMeasuredDimension(width, total);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int inner = Math.max(0, (r - l) - getPaddingLeft() - getPaddingRight());
            int x = 0, y = getPaddingTop(), rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                MarginLayoutParams lp = mp(ch);
                int cw = ch.getMeasuredWidth() + lp.leftMargin + lp.rightMargin;
                int chh = ch.getMeasuredHeight() + lp.topMargin + lp.bottomMargin;
                if (x > 0 && x + cw > inner) {
                    x = 0;
                    y += rowH;
                    rowH = 0;
                }
                int left = getPaddingLeft() + x + lp.leftMargin;
                int top = y + lp.topMargin;
                ch.layout(left, top, left + ch.getMeasuredWidth(), top + ch.getMeasuredHeight());
                x += cw;
                if (chh > rowH) rowH = chh;
            }
        }
    }
}
