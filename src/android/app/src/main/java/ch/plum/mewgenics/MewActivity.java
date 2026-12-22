package ch.plum.mewgenics;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;

import java.io.File;

/** Runs the recompiled game: SDL3 hosts the window, input and audio; libmain.so is the game. */
public class MewActivity extends SDLActivity {
    /** Longest side of the render surface for Performance / Standard presets. */
    static final int RENDER_PERF = 1280;
    static final int RENDER_MAX = 1920;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override protected String[] getLibraries() {
        /* 「mewpre」必须排在 SDL3 前面（0.4.40）：libSDL3.so 的 DT_NEEDED 里有
         * libGLESv2.so / libGLESv1_CM.so，System.loadLibrary("SDL3") 时动态链接器就会把厂商 GPU
         * 驱动装载进来。华为 Mate 60 Pro（ALN-AL10 / 麒麟 9000s / Maleoon 910）的驱动构造函数
         * 会在这里 mmap 一块 4 GiB 的 /dev/hvgr0 rw-s 窗口（0x100000000-0x200000000），正好压住
         * 游戏镜像的首选基址 0x140000000，内核又不让在该窗口上 MAP_FIXED →
         * 「[map] image at 0x140000000 FAILED … fixed=failed」→ 每次启动都闪退。
         * libmewpre.so 的构造函数先占住镜像区间，驱动窗口只能落到别处；w64_load 再把占位还原、
         * 照常映射镜像。其它机型上多这一步只是占位后立刻放掉，不影响原有流程。 */
        return new String[] { "mewpre", "SDL3", "main" };
    }

    @Override protected String[] getArguments() {
        /* 诊断用：让 native 层把每个真正送进 glShaderSource 的 GLSL 源码 dump 下来。
         *
         * 「水还是紫的」修了三轮都没效果，而「引擎到底编译的是修补版还是原版」这件事
         * 从日志里完全看不出来（引擎读 shader 没有任何审计输出）。这里借 SDL 的
         * W64_SHADER_DUMP 开关把源码落盘，导出诊断文件时一起带走 —— 有 purple( 就是
         * 修补版进了显卡，还是 .99/.01 就是没进，再也不用猜。
         *
         * 这个回调由 native 在跑游戏 main 之前调，此时 .so 已经加载，setenv 一定生效。 */
        try {
            File d = shaderDumpDir(this);
            if (!d.isDirectory()) d.mkdirs();
            nativeSetenv("W64_SHADER_DUMP", d.getAbsolutePath());
        } catch (Throwable t) {
            Log.w("Mewgenics", "shader dump env skipped", t);
        }
        /* 「画面铺满」的开关只能在这里设。
         *
         * getArguments() 是 SDLActivity 在 loadLibraries() 之后、nativeRunMain() 之前
         * 调的唯一回调 —— 此时 libmain.so 已加载、游戏线程还没起，是 setenv 唯一
         * 来得及又来得及的地方。
         *
         * 0.4.11/0.4.12 把它写在 onCreate() 里（哪怕在 super.onCreate() 前面）是错的：
         * nativeSetenv 是 SDLActivity 的原生方法，库没加载就调用会抛
         * UnsatisfiedLinkError，被 catch (Throwable) 吞掉，环境变量一个都没写进去，
         * native 那边只能读到 NULL → 按「关」处理 → 玩家看到「开了没效果」。 */
        try {
            applyFillScreen(getSharedPreferences(Launcher.PREFS, MODE_PRIVATE));
        } catch (Throwable t) {
            Log.w("Mewgenics", "fill screen flag skipped", t);
        }
        return new String[] { Launcher.gameDir(this).getAbsolutePath(), Launcher.userDir(this).getAbsolutePath() };
    }

    private static void clearDump(File d) {
        try {
            File[] fs = d.listFiles();
            if (fs == null) return;
            for (File f : fs) f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** native 层 dump 出来的 GLSL 源码目录（诊断时随日志一起导出）。 */
    static File shaderDumpDir(android.app.Activity a) {
        return new File(Launcher.userDir(a), "shdump");
    }

    @Override protected void onCreate(Bundle b) {
        // 先报一次「我是哪个版本、带的是哪一代水面补丁」：日志第一行就定案，
        // 免得又出现「改了三版、对面跑的还是老包」这种只能靠体积反推的情况。
        try {
            ShaderFix.noteBuild(this);
        } catch (Throwable ignored) {
        }
        // 钱包上限要在 native 读难度表之前就位（super.onCreate 就会起游戏线程）。
        // 「更大的钱包」改了三版都没生效，变量太多（开关、有没有点应用、松散文件是不是旧的），
        // 这里直接按开关状态保证两份都对，不再依赖玩家点过「应用」。
        try {
            SharedPreferences wp = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
            boolean wallet = wp.getBoolean("mod_bigger_wallet", true)
                    || wp.getBoolean("mod_economy_balance", true);
            File gd = Launcher.gameDir(this);
            Mods.ensureWallet(gd, new File(gd, "resources.gpak"), wallet);
            Log.i("Mewgenics", "[wallet] 目标上限 " + (wallet ? 999 : 99));
        } catch (Throwable t) {
            Log.w("Mewgenics", "[wallet] 校正跳过", t);
        }
        // 水面 shader 修补要赶在 native 读资源之前落盘（super.onCreate 就会起游戏线程）。
        // 失败只在 logcat 留一行，不挡启动。
        try {
            ShaderFix.apply(this, Launcher.gameDir(this));
        } catch (Throwable t) {
            Log.w("Mewgenics", "shader fix skipped", t);
        }
        // 上一局的 shader dump 清掉：每次启动只看这一轮真正编译过的源码，
        // 否则留着旧文件会让人误判「补丁进去了」。
        clearDump(shaderDumpDir(this));
        // 「画面铺满」的开关在 getArguments() 里设（见那里：库加载完之后才有得设，
        // onCreate 里哪怕放在 super 前面也会抛 UnsatisfiedLinkError 被吞掉）。
        super.onCreate(b);
        SharedPreferences prefs = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
        Launcher.migrateRenderMode(prefs);
        applyRenderScale(prefs);
        applyFrameCap(prefs);
        applyLowMem(prefs);
        // Surface 是 SDL 自己创建的，可能比 onCreate 晚：等它出现再挂触控层。
        waitSurface(0);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        try {
            if (TouchController.dispatch(ev)) return true;
        } catch (Throwable t) {
            Log.w("Mewgenics", "touch dispatch failed", t);
        }
        return super.dispatchTouchEvent(ev);
    }

    private void waitSurface(final int n) {
        if (n > 40) {
            Log.w("Mewgenics", "surface never appeared, touch layer disabled");
            return;
        }
        ui.postDelayed(new Runnable() {
            public void run() {
                try {
                    if (isFinishing() || isDestroyed()) return;
                    if (mLayout == null || mSurface == null) {
                        waitSurface(n + 1);
                        return;
                    }
                    TouchController.install(MewActivity.this, mLayout, mSurface);
                    mSurface.addOnLayoutChangeListener(new android.view.View.OnLayoutChangeListener() {
                        public void onLayoutChange(android.view.View v, int l, int t, int r, int b,
                                                   int ol, int ot, int or, int ob) {
                            TouchController.onLayoutChanged();
                        }
                    });
                    Log.i("Mewgenics", "touch layer installed (try " + n + ")");
                } catch (Throwable t) {
                    Log.w("Mewgenics", "install touch failed", t);
                }
            }
        }, 250);
    }

    /**
     * 帧率：默认**跟随屏幕刷新率**，也可以在启动器里锁 60 / 90 / 120 或完全放开。
     *
     * <p>引擎自己没有 vsync —— 每帧 swap 之后由 native 的 frame_pace() 按 W64_FPS 睡掉差额。
     * 所以这里只要把档位换算成每秒帧数交过去：0 = 不限（一秒都不睡），其余是目标帧率。
     * native 侧只认 >= 20 的值，写 0 才表示"不限"，别写成负数。
     *
     * <p>以前这里写死 60（当时为了压发热），高刷屏的玩家想跑满就只能改包，所以放回设置里。
     */
    private void applyFrameCap(SharedPreferences prefs) {
        int mode = Launcher.getFpsMode(prefs);
        int fps;
        String tag;
        if (mode == Launcher.FPS_UNLIMITED) {
            fps = 0;
            tag = "不限帧率";
        } else if (mode == Launcher.FPS_FOLLOW) {
            fps = panelRate();
            tag = "跟随屏幕";
        } else {
            fps = (mode == 1) ? 60 : (mode == 2) ? 90 : 120;
            tag = "手动锁定";
        }
        nativeSetenv("W64_FPS", Integer.toString(fps));
        Log.i("Mewgenics", "frame cap " + (fps == 0 ? "unlimited" : fps + " fps") + " (" + tag + ")");
    }

    /**
     * 屏幕当前刷新率，折到 60 / 90 / 120 / 144 这些档位。
     *
     * <p>不直接取整是有原因的：很多屏报 59.94 或 119.88，取整会变成 59 / 119，
     * 和面板差一点点，节奏表就会周期性补一帧、看起来一顿一顿。
     */
    private int panelRate() {
        float hz = 60f;
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            if (d != null) hz = d.getRefreshRate();
        } catch (Throwable ignored) {
        }
        if (hz < 30f) return 60;
        int r = Math.round(hz);
        if (r <= 62) return 60;
        if (r <= 100) return 90;
        if (r <= 130) return 120;
        return Math.min(r, 240);
    }

    /**
     * 低配兼容模式：给内存小的低端机（4/6 GB，容易被系统杀后台）一个更省内存的档。
     * 0 = 标准（W64_LOWMEM 不设，native 默认 tier 1：贴图 0.5、曲线 2.5）；
     * 1 = 省显存（tier 2：贴图 0.5、曲线 2.5、音效缓存 16 MB，再开 W64_TEXHALF：
     *     三维图集边长减半，192 MB -> 48 MB）。
     *
     * <p>v0.3.67 撤掉了「16 位色」和「贴图解析率 0.25」两档：前者省 24 MB，
     * 但图集是预乘 alpha，4 位 alpha 会让 shader 的 {@code rgb /= a} 炸成黑白噪点；
     * 后者让引擎按 0.25 烘焙地砖，真机上出现过「UI 正常、场景全黑」。两档加起来
     * 只省几十 MB，对着 3.4 GB 的堆没有意义，不值得拿画面去换。
     */
    private void applyLowMem(SharedPreferences prefs) {
        int mode = prefs.getInt(Launcher.PREF_LOWMEM, 0);
        long totalMb = 0, availMb = 0;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            totalMb = mi.totalMem >> 20;
            availMb = mi.availMem >> 20;
        } catch (Throwable ignored) {
        }
        /* 6 GB 及以下的机器自动进省显存档：两份 LOW_MEMORY 闪退日志都是 3.5 / 5.5 GB 的
         * HONOR（Adreno 619），都死在加载期的内存峰值上，而默认档还是整块图集。
         * 用户手动选了「省显存」也走同一路；这里只补上「没选但机器扛不住」的情况。 */
        boolean small = totalMb > 0 && totalMb <= 6144;
        if (mode >= 1 || small) {
            nativeSetenv("W64_LOWMEM", "2");
            nativeSetenv("W64_TEXHALF", "1");
            /* 内存记账保留（只记 >= 4 KB 的块）：万一还被杀，日志里能直接看出大头。 */
            nativeSetenv("W64_MEMPROF", "1");
            Log.i("Mewgenics", "low-mem tier 2 + half-size atlas"
                    + (small && mode < 1 ? " (auto: total " + totalMb + " MB, avail " + availMb + " MB)" : "")
                    + " + mem profile");
        } else {
            Log.i("Mewgenics", "low-mem tier 1 (standard, total " + totalMb + " MB)");
        }
        logMemory();
    }

    /**
     * 把设备的真实内存写进运行日志：低端机被杀以后，只有这一行能说明「到底有多少可用内存」，
     * 不然每次都要靠猜。日志里以 [mem] 开头。
     */
    private void logMemory() {
        String msg;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            msg = "total " + (mi.totalMem >> 20) + " MB, avail " + (mi.availMem >> 20)
                    + " MB, threshold " + (mi.threshold >> 20) + " MB, low " + mi.lowMemory
                    + ", heap class " + am.getLargeMemoryClass() + " MB";
        } catch (Throwable t) {
            msg = "unavailable (" + t + ")";
        }
        Log.i("Mewgenics", "mem: " + msg);
        nativeSetenv("W64_MEMINFO", msg);
    }

    /**
     * 画面铺满（拉伸全屏）—— **0.4.20 起彻底停用**，一律按关处理。
     *
     * <p>停用原因：20:9 屏比 16:9 内容宽 33%、高 25%。等比放大填满宽度 → 上下各裁 10%
     * （顶部按钮和底部血条被切掉，玩家原话「根本没法玩」）；不裁只拉 → 横向 1.25 倍形变。
     * 「满屏 + 不裁 + 不变形」在比例不一致时数学上不存在，除非改游戏自身 UI 布局。
     *
     * <p>这里不再读任何 pref：0.4.18 打开过的人 SharedPreferences 里存着 {@code fill_screen=true}，
     * 光把默认值改成 false 清不掉 —— 装上新包照样被裁。所以启动时无条件写 "0"，
     * 并把历史残留的键一并删掉。native 那边也改成了「默认关，只有显式 =1 才动」。
     */
    private void applyFillScreen(SharedPreferences prefs) {
        /* 0.4.39 进程隔离后，游戏在 :game 进程里跑：这里不再写启动器的 SharedPreferences
         * （跨进程各自缓存，会互相覆盖）；旧的 fill_screen/fill_buffer 键由启动器进程自己清。 */
        nativeSetenv("W64_FILL_SCREEN", "0");
        // 屏幕真实像素尺寸：日志里跟 buffer 一比，就知道黑边是 buffer 外面留的、
        // 还是游戏自己在 buffer 里画的。
        try {
            DisplayMetrics dm = new DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            nativeSetenv("W64_DISPLAY", dm.widthPixels + "x" + dm.heightPixels);
        } catch (Throwable ignored) {
        }
        Log.i("Mewgenics", "fill screen off (16:9 letterbox kept; 0.4.20 disabled the stretch experiment)");
    }

    private void applyRenderScale(SharedPreferences prefs) {
        int mode = Launcher.getRenderMode(prefs);
        if (mode >= 2) {
            Log.i("Mewgenics", "render surface: native, no scaling");
            return;
        }
        if (mSurface == null) {
            Log.w("Mewgenics", "render surface: mSurface null, keep native");
            return;
        }
        int cap = (mode == 0) ? RENDER_PERF : RENDER_MAX;
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int w = Math.max(dm.widthPixels, dm.heightPixels), h = Math.min(dm.widthPixels, dm.heightPixels);
        if (w <= cap) {
            Log.i("Mewgenics", "render surface: display " + w + "x" + h + " <= cap " + cap + ", keep native");
            return;
        }
        int sw = cap, sh = Math.round((float) h * cap / w);
        Log.i("Mewgenics", "render surface " + sw + "x" + sh + " (display " + w + "x" + h + ", mode " + mode + ")");
        mSurface.setLayoutParams(new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mSurface.getHolder().setFixedSize(sw, sh);
        nativeSetenv("W64_RENDER_SIZE", sw + "x" + sh);
    }

    /* 调试控制台（0.4.44）：把一条游戏内置 DebugConsole 命令排进队列、等游戏线程执行完并把
     * 输出文本读回来。实现在 src/android/native/android_main.c（JNI 符号
     * Java_ch_plum_mewgenics_MewActivity_nativeConsoleExec / …nativeConsoleReady）。 */
    static native String nativeConsoleExec(String cmd);
    static native boolean nativeConsoleReady();

    /* 成就弹窗（0.4.50）：steam.c 拦到 SetAchievement 后把新解锁的 apiname 排队，
     * 这里每 350ms 取一条（没有返回 null）。实现见 android_main.c。 */
    static native String nativeAchievementPoll();

    @Override protected void onResume() {
        super.onResume();
        try {
            AchievementToast.start(this);
        } catch (Throwable t) {
            Log.w("Mewgenics", "achievement toast start failed", t);
        }
    }

    @Override protected void onPause() {
        try {
            AchievementToast.stop();
        } catch (Throwable ignored) {
        }
        super.onPause();
    }
}
