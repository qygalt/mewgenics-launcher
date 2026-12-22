package ch.plum.mewgenics;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;

/**
 * 游戏内成就解锁提示（0.4.50）。
 *
 * <p>游戏（:game 进程）在解锁时调用 ISteamUserStats013::SetAchievement，native 的 steam.c
 * 把它记进 achievements.txt 并放进内存队列；这里在 MewActivity 存活期间每 350ms 调一次
 * {@link MewActivity#nativeAchievementPoll()} 把新解锁取出来，在游戏画面顶部弹几秒：
 * 彩色成就图标 + 「成就解锁」 + 中文名 + 一句描述，从顶部滑入、停 3.2 秒、滑出。
 * 多个同时解锁就排队依次弹。触控层（TouchController）在 dispatchTouchEvent 里先处理，
 * 这层浮层不接收任何触摸，不会挡住游戏操作。
 */
public final class AchievementToast {
    private static final String TAG = "MewAch";
    private static final long HOLD_MS = 4200;
    private static final long POLL_MS = 350;

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final ArrayDeque<String> queue = new ArrayDeque<String>();
    private static MewActivity act;
    private static ViewGroup decorRef;
    private static FrameLayout layer;
    private static PopupWindow popup;      /* 0.4.55：横幅改走独立窗口（见 showBanner） */
    private static View bannerView;
    private static String shownId;
    private static boolean polling;
    private static boolean showing;
    private static boolean pollErrLogged;

    private AchievementToast() {
    }

    /** 0.4.52 诊断：把弹窗进程里发生的事记到 user/ach_ui.log（轮询、取到 id、浮层挂载）。 */
    private static void log(String s) {
        try {
            if (act == null) return;
            File f = new File(Launcher.userDir(act), "ach_ui.log");
            FileOutputStream o = new FileOutputStream(f, true);
            try {
                String line = (System.currentTimeMillis() / 1000L) + " " + s + "\n";
                o.write(line.getBytes("UTF-8"));
            } finally {
                o.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void logErr(String s, Throwable t) {
        try {
            String m = t == null ? "" : (" : " + t.getClass().getSimpleName() + " " + t.getMessage());
            log(s + m);
        } catch (Throwable ignored) {
        }
    }

    static void start(MewActivity a) {
        act = a;
        if (polling) return;
        polling = true;
        pollErrLogged = false;
        log("toast start");
        H.removeCallbacks(poll);
        H.postDelayed(poll, 450);
        H.postDelayed(new Runnable() {
            public void run() {
                playNext();
            }
        }, 520);
    }

    static void stop() {
        if (polling) log("toast stop");
        polling = false;
        H.removeCallbacks(poll);
        try {
            if (popup != null) {
                popup.dismiss();
                popup = null;
            }
        } catch (Throwable ignored) {
        }
        showing = false;
        bannerView = null;
    }

    private static final Runnable poll = new Runnable() {
        public void run() {
            if (!polling || act == null) return;
            try {
                String id = MewActivity.nativeAchievementPoll();
                if (id != null && id.length() > 0) {
                    log("pop " + id);
                    synchronized (queue) {
                        queue.add(id);
                    }
                    playNext();
                }
            } catch (Throwable t) {
                /* 库还没加载好 / 方法不存在：静默重试，但把第一次错误记进日志，
                 * 否则 JNI 名字对不上时外面什么都看不到（0.4.52）。 */
                if (!pollErrLogged) {
                    pollErrLogged = true;
                    logErr("poll failed", t);
                }
            }
            if (polling) H.postDelayed(this, POLL_MS);
        }
    };

    private static void playNext() {
        if (showing || act == null) return;
        if (act.isFinishing() || act.isDestroyed()) return;
        final String id;
        synchronized (queue) {
            id = queue.poll();
        }
        if (id == null) return;
        try {
            showBanner(id);
        } catch (Throwable t) {
            logErr("banner failed for " + id, t);
            Log.w(TAG, "banner failed", t);
            showing = false;
            synchronized (queue) {
                if (!queue.isEmpty()) H.postDelayed(new Runnable() {
                    public void run() {
                        playNext();
                    }
                }, 150);
            }
        }
    }

    private static void showBanner(String id) {
        final MewActivity a = act;
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        Achievements.Catalog cat = Achievements.catalog(a);
        Achievements.Entry e = cat.byId.get(id);
        String name = e != null ? e.name : id;
        String desc = e != null ? e.desc : "";
        boolean hidden = e != null && e.hidden;
        if (hidden) desc = "";        // 弹窗只给图标和名字，不剧透
        Bitmap icon = e != null ? Achievements.icon(a, e.icon) : null;

        DisplayMetrics dm = new DisplayMetrics();
        try {
            a.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        } catch (Throwable ignored) {
        }
        int maxTextW = Math.max(dp(a, 140), dm.widthPixels - dp(a, 170));

        LinearLayout banner = new LinearLayout(a);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(dp(a, 12), dp(a, 10), dp(a, 16), dp(a, 10));
        banner.setBackground(round(0xF0141414, dp(a, 14), dp(a, 1), 0x38FFFFFF));
        banner.setElevation(dp(a, 10));
        banner.setClickable(false);
        banner.setFocusable(false);

        ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackground(round(0xFF222222, dp(a, 8), dp(a, 1), 0xFF3A3A3A));
        int ip = dp(a, 3);
        iv.setPadding(ip, ip, ip, ip);
        if (icon != null) iv.setImageBitmap(icon);
        banner.addView(iv, new LinearLayout.LayoutParams(dp(a, 46), dp(a, 46)));

        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView cap = new TextView(a);
        cap.setText("成就解锁");
        cap.setTextColor(0xFFB0B0B0);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        cap.setIncludeFontPadding(false);
        try {
            cap.setLetterSpacing(0.12f);
        } catch (Throwable ignored) {
        }
        texts.addView(cap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(a);
        title.setText(name);
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setMaxWidth(maxTextW);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.topMargin = dp(a, 1);
        texts.addView(title, tl);

        if (desc != null && desc.length() > 0) {
            TextView dv = new TextView(a);
            dv.setText(desc);
            dv.setTextColor(0xFF9A9A9A);
            dv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            dv.setSingleLine(true);
            dv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            dv.setMaxWidth(maxTextW);
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dl.topMargin = dp(a, 2);
            texts.addView(dv, dl);
        }
        LinearLayout.LayoutParams txl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        txl.leftMargin = dp(a, 12);
        banner.addView(texts, txl);

        final float off = dp(a, 120);
        banner.setTranslationY(-off);
        banner.setAlpha(0f);
        showing = true;
        bannerView = banner;
        shownId = id;

        /* 0.4.55：横幅改走 PopupWindow（独立窗口、application-panel 层）——
         * 它天然压在游戏 SurfaceView 和整个 Activity 窗口之上。之前 addView 到
         * DecorView，玩家真机反馈：进游戏后解锁（0.4.52 捐猫、0.4.53/0.4.54 房子/仓库）
         * ach_ui.log 里都有 "banner shown" 却看不到，而启动加载阶段（游戏画面还没出来时）
         * 同一条路径的测试横幅却能看到 → 判断被游戏画面层盖住。PopupWindow 不行时再退回
         * 老路径（decor 上的自建 FrameLayout）。 */
        boolean viaPopup = false;
        try {
            PopupWindow pw = new PopupWindow(banner,
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false);
            pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            pw.setOutsideTouchable(false);
            pw.setClippingEnabled(false);
            try {
                pw.setTouchable(false);
            } catch (Throwable ignored) {
            }
            pw.showAtLocation(a.getWindow().getDecorView(),
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dp(a, 10));
            popup = pw;
            viaPopup = true;
        } catch (Throwable t) {
            logErr("popup failed, fallback decor", t);
        }
        if (!viaPopup) {
            FrameLayout host = ensureLayer(a);
            if (host == null) {
                log("banner aborted: no decor layer");
                showing = false;
                bannerView = null;
                return;
            }
            FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bl.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            bl.topMargin = dp(a, 10);
            host.addView(banner, bl);
            host.bringToFront();
        }
        log("banner shown " + id + " (" + name + ")" + (icon != null ? " icon ok" : " NO icon")
                + (viaPopup ? " via popup" : " via decor"));

        /* 0.4.55 诊断：动画落定后再量一次真实可见状态（是否挂上窗口 / 位置尺寸 / 焦点 /
         * 控制台是否开着），下次还看不到时能直接分辨「没挂上」还是「挂上了但被盖住」。 */
        H.postDelayed(new Runnable() {
            public void run() {
                probe(banner, id);
            }
        }, 700);

        banner.animate().translationY(0f).alpha(1f).setDuration(260)
                .withEndAction(new Runnable() {
                    public void run() {
                        H.postDelayed(new Runnable() {
                            public void run() {
                                hideBanner(banner, off);
                            }
                        }, HOLD_MS);
                    }
                }).start();
    }

    private static void hideBanner(final View banner, final float off) {
        final PopupWindow pw = popup;
        log("banner hide " + (shownId == null ? "?" : shownId));
        banner.animate().translationY(-off).alpha(0f).setDuration(220)
                .withEndAction(new Runnable() {
                    public void run() {
                        if (pw != null) {
                            try {
                                pw.dismiss();
                            } catch (Throwable ignored) {
                            }
                            if (popup == pw) popup = null;
                        } else {
                            ViewGroup p = (ViewGroup) banner.getParent();
                            if (p != null) p.removeView(banner);
                        }
                        if (bannerView == banner) bannerView = null;
                        log("banner hidden");
                        showing = false;
                        next();
                    }
                }).start();
    }

    private static void probe(View b, String id) {
        try {
            int[] loc = new int[2];
            b.getLocationOnScreen(loc);
            Rect r = new Rect();
            boolean gv = b.getGlobalVisibleRect(r);
            MewActivity a = act;
            boolean focus = a != null && a.hasWindowFocus();
            boolean console = false;
            try {
                console = ConsolePanel.isOpen();
            } catch (Throwable ignored) {
            }
            log("probe " + id
                    + " popup=" + (popup != null && popup.isShowing())
                    + " attached=" + b.isAttachedToWindow()
                    + " shown=" + b.isShown()
                    + " alpha=" + fmt(b.getAlpha())
                    + " ty=" + fmt(b.getTranslationY())
                    + " size=" + b.getWidth() + "x" + b.getHeight()
                    + " loc=" + loc[0] + "," + loc[1]
                    + " gv=" + gv + " rect=" + r.left + "," + r.top + "," + r.right + "," + r.bottom
                    + " wvis=" + b.getWindowVisibility()
                    + " focus=" + focus
                    + " console=" + console);
        } catch (Throwable t) {
            logErr("probe failed", t);
        }
    }

    private static String fmt(float f) {
        return String.valueOf(Math.round(f * 1000f) / 1000f);
    }

    private static void next() {
        synchronized (queue) {
            if (queue.isEmpty()) return;
        }
        H.postDelayed(new Runnable() {
            public void run() {
                playNext();
            }
        }, 180);
    }

    private static FrameLayout ensureLayer(MewActivity a) {
        try {
            ViewGroup decor = (ViewGroup) a.getWindow().getDecorView();
            if (layer != null && layer.getParent() == decor && decorRef == decor) return layer;
            if (layer != null && layer.getParent() instanceof ViewGroup) {
                ((ViewGroup) layer.getParent()).removeView(layer);
            }
            layer = new FrameLayout(a);
            layer.setClickable(false);
            layer.setFocusable(false);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            lp.gravity = Gravity.TOP;
            decor.addView(layer, lp);
            decorRef = decor;
            layer.bringToFront();
            return layer;
        } catch (Throwable t) {
            logErr("layer failed", t);
            Log.w(TAG, "layer failed", t);
            return null;
        }
    }

    private static GradientDrawable round(int color, int radius, int strokeW, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        if (strokeW > 0) d.setStroke(strokeW, strokeColor);
        return d;
    }

    private static int dp(android.content.Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
