package ch.plum.mewgenics;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 按下瞬间截一小块画面，判断这一块是「UI 面板 / 按钮」、「可选格」还是「地面 / 场景」。
 *
 * <p>判定只服务于一件事：点在 **UI 面板 / 按钮** 上 → 这一次就是点击；点在**场景**里
 * （地面、格子、猫、道具、敌人）→ 先只悬停，同一位置再点才确认（防误触、也留出
 * 长按看说明以及按住拖拽的空间）。
 *
 * <p>绿格 / 黄格的颜色占比仍然算，但只写进日志不参与判定 —— 实测与草丛、地面完全重叠，
 * 详见 {@link #classify} 里的说明。
 *
 * <p>用了四个很粗但对缩放不敏感的统计量：
 * <ul>
 *   <li>u 颜色种类数：面板 = 底色 + 文字，通常 &lt; 40；地面像素画几十上百</li>
 *   <li>d 主色占比：面板大面积同色，通常 &gt; 0.5；地面纹理分散</li>
 *   <li>e 边缘比例：相邻采样点色差超阈值的比例；地面满屏纹理，面板只有文字有边</li>
 *   <li>g / y 绿 / 黄占比：可选格是游戏摊在场景上的一层均匀高亮，色相集中在绿（移动）
 *       或黄（攻击）；地形也偏绿偏黄，但纹理把色相摊开了，占比上不去</li>
 * </ul>
 *
 * <p>可选格优先于面板：把绿格判成面板的代价是「点一下就走」，正好是玩家最怕的误触；
 * 反过来面板多一点一下只是慢一拍。
 * 每次判定的原始数值都追加进 probe.log，导诊断文件时一起带走，便于按真机数据调阈值。
 */
final class UiProbe {

    static final int GROUND = 0;
    static final int UI = 1;
    /** 可选格：移动的绿格、攻击的黄格。当前不参与判定，只作为常量与日志留档。 */
    static final int TARGET = 2;
    static final int UNKNOWN = -1;

    interface Callback {
        void onVerdict(int verdict, String detail);
    }

    private static final String TAG = "MewProbe";

    /** 取样正方形边长（视图像素）。 */
    private static final int PATCH = 176;
    /** 每条边的取样点数，实际步长 = PATCH / GRID。 */
    private static final int GRID = 44;
    /** 单通道差超过这个值算一条边。 */
    private static final int EDGE_STEP = 34;

    /** 判定阈值：宁可把面板当地面（多按一下），也不许把地面当面板（误点）。 */
    private static final float MIN_DOMINANT = 0.58f;
    private static final float MAX_EDGE = 0.11f;
    /**
     * 颜色种类上限。原来是 18，真机 probe.log 证明这个值卡掉了带图标的按钮：
     * 战斗底部那排里，技能 / 结束回合是纯方格图标，量化后只有 10 来种颜色（判成按钮，
     * 一下生效）；而「移动」那个按钮带彩色脚印图标，量化后 32~37 种，于是被当成画面，
     * 同一排按钮手感却不一致（那个要点两下）。
     *
     * <p>放宽到 40 的依据：整份日志里「主色占比 ≥0.58 且边缘 ≤0.11（大面积纯色、几乎
     * 没有纹理）」却被颜色数挡掉的只有 15 条，占全部判定的 0.6%，u 值集中在 19~37；
     * 真正的地面/草丛是 50~140 种、边缘 0.15~0.30，离这两个门槛都很远。
     */
    private static final int MAX_UNIQUE = 40;
    /** 灰面板：主色占比够高 + 几乎无彩（菜单/对话框底色是中性灰）+ 边缘不多。 */
    private static final float GRAY_DOMINANT = 0.50f;
    private static final float GRAY_EDGE = 0.22f;
    private static final float GRAY_SAT = 0.05f;

    /**
     * 位置锚点表：{x0, y0, x1, y1}，全部相对**游戏画面**的比例（0~1）。
     *
     * <p>为什么需要这张表：这套美术里有一批控件**长得和地牢地板一模一样**，176px 取样
     * 方框的 u/d/e 和地板同分布，像素阈值在原理上分不开 —— 放宽到能认出它们，地板也会
     * 一起被认成按钮，那就是「点一下就白走一步」。所以这些控件按位置认。
     *
     * <p>每一条的数值都取自真机截图（游戏固定渲染 1920×864），四周留约 15px 手指容差。
     * 比例是相对**画面**算的，跟机型、分辨率、有没有黑边都无关（见 {@link #isButtonAnchor}）。
     *
     * <ul>
     *   <li><b>移动箭头</b>（1920×861 画面里 x 215~352、y 585~672 → 比例 0.112~0.183 /
     *       0.679~0.780）：深红箭头压在黑色描边和深色边框上。真机 probe.log 落在这上面的
     *       40 次点击**全部**判成 GROUND（u 25~35、d 0.27~0.37、e 0.16~0.26）。</li>
     *   <li><b>左下角武器 / 消耗品卡片带</b>（x 0.095~0.395、y 0.785~0.99）：深灰卡片 +
     *       黑描边 + 深色底板，同样全判成 GROUND（真机 u 15~34、d 0.17~0.54、e 0.16~0.30）。</li>
     * </ul>
     *
     * <p><b>卡片这一条按「带」写，不按单张卡片写</b>：这排卡片是**可选装备**的，装 0~4 件
     * 都合法；猫的技能也是从 2 个逐步解锁到 4 个。所以卡片数量一变，卡片的位置和整排宽度
     * 就跟着变 —— 任何「记住某张卡片的方框」的做法都只在当次截图里成立。这里框的是
     * **整条左下角栏**（x 0.07~0.42、y 0.77~1.0），比实测的 4 张卡片四周各多留一截：
     * 少装几张（整排变短、甚至居中）仍在框内，多装到 4 张也仍在框内。
     * 右边界 0.42 是**不能再往右**的地方 —— 再往右（0.42~0.60、y 0.78~0.95）是真地砖，
     * 框进去就等于「点地砖一下就走」。
     */
    private static final float[][] ANCHORS = {
            {0.100f, 0.650f, 0.200f, 0.805f},   // 战斗里左侧的「移动」箭头
            {0.070f, 0.770f, 0.420f, 1.000f},   // 左下角武器 / 消耗品整条带（装几件都在这）
            /* 屏幕最下面 9.5%：整条 HUD 带（卡片、技能栏、结束回合）。
             * 战斗画面在这一条里**没有地格** —— 视角再拉远，地格也被 HUD 压住。
             * 这条是给上面那条精确框兜底的：万一机型/UI 缩放让卡片带整体挪了几十像素，
             * 只要手指落在最底边，仍然算按钮、一下生效。 */
            {0.000f, 0.905f, 1.000f, 1.000f},
            /* 屏幕最上面 5.5%：行动顺序条 / 顶部菜单，同样不可能有地格。 */
            {0.000f, 0.000f, 1.000f, 0.055f},
    };
    /** 与 {@link #ANCHORS} 一一对应的名字，只用于日志（排查时一眼看出命中了哪一块）。 */
    private static final String[] ANCHOR_NAMES = {"移动箭头", "左下卡片带", "底边HUD带", "顶边HUD带"};

    /**
     * 按下点是不是落在「位置锚点」上。
     *
     * <p><b>两种坐标系都查一遍，任一命中即算命中</b>（v0.3.55）。原因：
     * <ul>
     *   <li>游戏把画面**拉伸铺满**视图时，正确的比例是 {@code sx/vw}（视图比例）；</li>
     *   <li>游戏保持宽高比、两侧留黑边时（{@code layoutSideBars} 就是为这种屏幕做的），
     *       正确的比例是「等比缩放 + 居中」换算出来的画面比例。</li>
     * </ul>
     * 之前只算后者，而 {@code getSurfaceFrame()} 在多数设备上返回的就是**视图尺寸**
     * （SDL 的 buffer 跟着 view 走），换算结果退化成视图比例 —— 一旦屏幕比例和游戏画面
     * 比例不一致（带黑边），锚点框就整体偏了一截，卡片和移动箭头全都落空，
     * 表现就是「这些按钮又要双击了」。
     *
     * <p>两套都查的风险很低：两套坐标的偏差方向是「视图比例偏内/偏外」，多出来的那部分
     * 是黑边或 UI 边缘，不是可走的地格。锚点表本身就留了 15px 手指容差。
     */
    static String buttonAnchor(View surface, float sx, float sy) {
        if (surface == null) return null;
        int vw = surface.getWidth();
        int vh = surface.getHeight();
        if (vw < 32 || vh < 32) return null;

        /* 一、视图比例：画面铺满整个视图（最常见的全屏情况）。 */
        String hit = hitAnchor(sx / vw, sy / vh);
        if (hit != null) return hit;

        /* 二、等比居中：画面保持宽高比、四周有黑边时，换算成画面内的真实比例。 */
        float bw = vw;
        float bh = vh;
        if (surface instanceof SurfaceView) {
            try {
                Rect fr = ((SurfaceView) surface).getHolder().getSurfaceFrame();
                if (fr.width() >= 200 && fr.height() >= 60) {
                    bw = fr.width();
                    bh = fr.height();
                }
            } catch (Throwable ignored) {
            }
        }
        float scale = Math.min(vw / bw, vh / bh);
        if (scale <= 0f) return null;
        float u = (sx - (vw - bw * scale) * 0.5f) / (bw * scale);
        float v = (sy - (vh - bh * scale) * 0.5f) / (bh * scale);
        return hitAnchor(u, v);
    }

    /** 在锚点表里查 (u,v)，命中返回名字。 */
    private static String hitAnchor(float u, float v) {
        for (int i = 0; i < ANCHORS.length; i++) {
            float[] a = ANCHORS[i];
            if (u >= a[0] && u <= a[2] && v >= a[1] && v <= a[3]) {
                return i < ANCHOR_NAMES.length ? ANCHOR_NAMES[i] : "anchor" + i;
            }
        }
        return null;
    }

    /**
     * 按下点在画面里的比例（只用于日志）。锚点没命中时记下来，下次就能直接看出
     * 是「比例算错」还是「框没框住」。
     */
    static String ratioText(View surface, float sx, float sy) {
        if (surface == null) return "";
        int vw = surface.getWidth();
        int vh = surface.getHeight();
        if (vw < 32 || vh < 32) return "";
        return String.format(java.util.Locale.ROOT, "u=%.3f v=%.3f view=%dx%d",
                sx / vw, sy / vh, vw, vh);
    }

    /**
     * 可选格（绿 / 黄）阈值。只看中心 60% 的采样点，避开格子交界处的地形；
     * 要求「够亮 + 够鲜艳 + 色相落在绿/黄区间」的像素占多数。
     * 门槛故意偏高：绿格覆盖一大片，可达 0.7 以上，绿色小图标远远到不了。
     */
    private static final float TARGET_GREEN = 0.34f;
    private static final float TARGET_YELLOW = 0.30f;
    private static final float TARGET_ANY = 0.38f;      // 绿 + 黄（攻击时两色常同屏）
    private static final int TARGET_MIN_VAL = 56;       // 0..255，太暗的多半是阴影
    private static final float TARGET_MIN_SAT = 0.30f;

    private static final long LOG_MAX = 192 * 1024L;
    private static final Object LOCK = new Object();

    private UiProbe() {
    }

    static void probe(final View surface, final float sx, final float sy,
                      final Handler h, final Callback cb) {
        if (surface == null || !(surface instanceof SurfaceView)) {
            cb.onVerdict(UNKNOWN, "no-surface");
            return;
        }
        if (Build.VERSION.SDK_INT < 24) {
            cb.onVerdict(UNKNOWN, "api<24");
            return;
        }
        final int vw = surface.getWidth();
        final int vh = surface.getHeight();
        if (vw < 32 || vh < 32) {
            cb.onVerdict(UNKNOWN, "view " + vw + "x" + vh);
            return;
        }
        int size = Math.min(PATCH, Math.min(vw, vh));
        int x0 = Math.round(sx) - size / 2;
        int y0 = Math.round(sy) - size / 2;
        x0 = Math.max(0, Math.min(vw - size, x0));
        y0 = Math.max(0, Math.min(vh - size, y0));

        final Bitmap bmp;
        try {
            bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            cb.onVerdict(UNKNOWN, "bitmap " + t);
            return;
        }
        // PixelCopy 是 API 24 才有的类，单独放在 Copy24 里，老机器不会因为类校验挂掉
        Copy24.request((SurfaceView) surface, new Rect(x0, y0, x0 + size, y0 + size),
                bmp, h, (int) sx, (int) sy, cb);
    }

    /**
     * 判断现在是不是在**战斗中**：只看屏幕右上角那条「行动顺序条」。
     *
     * <p>为什么要判：战斗里点地格会真的走一步、点敌人会开打，误触代价很大，所以
     * 场景里要「先瞄后点」；而世界地图上点节点、家园里点东西，点两下纯属折磨。
     *
     * <p>旧版（v0.3.41）判的是「顶部有多亮 + 明暗跳变几次」，结果**地图界面被误判成
     * 战斗**：地图顶部那张灰白城市图纸比战斗场景更亮，整张地图于是每一下都只瞄不点，
     * 玩家看到的就是「点什么都无效」。亮度和跳变都不能当主判据。
     *
     * <p>现在用三个在这套美术里真正稳定的量（实测 5 张真机截图，地图 2 张 / 战斗 3 张，
     * 取样区 x 58%~97%、y 1.5%~9.5%，即行动顺序条那一条）：
     * <ul>
     *   <li>sat 平均饱和度 —— 战斗 0.096~0.125，地图 0.030~0.031（地图顶部是纯灰线稿）</li>
     *   <li>col 高饱和像素占比 —— 战斗 1.5%~4.5%，地图 0.00%</li>
     *   <li>lum 平均亮度 —— 战斗 65~78，地图 133（战斗是夜色小巷，地图是白天图纸）</li>
     * </ul>
     * 三项投票、过两项即判战斗。单项失效（白天雪地战斗、带彩色的地图）还有另外两项
     * 兜底，不像旧版只有一路信号、一翻车就是全屏判错。
     *
     * <p>判不出来时由调用方**保持上一次结论**；第一次就判不出来按「地图」处理 ——
     * 宁可战斗里多瞄一下，也不能让整台机器点不动（这正是 v0.3.41 的教训）。
     */
    interface OrderCb {
        void onOrder(boolean inBattle, String detail);
    }

    private static Bitmap orderBmp;

    static void probeOrder(View surface, Handler h, OrderCb cb) {
        if (!(surface instanceof SurfaceView)) {
            cb.onOrder(false, "no-surface");
            return;
        }
        if (Build.VERSION.SDK_INT < 24) {
            cb.onOrder(false, "api<24");
            return;
        }
        final SurfaceView sv = (SurfaceView) surface;
        final int bw, bh;
        try {
            Rect fr = sv.getHolder().getSurfaceFrame();
            bw = fr.width();
            bh = fr.height();
        } catch (Throwable t) {
            cb.onOrder(false, "frame " + t);
            return;
        }
        if (bw < 200 || bh < 60) {
            cb.onOrder(false, "frame " + bw + "x" + bh);
            return;
        }
        final int rx;
        final int rw;
        final int ry;
        final int rh;
        /* 取样区按**画面**比例定（x 58%~97%、y 1.5%~9.5%，即右上角行动顺序条那一条），
         * 但 PixelCopy 的 Rect 是**视图坐标** —— 两者必须换算，不能直接拿 buffer 尺寸当
         * 视图尺寸用（v0.3.55 修正）。之前直接按 bw/bh 算 Rect，一旦 getSurfaceFrame()
         * 返回的是 buffer 尺寸而 view 尺寸不同，Rect 就会越界或拷到别的区域，判定一直
         * 失败，inBattle 就卡在上一次的值上（表现：全屏双击）。 */
        {
            int vw = sv.getWidth();
            int vh = sv.getHeight();
            if (vw < 32 || vh < 32) {
                cb.onOrder(false, "view " + vw + "x" + vh);
                return;
            }
            float sc = Math.min(vw / (float) bw, vh / (float) bh);
            if (sc <= 0f) {
                cb.onOrder(false, "scale " + sc);
                return;
            }
            float pw = bw * sc;      // 画面在视图里实际占的宽
            float ph = bh * sc;      // 以及高
            float ox = (vw - pw) * 0.5f;
            float oy = (vh - ph) * 0.5f;
            rx = Math.round(ox + pw * 0.58f);
            rw = Math.round(pw * 0.39f);
            ry = Math.round(oy + ph * 0.015f);
            rh = Math.round(ph * 0.080f);
            if (rw < 16 || rh < 8 || rx < 0 || ry < 0 || rx + rw > vw || ry + rh > vh) {
                cb.onOrder(false, "rect " + rx + "," + ry + " " + rw + "x" + rh + " in " + vw + "x" + vh);
                return;
            }
        }
        Bitmap b = orderBmp;
        if (b == null || b.getWidth() != rw || b.getHeight() != rh || b.isRecycled()) {
            try {
                b = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
                orderBmp = b;
            } catch (Throwable t) {
                cb.onOrder(false, "bmp " + t);
                return;
            }
        }
        try {
            /* 只拷这一条，不拷全屏：宽 39% × 高 8%，图像素量约为全屏的 1/32。 */
            PixelCopy.request(sv, new Rect(rx, ry, rx + rw, ry + rh), b,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        public void onPixelCopyFinished(int result) {
                            if (result != PixelCopy.SUCCESS) {
                                cb.onOrder(false, "copy=" + result);
                                return;
                            }
                            String s = orderStats(orderBmp);
                            cb.onOrder(s.charAt(0) == '1', s.substring(1));
                        }
                    }, h);
        } catch (Throwable t) {
            Log.w(TAG, "probeOrder failed", t);
            cb.onOrder(false, "fail " + t);
        }
    }

    /** 行动顺序条的三个统计量；返回 "1|detail" 或 "0|detail"。约 160 列 × 20 行采样。 */
    private static String orderStats(Bitmap bmp) {
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        final int stepX = Math.max(1, w / 160);
        final int stepY = Math.max(1, h / 20);
        double satSum = 0;
        double lumSum = 0;
        int n = 0;
        int col = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int c = bmp.getPixel(x, y);
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                int mx = Math.max(r, Math.max(g, b));
                int mn = Math.min(r, Math.min(g, b));
                double s = mx > 1 ? (mx - mn) / (double) mx : 0.0;
                int v = (r * 299 + g * 587 + b * 114) / 1000;
                satSum += s;
                lumSum += v;
                if (s > 0.25 && mx > 60) col++;
                n++;
            }
        }
        if (n == 0) return "0|empty";
        float sat = (float) (satSum / n);
        float colPct = col / (float) n;
        float lum = (float) (lumSum / n);
        int score = 0;
        if (sat >= 0.060f) score++;
        if (colPct >= 0.008f) score++;
        if (lum <= 105f) score++;
        /* 硬门槛（v0.3.55/56）：**没有任何彩色像素就一定不是战斗**。
         *
         * 实测地图顶部是纯灰线稿（col 0.00%），战斗的行动顺序条有彩色头像框
         * （col 1.5%~4.5%），这一项差了两个数量级，是全套判据里最硬的一条。
         * 而 sat / lum 这两票太容易被画面改动带偏 —— 比如修完水面和光效之后，
         * 地图顶部可能变暗一点、饱和度高一丁点，两票凑齐就把地图判成战斗，
         * 后果是全屏每一次点击都变成「先瞄后点」，玩家感受就是「什么都要双击」。
         *
         * v0.3.56 再收紧一档：**三项全过**才判战斗（原来两票就够）。
         * 实测战斗三项全中、地图三项全不中，中间没有任何模糊地带；
         * 宁可漏判（战斗里少一层防误触），也不能误判（地图上全屏双击）。 */
        boolean hasColor = colPct >= 0.004f;
        boolean battle = score >= 3 && hasColor;
        return (battle ? "1" : "0") + String.format(java.util.Locale.ROOT,
                " sat=%.3f col=%.1f%% lum=%.0f score=%d%s", sat, colPct * 100f, lum, score,
                hasColor ? "" : " nocol");
    }

    /** PixelCopy 相关全部关在这里，只有 API 24+ 才会被加载。 */
    private static final class Copy24 {
        /** PixelCopy 偶发 copy=1（源还没就绪）：立刻重来一次，别把 UNK 丢给判定。 */
        private static final int RETRIES = 2;

        static void request(SurfaceView sv, Rect rect, Bitmap bmp, Handler h,
                            int sx, int sy, Callback cb) {
            attempt(sv, rect, bmp, h, sx, sy, cb, 0, System.currentTimeMillis());
        }

        private static void attempt(final SurfaceView sv, final Rect rect, final Bitmap bmp,
                                    final Handler h, final int sx, final int sy, final Callback cb,
                                    final int tries, final long t0) {
            try {
                PixelCopy.request(sv, rect, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                    public void onPixelCopyFinished(int result) {
                        if (result != PixelCopy.SUCCESS && tries < RETRIES) {
                            attempt(sv, rect, bmp, h, sx, sy, cb, tries + 1, t0);
                            return;
                        }
                        int verdict;
                        String detail;
                        try {
                            if (result != PixelCopy.SUCCESS) {
                                verdict = UNKNOWN;
                                detail = "copy=" + result + " x" + (tries + 1);
                            } else {
                                String s = classify(bmp);
                                int bar = s.indexOf('|');
                                verdict = Integer.parseInt(s.substring(0, bar));
                                detail = s.substring(bar + 1);
                            }
                        } catch (Throwable t) {
                            verdict = UNKNOWN;
                            detail = "err " + t;
                        }
                        try {
                            bmp.recycle();
                        } catch (Throwable ignored) {
                        }
                        long ms = System.currentTimeMillis() - t0;
                        append(sv.getContext(), (verdict == UI ? "UI     "
                                : verdict == TARGET ? "TARGET "
                                : verdict == GROUND ? "GROUND " : "UNK    ")
                                + "x=" + sx + " y=" + sy + " " + detail + " " + ms + "ms");
                        cb.onVerdict(verdict, detail + " " + ms + "ms");
                    }
                }, h);
            } catch (Throwable t) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
                Log.w(TAG, "PixelCopy failed", t);
                cb.onVerdict(UNKNOWN, "fail " + t);
            }
        }
    }

    /**
     * 返回 "verdict|detail"，例如 "1|u=18 d=0.62 e=0.07"。
     * 用字符串回传是为了让 decision 与 detail 一次性带出来，省一个对象。
     */
    private static String classify(Bitmap bmp) {
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        final int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);

        final int stride = Math.max(1, PATCH / GRID);
        final int[] q = new int[GRID * GRID];
        final int[] cnt = new int[4096];
        int n = 0;
        for (int j = 0; j < GRID; j++) {
            int y = Math.min(h - 1, j * stride + stride / 2);
            int rowBase = y * w;
            for (int i = 0; i < GRID; i++) {
                int x = Math.min(w - 1, i * stride + stride / 2);
                int c = px[rowBase + x];
                // 量化到 4 位/通道：抵消升采样和抖动，只留结构
                int key = ((c >> 12) & 0xF00) | ((c >> 8) & 0xF0) | ((c >> 4) & 0xF);
                q[n++] = key;
                cnt[key]++;
            }
        }

        int unique = 0;
        int top = 0;
        float satSum = 0f;
        for (int k = 0; k < 4096; k++) {
            int v = cnt[k];
            if (v > 0) unique++;
            if (v > top) top = v;
        }
        for (int i = 0; i < n; i++) {
            int key = q[i];
            int r = (key >> 8) & 0xF;
            int g = (key >> 4) & 0xF;
            int b = key & 0xF;
            int mx = Math.max(r, Math.max(g, b));
            int mn = Math.min(r, Math.min(g, b));
            satSum += mx == 0 ? 0f : (mx - mn) / (float) mx;
        }
        float dominant = top / (float) n;
        float sat = satSum / n;

        int edges = 0;
        int pairs = 0;
        for (int j = 0; j < GRID; j++) {
            for (int i = 0; i < GRID; i++) {
                int idx = j * GRID + i;
                int a = q[idx];
                if (i + 1 < GRID) {
                    pairs++;
                    if (diff(a, q[idx + 1]) > EDGE_STEP) edges++;
                }
                if (j + 1 < GRID) {
                    pairs++;
                    if (diff(a, q[idx + GRID]) > EDGE_STEP) edges++;
                }
            }
        }
        float edge = pairs == 0 ? 1f : edges / (float) pairs;

        boolean flatPanel = unique <= MAX_UNIQUE && dominant >= MIN_DOMINANT && edge <= MAX_EDGE;
        boolean grayPanel = dominant >= GRAY_DOMINANT && sat <= GRAY_SAT && edge <= GRAY_EDGE;

        // 绿 / 黄可选格：色相集中度（只取中间 60% 的采样点，避开格子交界的地形）
        int cen = 0, gn = 0, yn = 0;
        final int lo = GRID * 3 / 10, hi = GRID * 7 / 10;
        for (int j = lo; j < hi; j++) {
            for (int i = lo; i < hi; i++) {
                int key = q[j * GRID + i];
                int r = ((key >> 8) & 0xF) * 17, g = ((key >> 4) & 0xF) * 17, b = (key & 0xF) * 17;
                int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                cen++;
                if (mx < TARGET_MIN_VAL || (mx - mn) < mx * TARGET_MIN_SAT) continue;
                float hue = hueOf(r, g, b, mx, mn);
                if (hue >= 68f && hue <= 172f) gn++;
                else if (hue >= 34f && hue <= 68f) yn++;
            }
        }
        float gRatio = cen == 0 ? 0f : gn / (float) cen;
        float yRatio = cen == 0 ? 0f : yn / (float) cen;
        /* 绿 / 黄可选格只做记录，不参与判定。
         *
         * 拿七张真机截图按同样参数离线复算过：绿格的绿占比 0.18~0.43，而普通草丛
         * 是 0.45 —— 完全重叠；黄格只有 0.03~0.14，和地面杂物一个量级。这游戏的
         * 画面饱和度太低，格子又是半透明叠加，靠颜色分不开，硬判只会把草地判成
         * 可选格，让人点两下才能走。所以这里只把 g/y 写进 probe.log 留档，
         * 真正要精确区分得换信号（悬停后的画面差分，或游戏内部的选择状态）。 */
        boolean hint = gRatio >= TARGET_GREEN || yRatio >= TARGET_YELLOW
                || (gRatio + yRatio) >= TARGET_ANY;

        int verdict = (flatPanel || grayPanel) ? UI : GROUND;
        String detail = String.format(java.util.Locale.ROOT, "u=%d d=%.2f e=%.2f s=%.3f g=%.2f y=%.2f%s",
                unique, dominant, edge, sat, gRatio, yRatio,
                hint ? " t-hint"
                        : flatPanel ? (unique > 18 ? " wide" : " flat")   // wide = 靠放宽的颜色数上限才判成按钮
                        : grayPanel ? " gray" : "");
        return verdict + "|" + detail;
    }

    /** 色相（度，0..360）。r/g/b 是 0..255。 */
    private static float hueOf(int r, int g, int b, int mx, int mn) {
        float d = mx - mn;
        if (d == 0f) return 0f;
        float h;
        if (mx == r) h = (g - b) / d;
        else if (mx == g) h = (b - r) / d + 2f;
        else h = (r - g) / d + 4f;
        h *= 60f;
        if (h < 0f) h += 360f;
        return h;
    }

    /** 两个 4 位/通道量化色的差（每通道最大 15，取最大值即可，够分辨结构）。 */
    private static int diff(int a, int b) {
        if (a == b) return 0;
        int dr = Math.abs(((a >> 8) & 0xF) - ((b >> 8) & 0xF)) * 17;
        int dg = Math.abs(((a >> 4) & 0xF) - ((b >> 4) & 0xF)) * 17;
        int db = Math.abs((a & 0xF) - (b & 0xF)) * 17;
        return Math.max(dr, Math.max(dg, db));
    }

    static File logFile(Context c) {
        return new File(c.getFilesDir(), "probe.log");
    }

    /** 追加一行到 probe.log（超 192 KB 直接从头写，只保留最近的一段）。 */
    static void append(Context c, String line) {
        if (c == null) return;
        synchronized (LOCK) {
            try {
                File f = logFile(c);
                if (f.length() > LOG_MAX) {
                    // 简单滚存：留最后 40 KB
                    byte[] tail = new byte[40960];
                    try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                        long from = Math.max(0, raf.length() - tail.length);
                        raf.seek(from);
                        raf.readFully(tail);
                    }
                    try (FileOutputStream out = new FileOutputStream(f, false)) {
                        out.write("-- 滚动 --\n".getBytes("UTF-8"));
                        out.write(tail);
                    }
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write((line + "\n").getBytes("UTF-8"));
                }
            } catch (Throwable t) {
                Log.w(TAG, "log failed", t);
            }
        }
    }
}
