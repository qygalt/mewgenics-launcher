package ch.plum.mewgenics;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Vibrator;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;

/**
 * 触控层 v2：把触摸翻译成鼠标，两套操作模式。
 *
 * <pre>
 * 【标准模式】默认「智能」：面板点一下，地图画面点一下，只有战斗里才先瞄再点
 *   按下                → 光标立刻落到按下点：游戏马上出悬停说明（路径、命中率、说明）
 *   UI 面板 / 按钮      → 抬手就是一次点击（技能栏、结束回合、移动按钮、确认、菜单、
 *                        对话框都算）
 *   世界地图 / 家园画面 → 抬手就是一次点击（选节点、点家具都只点一次）
 *   战斗里的画面        → 第一下只瞄（出路径/说明，不走也不打），**同一位置再点才执行**
 *   判定「在不在战斗」  → 看屏幕右上角那条**行动顺序条**：战斗中它一直在，地图上没有。
 *                        取样 39%×8% 的一条，算饱和度 / 彩色占比 / 亮度三项投票，
 *                        每 1.5 秒后台巡检一次（只拷这一条，代价约一帧的零头）；
 *                        判失败保持上一次结论，第一次判失败按「地图」处理
 *   判定「面板还是画面」→ 按下瞬间截 176px 见方判一次；结果按 72dp 网格缓存 2.5 秒，
 *                        同一块地方结果永远一致，不会"这一下要两次、那一下只要一次"；
 *                        判不出来按面板（单击）—— 宁可快点，也不要整机点不动
 *   位置锚点            → 「移动」箭头、左下角那排武器/消耗品卡片，按**画面比例**直接
 *                        认成按钮：它们都是深色图标压在深色边框上，和地牢地板同一个
 *                        色调分布（真机几十次点击全判成画面），像素判据永远救不了
 *                        卡片那条框的是**整条左下角栏**，不是某几张卡片 —— 装备件数
 *                        会变（0~4 件）、猫的技能也会从 2 个长到 4 个，卡片位置跟着挪，
 *                        只有框整条才不受影响（详见 UiProbe.ANCHORS 的注释）
 *   按下后移动          → 超过 7dp 立刻补上左键按下并跟手：拖猫、拖道具、拖地图
 *                        （进入拖拽时抖一下，能感觉到"抓住了"）
 *   长按超过 500ms 再抬手 → 只看不点（按住看说明、然后松手取消）
 *   长按超过 500ms 再移开 → 只让光标跟手，**绝不补左键**，松手也不执行（"取消"）
 *   拖拽期间           → 第二根手指（手掌误触）一律忽略，不会掐断正在进行的拖拽
 *   启动器里可切「两段式」（连按钮都要点两下，最防误触）或「立即」（按下就点，最跟手）
 *
 *   ※ 「在不在战斗」的历史：v0.3.33 用顶部亮度 + 明暗跳变判，而**地图顶部的灰白
 *     城市图纸比战斗场景更亮**，于是地图被判成战斗，整张地图每一下都只瞄不点，
 *     玩家看到的就是"点什么都无效"（v0.3.41）。现在改看行动顺序条上的**色彩与几何**，
 *     三项投票互为兜底；并且兜底方向永远是"点得动"，不是"更安全"。
 * 【右键】左上角猫爪（两种模式都在，虚拟鼠标下就是"左右键开关"）
 *   按住             → 这段期间屏幕上的点击全部是右键（按下即按住右键）
 *   双击             → 锁定右键，此后不用按猫爪，所有点击都是右键（橙色环）
 *   锁定后单击       → 解除锁定
 *   按住拖动         → 挪猫爪位置
 *
 * 【中键】双指按住屏幕；第二根手指上下滑 = 滚轮
 *
 * 【虚拟鼠标模式】整屏当触摸板（和模拟器的那种一样）
 *   单指滑动          → 箭头跟着动：慢移精细（1.4 倍），快甩放大（最高 3.2 倍）
 *   轻点              → 在箭头位置左键单击（箭头尖上扩一圈白光，看得见点到了）
 *   按住 0.2 秒再滑   → 按住左键拖动（拖猫、拖道具、拉框、按住技能）
 *   按住猫爪（右键武装）→ 轻点=右键单击，按住不动=右键按住，按住拖动=右键拖拽，
 *                        松手才放开；双击猫爪=锁定右键，单击解锁（箭头同时变橙）
 *   双指轻点          → 右键单击（不用猫爪的快捷方式）；双指上下滑 = 滚轮
 *
 *   箭头画在一块 **setZOrderOnTop(true) 的透明 SurfaceView** 上 —— 和模拟器一样由
 *   SurfaceFlinger 直接合成在窗口之上，游戏的 SurfaceView、任何面板、任何视图树重建
 *   都压不住它（以前挂在 decorView 的视图树里，还会被 clipChildren 裁掉，表现为
 *   "经常消失 / 像被什么盖住了"）。视图版指针只留作兜底：这块 Surface 迟迟不 ready
 *   时自动顶上。
 * </pre>
 *
 * 关键约束：SDL 会把交给它的触摸合成鼠标左键，所以画面上的触摸一个都不能放给
 * Surface，否则会出现"左右同按 → 游戏判成中键"。这里在 Activity.dispatchTouchEvent
 * 一层全拦，自己只发 onNativeMouse。
 */
public final class TouchController {

    private static final String TAG = "MewTouch";

    private static final int MODE_STANDARD = 0;
    private static final int MODE_VIRTUAL = 1;

    /** onNativeMouse 的 action 与 Android MotionEvent 一致。 */
    private static final int A_DOWN = 0;
    private static final int A_UP = 1;
    private static final int A_MOVE = 2;

    /** button 是位掩码：1=左 2=右 4=中。 */
    private static final int B_LEFT = 1;
    private static final int B_RIGHT = 2;
    private static final int B_MIDDLE = 4;

    private static final float ANCHOR_DP = 24f;      // 同一位置的容差（手指复点很难比这更准）
    private static final float SLOP_DP = 7f;         // 超过就算拖动（越小越跟手；7dp≈1.6mm）
    /**
     * 长按分界：按住超过这个时间再移动，就当成「看说明之后把手指移开」——
     * 只让光标跟着走，绝不按左键，抬手也不执行。短于这段时间按住拖动才是拖拽。
     *
     * <p>500ms：手机上一次正常点击按下时长常在 120–350ms，420ms 会误伤"按得稍久一点"
     * 的点击（表现为"点了没反应，要再点一次"）。悬停说明在按下的瞬间就已经出来了，
     * 不需要靠长按去触发，所以这里可以放宽。
     */
    private static final long LONG_PRESS_MS = 500L;
    private static final float MOVE_DP = 2f;         // 光标最小步长
    private static final long CLICK_MIN_MS = 60L;    // 点击最短按下时长，防止游戏漏掉
    private static final long HOLD_GUARD_MS = 8000L; // 按住兜底释放
    private static final long DOUBLE_TAP_MS = 400L;  // 猫爪双击间隔
    private static final float PAD_DRAG_DP = 10f;    // 猫爪拖动阈值

    private static final long MIDDLE_CONFIRM_MS = 220L;
    private static final float SCROLL_SLOP_DP = 12f;
    private static final float SCROLL_STEP_DP = 24f;

    /** 虚拟鼠标（整屏当触摸板）：轻点最长时长，超过就算「按住」。 */
    private static final long VM_TAP_MAX_MS = 240L;
    /** 按住超过这个时间再动 = 按住左键拖动（拿东西、拖地图、拉框）。 */
    private static final long VM_PICKUP_MS = 200L;
    /** 长按后要动过这么多才算拖动，防止手指静止抖动被当成按住左键。 */
    private static final float VM_PICKUP_DP = 3.5f;
    /** 指针速度：慢移精细（1.4 倍），快甩最高 3.2 倍 —— 就是模拟器那种加速手感。 */
    private static final float VM_SPEED_MIN = 1.40f;
    private static final float VM_SPEED_MAX = 3.20f;
    /** 双指轻点的最长时长（超过就当成滚轮停顿，不右击）。 */
    private static final long VM_TWO_TAP_MS = 280L;
    /** 指针尖相对悬浮层原点的位置（dp）：逻辑坐标落在箭头尖上。 */
    private static final float PTR_TIP_X = 26f, PTR_TIP_Y = 22f;
    /** 箭头本体包围盒（dp，从尖端往右/往下）：与 drawArrow 的路径一致。 */
    private static final float PTR_W = 17f, PTR_H = 28f;
    /** 点击涟漪时长（毫秒）。 */
    private static final long RIPPLE_MS = 400L;
    /** 指针自愈巡检间隔：只做几次 getParent/可见性判断，几乎不耗电。 */
    private static final long CURSOR_WATCH_MS = 600L;

    private static Activity act;
    private static ViewGroup root;
    private static View surface;
    private static Pad pad;
    private static PauseBtn pause;
    private static Pointer ptr;
    /** 真正画箭头的层：z-on-top 透明 SurfaceView，压在窗口一切内容之上。 */
    private static CursorView cursor;
    private static ViewGroup decor;
    private static Vibrator vib;
    private static final Handler H = new Handler(Looper.getMainLooper());

    private static int mode = MODE_STANDARD;
    private static boolean needCenter;   // Surface 还没量到真实尺寸时，等第一次布局再居中
    private static float scaleX = 1f, scaleY = 1f;
    private static int surfL, surfT, surfW, surfH;

    // 光标（surface 局部坐标）
    private static float curX, curY;
    private static float sentX = -1f, sentY = -1f;
    private static int sentMask;

    // 画面手势
    private static int gamePtr = -1;
    private static float downX, downY;
    private static long downAt;
    private static boolean leftDown, rightDown, midDown, dragging;
    private static float anchorX = -1f, anchorY = -1f;
    /** UI 按钮：先只悬停，抬手才点击（按住超过 LONG_PRESS_MS 就是在看说明，不点）。 */
    private static boolean tapOnUp;
    /** 这次按下已经变成「长按后移开」：只悬停，抬手也不点、不记锚点。 */
    private static boolean longPressCancel;

    // 猫爪
    private static int padPtr = -1;
    private static boolean padDragging;
    private static float padRawX, padRawY;
    private static int padStartL, padStartT;
    private static boolean rightMode, rightLock;
    private static long lastPadTap;
    private static int padDx = -1, padDy = -1;
    /** 隐藏猫爪（手柄玩家不需要屏幕上的右键钮）。 */
    private static boolean hidePad;

    // 双指
    private static int secondPtr = -1;
    private static boolean scrollActive, middlePending;
    private static float scrollAnchorX, scrollAnchorY, scrollLastY, scrollAccum;

    // 虚拟鼠标
    private static float vmLastX, vmLastY;
    private static boolean vmPicked;
    /** 这一下按下时用的是哪个键（猫爪按着 = 右键）。 */
    private static int vmBtn = B_LEFT;
    /** 虚拟鼠标里"已经把某个键按住了"（右键武装 或 长按拖动）。 */
    private static boolean vmHeld;
    private static long vmDownAt;
    private static boolean vmTwoFinger;
    private static long vmTwoAt;
    private static boolean vmTwoMoved, vmConsumed;
    /** 单独一层浮层（挂在 decorView 上），视图版指针的兜底容器。 */
    private static android.widget.FrameLayout overlay;

    // 两侧黑边装饰（史蒂文背景图）：宽屏时把黑边换成竖条图案
    private static android.widget.ImageView sBarL, sBarR;
    private static int sBarW, sBarH;

    private static boolean pendingRelease;
    private static boolean padPaused;
    /** 暂停键按下的时刻：长按 = 打开调试控制台，短按 = ESC。 */
    private static long pauseDownAt;
    /** 调试控制台面板是否打开（0.4.44）：打开时触摸全部放行给视图树。 */
    static boolean consoleOpen;
    /** 双指/滚轮/先抬指之后：这轮抬手不要记成"已悬停"，否则下次点击会直接落下。 */
    private static boolean suppressAnchor;
    /** 本次按键按下的时刻（用于补足最短点击时长）。 */
    private static long pressTime;

    // 点击判定：智能（画面看场景分档，面板抬手即点）、两段式（一律先瞄后点）、立即（按下就点）
    private static final int RULE_SMART = 0;
    private static final int RULE_DOUBLE = 1;
    private static final int RULE_SINGLE = 2;
    private static int clickRule = RULE_SMART;

    private static final long PROBE_TIMEOUT_MS = 220L;

    /** 按下后正在等画面判定（这一下还没决定点不点）。 */
    private static boolean probePending;
    /** 判定还没回来，手指已经抬起了。 */
    private static boolean probeReleased;
    /** 这次触摸已经变成别的手势（拖动 / 双指 / 右键），判定回来也不要再补点击。 */
    private static boolean probeDropped;
    /** 判定回来时已经把光标放好了，抬手那次就别重复悬停/震动。 */
    private static boolean probeHovered;
    /** 每次按下递增；迟到的旧判定按序号丢弃。 */
    private static int probeSeq;
    /** 连续判定失败次数 / 是否已经提示过"判定不可用"。 */
    private static int probeFails;
    private static boolean probeWarned;
    private static float probeX, probeY;

    /**
     * 判定缓存：按 72dp 网格记住「上一回这一格判成了什么」，2.5 秒内直接复用。
     *
     * <p>这是对老版智能判定最重要的一处修补。老版每一拍都重新截屏，同一块地方会
     * 因特效、光照、悬停高亮翻来覆去 —— 玩家感受就是"同一处有时候一次有时候两次"。
     * 缓存按**格子**而不是按点，手指在同一格内抖动不会换结果；同一格要么一次、
     * 要么两次，在一段时间内完全一致。
     */
    private static final float PROBE_CELL_DP = 72f;
    /**
     * 缓存有效期。原来是 2.5 秒，太短 —— 特效、光照、悬停高亮一直在动，同一块地方
     * 隔两秒重判就可能翻个结论，手感就是「同一处有时一下有时两下」。
     * 现在 6 秒，一次判定管一段时间，明显更稳。
     */
    private static final long PROBE_CACHE_MS = 6000L;
    /** 邻域兜底要查的四个方向（上下左右）。 */
    private static final int[][] NEIGHBORS = {{0, -1}, {0, 1}, {-1, 0}, {1, 0}};
    private static final java.util.HashMap<Long, long[]> PROBE_CACHE = new java.util.HashMap<Long, long[]>();

    /**
     * 现在是不是在**战斗中**（看顶部那条行动顺序条，见 UiProbe.probeOrder）。
     *
     * <p>只影响一件事：画面里的点击是「一次生效」（地图/家园）还是「先瞄、同位置再点」
     * （战斗里点地格真的会走一步）。
     *
     * <p>默认 false（按地图处理）：游戏是从地图开始玩的，而 v0.3.41 那次「点什么都无效」
     * 就是默认 true 加上判据失灵造成的 —— 兜底必须偏向「点得动」，不能偏向「安全」。
     *
     * <p>刷新是**主动轮询**：每次按下时看时间戳，超过 1.2 秒就后台重判一次，判定结果
     * 只影响后续点击，从不阻塞当前这一下（所以点哪儿都是零延迟）。场景切换后最多
     * 1.2 秒状态就跟上了，而进出战斗都有动画/过场，实际远远够用。
     */
    private static boolean inBattle;
    private static long orderAt;
    private static boolean orderPending;
    /** orderPending 置真的时刻，用来发现「回调一直没来」。 */
    private static long orderPendingAt;
    /** 连续判不出来（拷屏失败 / 尺寸异常）的次数，见 refreshOrder 的兜底。 */
    private static int orderFails;
    /** 「倾向战斗」的连续次数，用于迟滞，见 refreshOrder。 */
    private static int orderAgree;
    private static final long ORDER_TTL_MS = 1200L;
    /** 一次判定最多等这么久；超过就当它丢了，强制重来。 */
    private static final long ORDER_STUCK_MS = 2500L;

    private static final Runnable RELEASE_RUN = new Runnable() {
        public void run() {
            pendingRelease = false;
            releaseNow();
        }
    };

    private static final Runnable MIDDLE_CONFIRM = new Runnable() {
        public void run() {
            if (secondPtr < 0 || scrollActive) return;
            middlePending = false;
            if (midDown) return;
            releaseAllQuiet();
            mouse(B_MIDDLE, A_DOWN, scrollAnchorX, scrollAnchorY);
            sentMask = B_MIDDLE;
            midDown = true;
            vibrate(14);
            log("中键按住（双指）");
            H.postDelayed(HOLD_GUARD, HOLD_GUARD_MS);
        }
    };

    private static final Runnable HOLD_GUARD = new Runnable() {
        public void run() {
            Log.w(TAG, "hold guard: force release");
            releaseAllQuiet();
            leftDown = rightDown = midDown = false;
            dragging = false;
            resetTwo();
        }
    };

    /** 判定迟迟不回来：按场景处理（宁可多按一下，也不许误触）。 */
    private static final Runnable PROBE_TIMEOUT = new Runnable() {
        public void run() {
            if (probePending) onProbeVerdict(UiProbe.UNKNOWN, "timeout");
        }
    };

    /**
     * 后台重判「是不是在战斗」，1.2 秒内不重复。
     *
     * <p>失败/判不出来时**保持上一次结论** —— 判断失灵不该让状态在战斗中来回跳。
     */
    private static void refreshOrder() {
        if (surface == null) return;
        long now = SystemClock.uptimeMillis();
        if (orderPending) {
            /* 回调一直没来：Surface 重建、PixelCopy 被系统丢掉，都可能让这一次判定
             * 永远不返回。以前这里直接 return，于是 orderPending 卡在 true，
             * **之后再也刷不到新结论**，inBattle 就冻结在最后一次的值上 ——
             * 战斗中退出到地图，状态还是「战斗」，地图上每一次点击都变成先瞄后点。
             * 这就是「地图为什么也点两次」的来源。超时强制重来。 */
            if (now - orderPendingAt < ORDER_STUCK_MS) return;
            orderPending = false;
            if (inBattle) {
                inBattle = false;
                log("场景判定卡住 " + ORDER_STUCK_MS + "ms，退回地图（单击）");
            }
        }
        if (orderAt != 0L && now - orderAt < ORDER_TTL_MS) return;
        orderPending = true;
        orderPendingAt = now;
        UiProbe.probeOrder(surface, H, new UiProbe.OrderCb() {
            public void onOrder(boolean battle, String detail) {
                orderPending = false;
                orderAt = SystemClock.uptimeMillis();
                /* 成功的回调 detail 一定以 " sat=" 开头；其余都是拷屏/尺寸失败。 */
                if (!detail.startsWith(" sat=")) {
                    /* 兜底：连续判不出来就把「战斗」这个结论丢掉。
                     *
                     * 这里以前是「保持上一次结论」，方向是对的（判据抖动不该让状态乱跳），
                     * 但它有个致命后果：一旦某次误判成战斗、之后拷屏又一直失败，
                     * inBattle 就永久卡在 true —— 全屏每一次点击都变成「先瞄后点」，
                     * 玩家感受到的就是「这个版本怎么什么都要双击」。
                     * 连坏 3 次（约 4.5 秒）说明判据本身已经不可信，退回地图（单击）：
                     * 宁可战斗里少一层防误触，也不能让整台机器点不动（v0.3.41 的教训）。 */
                    if (++orderFails >= 3 && inBattle) {
                        inBattle = false;
                        log("场景判定连续失败 " + orderFails + " 次，退回地图（单击）· " + detail);
                    } else {
                        log("场景判定失败（保持原状态）· " + detail);
                    }
                    return;
                }
                orderFails = 0;
                if (battle == inBattle) {
                    orderAgree = 0;
                    return;
                }
                /* 迟滞（v0.3.57）：**进入战斗要连续两次一致才认**，退回地图一次就够。
                 *
                 * 之前是一次就翻。而判据看的是画面顶部那一条，战斗里的特效、头像动画、
                 * 昼夜光照都会让它偶尔掉一票，于是状态在「战斗/地图」之间来回跳，
                 * 玩家看到的就是「大部分正常，有时候突然变成要点两下」。
                 *
                 * 方向是刻意不对称的：误判成「战斗」的代价是全屏双击（最烦），所以要求
                 * 连续确认；误判成「地图」的代价只是点地格少了一层确认，一次就放过。
                 * 进出战斗本来都有转场动画，多等 1.5 秒不影响操作。 */
                if (battle) {
                    if (++orderAgree < 2) {
                        log("场景 倾向战斗（1/2）· " + detail);
                        return;
                    }
                }
                orderAgree = 0;
                if (battle != inBattle) {
                    inBattle = battle;
                    log("场景 → " + (battle ? "战斗（画面里先瞄再点）" : "地图（点一次就生效）")
                            + " · " + detail);
                }
            }
        });
    }

    /**
     * 场景巡检：每 1.5 秒看一眼顶部那条行动顺序条。
     *
     * <p>只靠「按下时刷新」是不够的 —— 进战斗后玩家第一下点地格时，状态还是上一秒
     * 地图的结论，那一下就白走了。所以这里主动轮询，让状态在按下之前就是新的。
     * 一次只拷 39%×8% 的一条，采样三千多点，代价远小于一帧渲染。
     */
    private static final Runnable ORDER_TICK = new Runnable() {
        public void run() {
            if (act == null || surface == null) return;
            if (mode != MODE_STANDARD || clickRule != RULE_SMART) return;
            refreshOrder();
            H.postDelayed(this, 1500L);
        }
    };

    private TouchController() {
    }

    // ------------------------------------------------------------------ 安装

    static void install(Activity a, ViewGroup layout, View surf) {
        act = a;
        if (root != layout) {
            // 换了 Activity 的视图树：旧控件跟着旧树一起没了，重建
            try {
                if (cursor != null && cursor.getParent() instanceof ViewGroup) {
                    ((ViewGroup) cursor.getParent()).removeView(cursor);
                }
                if (overlay != null && overlay.getParent() instanceof ViewGroup) {
                    ((ViewGroup) overlay.getParent()).removeView(overlay);
                }
                if (sBarL != null && sBarL.getParent() instanceof ViewGroup) {
                    ((ViewGroup) sBarL.getParent()).removeView(sBarL);
                }
                if (sBarR != null && sBarR.getParent() instanceof ViewGroup) {
                    ((ViewGroup) sBarR.getParent()).removeView(sBarR);
                }
            } catch (Throwable ignored) {
            }
            pad = null;
            ptr = null;
            overlay = null;
            cursor = null;
            pause = null;
            sBarL = null;
            sBarR = null;
            ConsolePanel.dismiss();      // 调试控制台面板跟着旧视图树一起没了（0.4.44）
            consoleOpen = false;
            sBarW = 0;
            sBarH = 0;
        }
        root = layout;
        surface = surf;
        try {
            decor = act.getWindow() == null ? null : (ViewGroup) act.getWindow().getDecorView();
        } catch (Throwable t) {
            decor = null;
        }
        readPrefs();
        resolveScale();
        measureSurface();
        needCenter = surfW < 100 || surfH < 100;
        curX = surfW / 2f;
        curY = surfH / 2f;
        sentX = -1f;
        tapOnUp = false;
        longPressCancel = false;
        vmHeld = false;
        vmPicked = false;
        probePending = false;
        probeDropped = false;
        probeReleased = false;
        probeHovered = false;
        PROBE_CACHE.clear();
        H.removeCallbacks(PROBE_TIMEOUT);
        if (root != null && pad == null) {
            buildPad();
            buildPause();
            buildPointer();
            buildCursor();
        }
        refreshMode();
        hintOnce();
        layoutSideBars();
        if (surfW < 100 || surfH < 100) {
            // 还没量到真实尺寸（Surface 刚创建）：布局完再校一次
            H.postDelayed(new Runnable() {
                public void run() {
                    onLayoutChanged();
                }
            }, 400L);
        }
        // 两侧黑边装饰：decor 的布局常晚于 install/onLayoutChanged，多试几次确保画上。
        // （install 里 decor.getWidth() 多半还是 0，直接 return 了；这里按时间梯度重试。）
        final long[] delays = {300L, 900L, 2000L};
        for (final long d : delays) {
            H.postDelayed(new Runnable() {
                public void run() {
                    layoutSideBars();
                }
            }, d);
        }
    }

    /** 分辨率/窗口变了：重新量 surface 与缩放，并把光标夹回画面内。 */
    static void onLayoutChanged() {
        measureSurface();
        resolveScale();
        if (needCenter && surfW >= 100 && surfH >= 100) {
            needCenter = false;
            curX = surfW / 2f;
            curY = surfH / 2f;
            sentX = -1f;
        }
        curX = clamp(curX, 0f, surfW - 1f);
        curY = clamp(curY, 0f, surfH - 1f);
        layoutSideBars();
        if (mode == MODE_VIRTUAL) showPointer();
        else if (ptr != null) placePointer();
    }

    /** 长按暂停键 = 打开调试控制台（0.4.44）。 */
    private static void openConsole() {
        try {
            if (act == null || root == null) return;
            ConsolePanel.dismiss();
            releaseAllQuiet();
            consoleOpen = true;
            ConsolePanel.show(act, root, new Runnable() {
                public void run() {
                    consoleOpen = false;
                }
            });
            if (!ConsolePanel.isOpen()) consoleOpen = false;
            vibrate(20);
            log("console open");
        } catch (Throwable t) {
            consoleOpen = false;
            log("console open failed: " + t);
        }
    }

    /**
     * 抓现场（原长按暂停键的功能，现由控制台里的「抓现场」按钮调用）。黑屏卡死时画面可能还在刷新，运行时的"无新帧"检测就
     * 不会触发；这个标记文件一出现，看门狗立刻把所有线程的 rip / 所在函数 /
     * 阻塞的导入写进日志（keep.log 永不删除）。
     */
    static void requestDump() {
        try {
            File dir = new File(act.getExternalFilesDir(null), "user");
            if (!dir.isDirectory()) dir.mkdirs();
            File f = new File(dir, "dump.req");
            FileOutputStream out = new FileOutputStream(f);
            out.write('1');
            out.close();
            vibrate(40);
            log("已请求抓取现场");
        } catch (Throwable t) {
            log("dump.req 写入失败: " + t);
        }
    }

    /** 第一次进游戏给一句操作提示（只弹一次）。 */
    private static void hintOnce() {
        try {
            /* 0.4.39 进程隔离：游戏在 :game 进程，写的 prefs 放独立文件，避免与启动器
             * 进程各自缓存的同一份 XML 互相覆盖；旧键只读一次作迁移。 */
            SharedPreferences p = act.getSharedPreferences(Launcher.PREFS_GAME, Context.MODE_PRIVATE);
            SharedPreferences old = act.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE);
            if (p.getBoolean("hinted_v2", false) || old.getBoolean("hinted_v2", false)) return;
            p.edit().putBoolean("hinted_v2", true).apply();
            String msg;
            if (mode == MODE_VIRTUAL) {
                msg = "整屏当触摸板：滑动移箭头 · 轻点=左键 · 长按再滑=拖动 · 猫爪按住=右键（双击锁定） · 双指滑=滚轮";
            } else if (clickRule == RULE_SINGLE) {
                msg = "轻点=点击 · 按住=拖动 · 猫爪=右键（双击锁定） · 双指=中键";
            } else if (clickRule == RULE_DOUBLE) {
                msg = "一切都要点两下 · 按住=拖动 · 猫爪=右键（双击锁定） · 双指=中键";
            } else {
                msg = "按钮点一下 · 画面里先瞄再点（防误走） · 按住=拖拽 · 猫爪=右键（双击锁定） · 双指=中键";
            }
            android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
    }

    private static void readPrefs() {
        try {
            SharedPreferences p = act.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE);
            SharedPreferences pg = act.getSharedPreferences(Launcher.PREFS_GAME, Context.MODE_PRIVATE);
            mode = "virtual".equals(p.getString("touch_mode", "standard")) ? MODE_VIRTUAL : MODE_STANDARD;
            padDx = pg.getInt("pad_x", p.getInt("pad_x", -1));
            padDy = pg.getInt("pad_y", p.getInt("pad_y", -1));
            hidePad = p.getBoolean("hide_pad", false);
            int r = p.getInt("click_rule", RULE_SMART);
            clickRule = (r == RULE_DOUBLE || r == RULE_SINGLE) ? r : RULE_SMART;
        } catch (Throwable ignored) {
            mode = MODE_STANDARD;
            clickRule = RULE_SMART;
        }
    }

    private static void measureSurface() {
        surfL = 0;
        surfT = 0;
        surfW = 1;
        surfH = 1;
        try {
            if (surface != null) {
                int[] loc = new int[2];
                surface.getLocationOnScreen(loc);
                surfL = loc[0];
                surfT = loc[1];
                surfW = Math.max(1, surface.getWidth());
                surfH = Math.max(1, surface.getHeight());
            }
            if ((surfW < 100 || surfH < 100) && act != null) {
                // Surface 还没布局完：先用窗口尺寸兜底，免得光标被夹在 1 像素里
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                act.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                surfW = Math.max(surfW, Math.max(dm.widthPixels, dm.heightPixels));
                surfH = Math.max(surfH, Math.min(dm.widthPixels, dm.heightPixels));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void resolveScale() {
        try {
            Field fx = Class.forName("org.libsdl.app.SDLSurface")
                    .getDeclaredField("sViewToSurfaceX");
            fx.setAccessible(true);
            float v = fx.getFloat(null);
            if (v > 0.0001f && v < 100f) scaleX = v;
            Field fy = Class.forName("org.libsdl.app.SDLSurface")
                    .getDeclaredField("sViewToSurfaceY");
            fy.setAccessible(true);
            float w = fy.getFloat(null);
            if (w > 0.0001f && w < 100f) scaleY = w;
        } catch (Throwable t) {
            scaleX = 1f;
            scaleY = 1f;
        }
    }

    private static void buildPad() {
        pad = new Pad(act);
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(dp(58), dp(58));
        lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.leftMargin = padDx >= 0 ? dp(padDx) : dp(14);
        lp.topMargin = padDy >= 0 ? dp(padDy) : dp(14);
        root.addView(pad, lp);
        if (hidePad) pad.setVisibility(View.GONE);
        paintPad();
    }

    private static void buildPause() {
        pause = new PauseBtn(act);
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(dp(44), dp(44));
        lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.rightMargin = dp(14);
        lp.topMargin = dp(14);
        root.addView(pause, lp);
    }

    /**
     * 兜底的视图版箭头：挂在 decorView 的独立 FrameLayout 上。
     *
     * <p>正常情况下根本不显示 —— 主用 {@link #buildCursor()} 那块 z-on-top 的 Surface。
     * 只有当那块 Surface 迟迟拿不到（个别 ROM / 极旧驱动）才顶上，保证"至少还有个箭头"。
     */
    private static void buildPointer() {
        if (ptr != null) return;
        ptr = new Pointer(act);
        try {
            if (decor != null) {
                overlay = new android.widget.FrameLayout(act);
                overlay.setClickable(false);
                overlay.setFocusable(false);
                overlay.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                decor.addView(overlay);
                overlay.addView(ptr, new android.widget.FrameLayout.LayoutParams(dp(64), dp(64)));
                overlay.bringToFront();
            }
        } catch (Throwable t) {
            Log.w(TAG, "pointer overlay failed, fall back to layout", t);
            overlay = null;
        }
        if (overlay == null && root != null) {
            root.addView(ptr, new RelativeLayout.LayoutParams(dp(64), dp(64)));
        }
        ptr.setVisibility(View.GONE);
        placePointer();
    }

    /**
     * 箭头真正的那一层：**setZOrderOnTop(true) 的透明 SurfaceView**。
     *
     * <p>这是模拟器的做法，也是这套"箭头老是消失"的根治办法：
     * 普通 View 只能画在窗口自己的 buffer 里，一旦别的兄弟 View 排到它前面、
     * 或者被父容器 clipChildren 裁到边界外，看起来就是"被盖住了 / 不见了"。
     * z-on-top 的 Surface 是独立的一层，挡在窗口前面，
     * 游戏的 SurfaceView、任何面板、任何视图树重建都影响不到它。
     */
    private static void buildCursor() {
        if (cursor != null || decor == null) return;
        try {
            cursor = new CursorView(act);
            decor.addView(cursor, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            cursor.bringToFront();
        } catch (Throwable t) {
            Log.w(TAG, "cursor surface failed", t);
            cursor = null;
        }
    }

    /** 让箭头可见并压到最上层（游戏重新布局、Surface 重建后都能自己回来）。 */
    private static void showPointer() {
        if (mode == MODE_VIRTUAL) ensurePointerAttached();
        syncPointer();
        placePointer();
    }

    /** 巡检 / 自愈：浮层或 Surface 被摘掉了就重新挂回去。 */
    private static void ensurePointerAttached() {
        try {
            if (cursor != null && cursor.getParent() == null && decor != null) {
                decor.addView(cursor, new android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                Log.w(TAG, "cursor re-attached");
            }
            if (overlay != null && overlay.getParent() == null && decor != null) {
                decor.addView(overlay, new android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                if (ptr != null && ptr.getParent() == null) {
                    overlay.addView(ptr, new android.widget.FrameLayout.LayoutParams(dp(64), dp(64)));
                }
                Log.w(TAG, "pointer overlay re-attached");
            }
            if (cursor != null && cursor.getParent() != null) cursor.bringToFront();
        } catch (Throwable ignored) {
        }
    }

    /** 谁在画箭头：Surface 就绪就只留 Surface，否则退回视图版。 */
    private static void syncPointer() {
        boolean virt = mode == MODE_VIRTUAL;
        boolean surfaceOk = cursor != null && cursor.isReady();
        try {
            if (cursor != null && cursor.getVisibility() != (virt ? View.VISIBLE : View.GONE)) {
                cursor.setVisibility(virt ? View.VISIBLE : View.GONE);
            }
            boolean showView = virt && !surfaceOk;
            if (overlay != null && overlay.getVisibility() != (showView ? View.VISIBLE : View.GONE)) {
                overlay.setVisibility(showView ? View.VISIBLE : View.GONE);
            }
            if (ptr != null && ptr.getVisibility() != (showView ? View.VISIBLE : View.GONE)) {
                ptr.setVisibility(showView ? View.VISIBLE : View.GONE);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Surface 就绪 / 被重建：换回 Surface 画，并立刻补一帧。 */
    private static void onCursorReady() {
        syncPointer();
        placePointer();
    }

    /** Surface 反复画不出来（lockCanvas 连续失败）：永久退回视图版。 */
    private static void onCursorBroken() {
        Log.w(TAG, "cursor surface broken, fall back to view pointer");
        try {
            if (cursor != null) cursor.setVisibility(View.GONE);
        } catch (Throwable ignored) {
        }
        syncPointer();
        placePointer();
    }

    private static void refreshMode() {
        if (rightMode || rightLock) {
            rightMode = false;
            rightLock = false;
            releaseAllQuiet();
            rightDown = false;
        }
        vmHeld = false;
        vmPicked = false;
        // 猫爪两种模式都在：标准模式是"右键键"，虚拟鼠标下是"左右键开关"
        if (pad != null) pad.setVisibility(hidePad ? View.GONE : View.VISIBLE);
        paintPad();
        syncPointer();
        sentX = -1f;
        H.removeCallbacks(CURSOR_WATCH);
        if (mode == MODE_VIRTUAL) H.postDelayed(CURSOR_WATCH, CURSOR_WATCH_MS);
        /* 场景巡检只在「标准 + 智能」下有意义；切档/切模式后要重新排上。 */
        H.removeCallbacks(ORDER_TICK);
        if (mode == MODE_STANDARD && clickRule == RULE_SMART) {
            H.postDelayed(ORDER_TICK, 700L);
        }
        showPointer();
        log(mode == MODE_VIRTUAL ? "操作模式：虚拟鼠标" : "操作模式：标准");
    }

    /** 虚拟鼠标专用巡检：Surface 活着、可见、位置对，缺什么补什么。 */
    private static final Runnable CURSOR_WATCH = new Runnable() {
        public void run() {
            if (mode != MODE_VIRTUAL || act == null) return;
            ensurePointerAttached();
            syncPointer();
            placePointer();
            H.postDelayed(this, CURSOR_WATCH_MS);
        }
    };

    // ------------------------------------------------------------------ 分发

    /**
     * Activity.dispatchTouchEvent 全权接管。
     *
     * @return 恒为 true：画面上的触摸一律不交给 Surface，避免 SDL 合成左键
     */
    static boolean dispatch(MotionEvent e) {
        if (act == null || root == null) return false;
        if (consoleOpen && ConsolePanel.isOpen()) return false;   // 控制台开着：交给视图树（0.4.44）
        int action = e.getActionMasked();
        int idx = e.getActionIndex();
        int pid = e.getPointerId(idx);
        float rx = rawX(e, idx);
        float ry = rawY(e, idx);
        float x = rx - surfL;
        float y = ry - surfT;

        try {
            // --- 猫爪：按 pointerId 锁定归属，手指滑出去也还归它
            if (pad != null && pad.getVisibility() == View.VISIBLE) {
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                    if (padPtr < 0 && hit(pad, rx, ry)) {
                        padPtr = pid;
                        padDown(rx, ry);
                        return true;
                    }
                } else if (padPtr >= 0 && pid == padPtr) {
                    if (action == MotionEvent.ACTION_MOVE) {
                        padMove(e, pid);
                    } else if (action == MotionEvent.ACTION_UP
                            || action == MotionEvent.ACTION_CANCEL
                            || action == MotionEvent.ACTION_POINTER_UP) {
                        padUp();
                    }
                    return true;
                }
            }

            // --- 暂停键
            if (pause != null) {
                if (action == MotionEvent.ACTION_DOWN
                        && hit(pause, rx, ry)) {
                    padPaused = true;
                    pauseDownAt = SystemClock.uptimeMillis();
                    pause.setActive(true);
                    return true;
                }
                if (padPaused) {
                    if (action == MotionEvent.ACTION_UP) {
                        padPaused = false;
                        pause.setActive(false);
                        if (SystemClock.uptimeMillis() - pauseDownAt > 700L) {
                            openConsole();        // 长按：打开调试控制台（0.4.44）
                        } else {
                            sendKey(111);         // 短按：ESC
                            vibrate(8);
                            log("ESC");
                        }
                    } else if (action == MotionEvent.ACTION_CANCEL) {
                        padPaused = false;
                        pause.setActive(false);
                    }
                    return true;
                }
            }

            gesture(e, action, idx, pid, x, y);
        } catch (Throwable t) {
            Log.w(TAG, "dispatch failed", t);
            releaseAllQuiet();
            leftDown = rightDown = midDown = false;
            dragging = false;
            gamePtr = -1;
            padPtr = -1;
            resetTwo();
        }
        return true;
    }

    // -------------------------------------------------------------- 画面手势

    private static void gesture(MotionEvent e, int action, int idx, int pid,
                                float x, float y) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                gamePtr = pid;
                downX = x;
                downY = y;
                downAt = SystemClock.uptimeMillis();
                dragging = false;
                suppressAnchor = false;
                tapOnUp = false;
                longPressCancel = false;
                vmTwoFinger = false;
                vmTwoMoved = false;
                vmConsumed = false;
                if (mode == MODE_VIRTUAL) {
                    // 虚拟鼠标：左右键由猫爪选，按下落在箭头位置（见 vmDown）
                    showPointer();
                    vmDown(x, y);
                } else if (rightMode || rightLock) {
                    pressAt(B_RIGHT, x, y);
                    rightDown = true;
                    vibrate(10);
                } else {
                    standardDown(x, y);
                }
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (mode == MODE_VIRTUAL) {
                    vmTwoFinger = true;
                    vmTwoAt = SystemClock.uptimeMillis();
                    vmTwoMoved = false;
                    if (secondPtr < 0) {
                        secondPtr = pid;
                        scrollAnchorX = curX;
                        scrollAnchorY = curY;
                        scrollLastY = y;
                        scrollAccum = 0f;
                        scrollActive = false;
                    }
                    break;
                }
                if (rightMode || rightLock) {
                    // 按住猫爪时另一根手指点画面：这是第一根"画面手指"，直接右键
                    if (gamePtr < 0) {
                        gamePtr = pid;
                        downX = x;
                        downY = y;
                        downAt = SystemClock.uptimeMillis();
                        pressAt(B_RIGHT, x, y);
                        rightDown = true;
                        vibrate(10);
                    }
                    break;
                }
                beginSecond(pid, x, y);
                break;

            case MotionEvent.ACTION_MOVE: {
                if (mode == MODE_VIRTUAL) {
                    vmMove(e);
                    break;
                }
                int gi = e.findPointerIndex(gamePtr);
                if (gi < 0) break;
                float gx = rawX(e, gi) - surfL;
                float gy = rawY(e, gi) - surfT;

                if (secondPtr >= 0) {
                    scrollMove(e);
                    break;
                }
                if (rightDown) {
                    moveTo(gx, gy);
                    break;
                }
                float slop = dp(SLOP_DP);
                if (leftDown) {
                    moveTo(gx, gy);
                    if (!dragging && dist(gx, gy, downX, downY) > slop) dragging = true;
                    break;
                }
                if (tapOnUp) {
                    /* 还没按左键：小幅移动只更新悬停；超过 slop 就变成拖拽。 */
                    float ux = gx - downX, uy = gy - downY;
                    if (ux * ux + uy * uy > slop * slop) {
                        if (SystemClock.uptimeMillis() - downAt <= LONG_PRESS_MS) {
                            pressAt(B_LEFT, downX, downY);
                            leftDown = true;
                            dragging = true;
                            tapOnUp = false;
                            anchorX = -1f;
                            anchorY = -1f;
                            moveTo(gx, gy);
                            vibrate(10);     /* 抓住的手感：进入拖拽抖一下 */
                        } else {
                            // 长按后移开：不按左键，只让光标跟手（说明随悬停切换）
                            tapOnUp = false;
                            longPressCancel = true;
                            hover(gx, gy);
                        }
                    } else {
                        hover(gx, gy);
                    }
                    break;
                }
                float dx = gx - downX;
                float dy = gy - downY;
                if (dx * dx + dy * dy > slop * slop) {
                    // 第一下就滑了（或按住一会儿再拖）：当作拖动，按下左键跟手
                    // —— 拖猫、拖道具、拖地图全靠这一条，悬停和拖拽共存
                    dropProbe();
                    if (SystemClock.uptimeMillis() - downAt <= LONG_PRESS_MS) {
                        pressAt(B_LEFT, downX, downY);
                        leftDown = true;
                        dragging = true;
                        anchorX = -1f;
                        anchorY = -1f;
                        moveTo(gx, gy);
                        vibrate(10);
                    } else {
                        /* 按住很久（说明已经弹出来了）才移开：这就是「取消」——
                         * 绝不补左键，抬手指也不会执行技能 / 物品。 */
                        longPressCancel = true;
                        hover(gx, gy);
                    }
                } else {
                    hover(gx, gy);
                }
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (mode == MODE_VIRTUAL) {
                    vmUp(e, action, x, y);
                    break;
                }
                boolean cancel = action == MotionEvent.ACTION_CANCEL;
                if (rightDown) {
                    rightDown = false;
                    scheduleRelease();
                } else if (midDown) {
                    midDown = false;
                    scheduleRelease();
                } else if (leftDown) {
                    leftDown = false;
                    if (dragging) {
                        anchorX = -1f;      // 拖过就别把落点当"已悬停"
                        anchorY = -1f;
                    }
                    dragging = false;
                    scheduleRelease();
                } else if (tapOnUp) {
                    /* 抬手这一刻才点。按住超过 LONG_PRESS_MS 的算「看说明」，松手不执行。
                     *
                     * 按下点用 downX/downY 而不是抬手点 x/y：手指抬起的一瞬间坐标常会漂
                     * 几像素到十几像素，用抬手点会出现「按下在一格、抬起在隔壁格」，游戏
                     * 判定不成一次点击 —— 这正是"点了没反应、要再点一次"的来源之一。 */
                    long held = SystemClock.uptimeMillis() - downAt;
                    tapOnUp = false;
                    if (!cancel && held <= LONG_PRESS_MS) {
                        pressAt(B_LEFT, downX, downY);
                        leftDown = true;
                        dragging = false;
                        anchorX = -1f;
                        anchorY = -1f;
                        scheduleRelease();
                        leftDown = false;   // 释放已排好，状态归零
                        vibrate(9);
                        log("点击（抬手）" + (int) downX + "," + (int) downY);
                    } else {
                        log("长按不点 " + (int) downX + "," + (int) downY);
                    }
                } else if (longPressCancel) {
                    /* 长按后移开：全程没按左键，抬手什么都不发 —— 只当悬停。 */
                    longPressCancel = false;
                    probeHovered = false;
                    log("长按取消 " + (int) x + "," + (int) y);
                } else if (!cancel) {
                    if (probePending) {
                        // 判定还没回来：先记住手指已经抬起，等结果再决定点不点
                        probeReleased = true;
                    } else if (!suppressAnchor) {
                        // 先瞄：只算"已瞄到这儿"，不点击。锚点用按下点，
                        // 和真正点击时用的坐标保持一致（抬手点会漂）。
                        anchorX = downX;
                        anchorY = downY;
                        if (!probeHovered) {
                            hover(downX, downY);
                            vibrate(8);
                        }
                        probeHovered = false;
                        log("悬停 " + (int) downX + "," + (int) downY);
                    }
                } else {
                    dropProbe();
                }
                suppressAnchor = false;
                gamePtr = -1;
                resetTwo();
                break;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                if (mode == MODE_VIRTUAL) {
                    if (pid == secondPtr) {
                        long held = SystemClock.uptimeMillis() - vmTwoAt;
                        if (!vmConsumed && !scrollActive && !vmTwoMoved && !vmHeld
                                && held < VM_TWO_TAP_MS) {
                            // 双指轻点 = 右键（这里就得判定：第二根手指一抬，双指标记就没了）
                            vmRightClick();
                        }
                        secondPtr = -1;
                        vmTwoFinger = false;
                        scrollActive = false;
                        scrollAccum = 0f;
                    }
                    if (pid == gamePtr) {
                        gamePtr = -1;
                        for (int i = 0; i < e.getPointerCount(); i++) {
                            int q = e.getPointerId(i);
                            if (q == pid) continue;
                            gamePtr = q;
                            vmLastX = rawX(e, i) - surfL;
                            vmLastY = rawY(e, i) - surfT;
                            break;
                        }
                    }
                    break;
                }
                if (pid == secondPtr) {
                    if (middlePending && !midDown) {
                        // 双指快速轻点：补一次短促中键
                        mouse(B_MIDDLE, A_DOWN, scrollAnchorX, scrollAnchorY);
                        sentMask = B_MIDDLE;
                        midDown = true;
                        H.removeCallbacks(RELEASE_RUN);
                        H.postDelayed(RELEASE_RUN, 50L);
                        pendingRelease = true;
                        vibrate(12);
                    } else if (midDown) {
                        midDown = false;
                        scheduleRelease();
                    }
                    H.removeCallbacks(HOLD_GUARD);
                    resetTwo();
                } else if (pid == gamePtr) {
                    // 第一根手指先抬起：剩下的手指接管，别把落点记成"已悬停"
                    gamePtr = -1;
                    suppressAnchor = true;
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        int q = e.getPointerId(i);
                        if (q == pid || q == padPtr || q == secondPtr) continue;
                        gamePtr = q;
                        downX = rawX(e, i) - surfL;
                        downY = rawY(e, i) - surfT;
                        break;
                    }
                }
                break;
            }

            default:
                break;
        }
    }

    /**
     * 标准模式按下：先把光标放到按下点（游戏立刻出悬停说明），什么时候算点击看分档。
     *
     * <p>三档的区别只在「按下的这一刻算不算一次点击」：
     * <ul>
     *   <li>智能（默认）：面板/按钮抬手就点，画面里要看场景 —— 地图一次、战斗里先瞄后点；</li>
     *   <li>两段式：第一下只瞄，同一位置再点才生效（最防误触，但要连点两下）；</li>
     *   <li>立即：按下就按左键（最跟手，熟悉地图后可选）。</li>
     * </ul>
     * 三档都支持「按下后移动 = 拖拽」；智能档在画面里、以及两段式，还支持长按看说明。
     */
    private static void standardDown(float x, float y) {
        hover(x, y);

        /* 位置锚点**最优先，且不分档位**（v0.3.55）。
         *
         * 这套美术里「移动」箭头和左下角那排武器/消耗品卡片，长得和地牢地板一模一样，
         * 176px 取样方框的 u/d/e 和地板同分布，像素判据在原理上分不开 —— 只能按位置认。
         *
         * 为什么放到 clickRule 判断之前：这些是**确定的 UI 控件**，点一下就该生效。
         * 「两段式」的本意是防止在场景里误走一步，不该连按钮也罚两下；之前的顺序是
         * 两段式先 return，锚点根本没机会查，于是选了「两段式」的玩家会看到
         * 卡片、移动箭头全都要双击。 */
        String anchor = UiProbe.buttonAnchor(surface, x, y);
        if (anchor != null) {
            if (clickRule == RULE_SINGLE) {
                pressAt(B_LEFT, x, y);
                leftDown = true;
                vibrate(10);
                log("锚点按钮(" + anchor + ") 立即点击 " + (int) x + "," + (int) y);
            } else {
                tapOnUp = true;
                anchorX = -1f;
                anchorY = -1f;
                vibrate(9);
                log("锚点按钮(" + anchor + ") 单击 " + (int) x + "," + (int) y);
            }
            return;
        }

        if (clickRule == RULE_SINGLE) {
            pressAt(B_LEFT, x, y);
            leftDown = true;
            vibrate(10);
            log("左键按下（立即）");
            return;
        }
        if (clickRule == RULE_DOUBLE) {
            float slop = dp(ANCHOR_DP);
            if (anchorX >= 0f && dist(x, y, anchorX, anchorY) <= slop) {
                tapOnUp = true;
                vibrate(9);
                log("等抬手确认（同位置）");
            } else {
                log("先瞄（两段式）");
            }
            return;
        }
        /* 智能档：一边刷新「是不是在战斗」，一边查这一格上次判成了什么。
         *
         * 两套判定分工明确：
         *   - 「这块是面板还是画面」→ 按 72dp 格子缓存，同一块地方结果恒定；
         *   - 「现在是不是在战斗」→ 看顶部行动顺序条，1.2 秒一次后台轮询，不阻塞点击。
         * 画面里的点击要不要两次，只看后者 —— 地图上一次就够，战斗里才先瞄后点。 */
        log("锚点未中 " + UiProbe.ratioText(surface, x, y)
                + " " + (int) x + "," + (int) y);
        refreshOrder();
        int cached = cachedVerdict(x, y);
        if (cached != UiProbe.UNKNOWN) {
            applySmart(x, y, cached);
            return;
        }
        startProbe(x, y);
    }

    /**
     * 判定结果落地：面板 → 抬手点一次；地图/家园的画面 → 抬手点一次；
     * 战斗里的画面 → 第一下只瞄，同一位置再点才执行。
     */
    private static void applySmart(float x, float y, int verdict) {
        if (verdict == UiProbe.UI) {
            tapOnUp = true;
            anchorX = -1f;
            anchorY = -1f;
            vibrate(9);
            log("判定 UI 单击 " + (int) x + "," + (int) y);
            return;
        }
        if (!inBattle) {
            /* 地图 / 家园 / 商店：画面里点一下就是一下，选节点不该要点两次。 */
            tapOnUp = true;
            anchorX = -1f;
            anchorY = -1f;
            vibrate(9);
            log("判定 地图 单击 " + (int) x + "," + (int) y);
            return;
        }
        /* 战斗里的画面：第一下只把光标放上去（路径/说明立刻出来），同一处再点才执行。
         * 锚点在抬手时记（UP 分支），所以按下的坐标和真正点击的坐标一致。 */
        float slop = dp(ANCHOR_DP);
        if (anchorX >= 0f && dist(x, y, anchorX, anchorY) <= slop) {
            tapOnUp = true;
            anchorX = -1f;
            anchorY = -1f;
            vibrate(9);
            log("场景 确认点击 " + (int) x + "," + (int) y);
        } else {
            vibrate(8);
            log("场景 先瞄 " + (int) x + "," + (int) y);
        }
    }

    // ---------------------------------------------------------------- 判定缓存

    /**
     * 这一格（72dp）最近一次判定的结果；过期或没判过返回 UNKNOWN。
     *
     * <p><b>邻域兜底（v0.3.57）</b>：UI 控件的边缘经常压在 72dp 格线上，同一张卡片
     * 点中间和点边角会落进相邻两格，一格判成面板、一格判成画面 —— 玩家感受到的就是
     * 「同一个地方时灵时不灵、有时候突然要两下」。本格没结论时借用上下左右四格的结论，
     * 让边界处的判定连成一片，不再逐格突变。
     */
    private static int cachedVerdict(float x, float y) {
        long now = SystemClock.uptimeMillis();
        long key = probeCell(x, y);
        int v = cachedAt(key, now);
        if (v != UiProbe.UNKNOWN) return v;
        int cx = (int) (key >> 32);
        int cy = (int) key;
        for (int[] d : NEIGHBORS) {
            v = cachedAt(cellKey(cx + d[0], cy + d[1]), now);
            if (v != UiProbe.UNKNOWN) return v;
        }
        return UiProbe.UNKNOWN;
    }

    /** 取某一格的结论（顺带清掉过期的），没有就 UNKNOWN。 */
    private static int cachedAt(long key, long now) {
        long[] v = PROBE_CACHE.get(key);
        if (v == null) return UiProbe.UNKNOWN;
        if (now - v[1] > PROBE_CACHE_MS) {
            PROBE_CACHE.remove(key);
            return UiProbe.UNKNOWN;
        }
        return (int) v[0];
    }

    private static void cacheVerdict(float x, float y, int verdict) {
        if (verdict == UiProbe.UNKNOWN) return;      // 判不出来就别记，下次重新判
        if (PROBE_CACHE.size() > 512) PROBE_CACHE.clear();
        PROBE_CACHE.put(probeCell(x, y), new long[]{verdict, SystemClock.uptimeMillis()});
    }

    private static long cellKey(int cx, int cy) {
        return ((long) cx << 32) ^ (cy & 0xffffffffL);
    }

    private static long probeCell(float x, float y) {
        float cell = Math.max(1f, dp(PROBE_CELL_DP));
        return cellKey((int) Math.floor(x / cell), (int) Math.floor(y / cell));
    }

    private static void startProbe(float x, float y) {
        probeX = x;
        probeY = y;
        probePending = true;
        probeReleased = false;
        probeDropped = false;
        probeHovered = false;
        final int seq = ++probeSeq;
        H.removeCallbacks(PROBE_TIMEOUT);
        H.postDelayed(PROBE_TIMEOUT, PROBE_TIMEOUT_MS);
        UiProbe.probe(surface, x, y, H, new UiProbe.Callback() {
            public void onVerdict(int verdict, String detail) {
                if (seq != probeSeq) return;        // 上一次触摸的判定，扔掉
                onProbeVerdict(verdict, detail);
            }
        });
    }

    /** 这次触摸已经变成别的手势，判定回来也别补点击。 */
    private static void dropProbe() {
        if (probePending) probeDropped = true;
        tapOnUp = false;
    }

    private static void onProbeVerdict(int verdict, String detail) {
        if (!probePending) return;
        probePending = false;
        H.removeCallbacks(PROBE_TIMEOUT);
        boolean dropped = probeDropped;
        probeDropped = false;
        boolean released = probeReleased;
        probeReleased = false;
        /* 判不出来（截屏失败 / 机器不支持）一律按「面板」处理，也就是单击。
         * 反过来（当场景）会让整台机器上每一次点击都只瞄不点 —— 那才是灾难：
         * v0.3.41 的「点什么都无效」就是这条兜底方向搞反造成的。 */
        /* 单击的条件：面板 / 判不出来 / 不在战斗。只有「战斗里的画面」要走先瞄后点。 */
        boolean single = verdict != UiProbe.GROUND || !inBattle;
        log("判定 " + (verdict == UiProbe.UI ? "UI 单击"
                : verdict == UiProbe.GROUND ? (inBattle ? "战斗画面" : "地图画面 单击")
                : "未知 按单击") + " · " + detail);

        if (verdict == UiProbe.UNKNOWN) {
            if (++probeFails == 8 && !probeWarned) {
                probeWarned = true;
                try {
                    android.widget.Toast.makeText(act,
                            "画面判定不可用，已全部按单击处理。手感偏快可在启动器改成「两段式」",
                            android.widget.Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        } else {
            probeFails = 0;
            cacheVerdict(probeX, probeY, verdict);
        }

        if (dragging || leftDown) {
            /* 已经在拖了：绝不要把光标拉回按下点。老版在这里回拉过一次，
             * 拖到一半光标突然跳回去，游戏看到"鼠标瞬移"，拖动就断了。 */
            probeHovered = true;
            return;
        }
        if (dropped || rightDown || midDown || secondPtr >= 0) {
            // 双指 / 右键：只把光标放到落点，不点击
            hover(probeX, probeY);
            probeHovered = true;
            return;
        }

        boolean confirm = false;
        if (!single) {
            /* 场景：只有「刚刚在同一处瞄过」才算确认。锚点在抬手时记，容差 24dp。 */
            float slop = dp(ANCHOR_DP);
            confirm = anchorX >= 0f && dist(probeX, probeY, anchorX, anchorY) <= slop;
        }

        hover(probeX, probeY);
        probeHovered = true;

        if (single || confirm) {
            /* 面板，或场景的第二下：抬手就点。这里不立刻按左键 —— 按住看说明、
             * 然后移开取消，全程不按左键。 */
            vibrate(9);
            anchorX = -1f;
            anchorY = -1f;
            if (released) {
                // 判定回来时手指已经抬了：补这一击，否则这次触摸就白费了
                pressAt(B_LEFT, probeX, probeY);
                leftDown = false;
                scheduleRelease();
            } else {
                tapOnUp = true;     // 等抬手；超过 LONG_PRESS_MS 就不点了
            }
        } else {
            /* 场景的第一下：只把光标放上去（路径、命中率、说明立刻出现）。
             *
             * 绝不在这里按左键 —— 按了以后按住就变成拖拽，说明立刻消失；更要紧的
             * 是会直接走一步。玩家按住期间移动超过阈值时，ACTION_MOVE 才补
             * 「按下左键并从原点跟手」，悬停和拖拽共存在这里。 */
            vibrate(8);
            if (released) {
                anchorX = probeX;   // 手指已抬起：记成"已瞄过"，下一按就确认
                anchorY = probeY;
            }
        }
    }

    // -------------------------------------------------------------- 虚拟鼠标

    private static void vmDown(float x, float y) {
        vmDownAt = SystemClock.uptimeMillis();
        vmPicked = false;
        vmConsumed = false;
        vmHeld = false;
        // 猫爪正按着 / 已锁定右键：这一下用的是右键，否则左键
        vmBtn = (rightMode || rightLock) ? B_RIGHT : B_LEFT;
        vmLastX = x;
        vmLastY = y;
        // 先记住这次按下落在画面哪一点（轻点时用不到它，但拖着拖着要算距离）
        downX = x;
        downY = y;
        showPointer();
        if (rightMode) {
            /* 猫爪按着的时候手指落到触摸板 = 直接把右键按住 —— 这就是"右键也能长按"：
             * 轻点（抬手很快）= 右键单击，按住不动 = 右键一直按着，按住拖动 = 右键拖拽，
             * 全都到抬手才放开。
             * 只在"猫爪按住"时立刻按；锁定时仍按轻点/长按拖的规则走，
             * 否则锁着右键就没法单纯挪光标了。 */
            pressAt(B_RIGHT, curX, curY);
            rightDown = true;
            vmHeld = true;
            vibrate(10);
            rippleAtTip();
            log("虚拟鼠标：右键按下（猫爪）");
        }
    }

    private static void vmMove(MotionEvent e) {
        int gi = e.findPointerIndex(gamePtr);
        if (gi < 0) return;
        float x = rawX(e, gi) - surfL;
        float y = rawY(e, gi) - surfT;

        if (vmTwoFinger) {
            // 双指：上下滑 = 滚轮（一格 = 24dp）
            int si = secondPtr >= 0 ? e.findPointerIndex(secondPtr) : -1;
            if (si >= 0) {
                float sy = rawY(e, si) - surfT;
                float dy = sy - scrollLastY;
                scrollLastY = sy;
                scrollAccum += dy;
                float slop = dp(SCROLL_SLOP_DP);
                if (!scrollActive && Math.abs(scrollAccum) > slop) {
                    scrollActive = true;     // 动起来了：这一轮就不算"轻点右击"
                    vmTwoMoved = true;
                    scrollAccum = 0f;
                }
                if (scrollActive) {
                    float step = dp(SCROLL_STEP_DP);
                    int n = (int) (scrollAccum / step);
                    if (n != 0) {
                        scrollAccum -= n * step;
                        for (int i = 0; i < Math.abs(n); i++) wheel(n > 0 ? -1f : 1f);
                    }
                }
            }
            return;
        }

        float dx = x - vmLastX;
        float dy = y - vmLastY;
        vmLastX = x;
        vmLastY = y;

        long held = SystemClock.uptimeMillis() - vmDownAt;
        if (!vmHeld && !vmPicked && held >= VM_PICKUP_MS && dist(x, y, downX, downY) > dp(VM_PICKUP_DP)) {
            // 按住停一下再划 = 按住拖动（拖猫、拖道具、拉框、按住技能）；右键锁定就是右键拖
            vmPicked = true;
            pressAt(vmBtn, curX, curY);
            if (vmBtn == B_RIGHT) rightDown = true;
            else leftDown = true;
            vibrate(12);
            log("虚拟鼠标：按住拖动");
        }

        // 加速：慢移精细（1.4 倍），快甩放大（最高 3.2 倍）—— 模拟器那种手感
        float step = (float) Math.hypot(dx, dy);
        float span = VM_SPEED_MAX - VM_SPEED_MIN;
        float k = VM_SPEED_MIN + Math.min(span, step / Math.max(1f, dp(45f)) * span);
        moveTo(clamp(curX + dx * k, 0f, surfW - 1f), clamp(curY + dy * k, 0f, surfH - 1f));
    }

    private static void vmRightClick() {
        pressAt(B_RIGHT, curX, curY);
        scheduleRelease();
        vibrate(14);
        rippleAtTip();
        vmConsumed = true;
        log("虚拟鼠标：右键");
    }

    private static void vmUp(MotionEvent e, int action, float x, float y) {
        long held = SystemClock.uptimeMillis() - vmDownAt;
        if (action == MotionEvent.ACTION_UP && !vmConsumed) {
            if (vmHeld) {
                // 右键（猫爪按着）松手：快抬就是右键单击，按久了就是"右键按住"结束
                rightDown = false;
                scheduleRelease();
                if (held < VM_TAP_MAX_MS) {
                    vibrate(10);
                    log("虚拟鼠标：右键单击（猫爪）");
                } else {
                    vibrate(6);
                    log("虚拟鼠标：右键松开");
                }
            } else if (vmPicked) {
                // 松手 = 松开按住的键（左键拖动 / 锁定右键时的右键拖动）
                leftDown = false;
                rightDown = false;
                scheduleRelease();
                vibrate(6);
            } else if (vmTwoFinger) {
                if (!scrollActive && !vmTwoMoved && held < VM_TWO_TAP_MS) vmRightClick();
            } else if (held < VM_TAP_MAX_MS && dist(x, y, downX, downY) < dp(SLOP_DP)) {
                // 轻点 = 在箭头位置单击（猫爪锁定右键时就是右键单击）
                pressAt(vmBtn, curX, curY);
                leftDown = false;
                rightDown = false;
                scheduleRelease();
                vibrate(10);
                rippleAtTip();
                log(vmBtn == B_RIGHT ? "虚拟鼠标：右键单击（锁定）" : "虚拟鼠标：左键");
            }
        } else if (vmHeld) {
            rightDown = false;
            scheduleRelease();
        } else if (vmPicked) {
            leftDown = false;
            rightDown = false;
            scheduleRelease();
        }
        vmPicked = false;
        vmTwoFinger = false;
        vmConsumed = false;
        gamePtr = -1;
        resetTwo();
    }

    /** 箭头尖上扩散一圈白光（左右键都闪，右击时更亮一点）。 */
    private static void rippleAtTip() {
        if (cursor != null) cursor.ripple();
        if (ptr != null) ptr.ripple();
    }

    // -------------------------------------------------------------- 双指 / 滚轮

    private static void beginSecond(int pid, float x, float y) {
        if (secondPtr >= 0) return;
        if (leftDown && dragging) {
            /* 正在拖（猫 / 道具 / 地图）时又落下一根手指：多半是手掌边缘、拇指根误触。
             * 以前这里会立刻取消这次点击并转进「双指滚动」，拖到一半被硬生生掐断，
             * 手感就是"拖不动，得试好几次"。拖拽期间一律忽略第二根手指。 */
            log("拖拽中忽略第二指");
            return;
        }
        dropProbe();
        tapOnUp = false;            // 双指介入：这轮不再补点击
        longPressCancel = false;
        // 第一根手指可能已经按着左键（同位置第二下），先放掉，避免左右同按
        if (leftDown) {
            leftDown = false;
            releaseNow();
        }
        secondPtr = pid;
        scrollAnchorX = curX;
        scrollAnchorY = curY;
        scrollLastY = y;
        scrollAccum = 0f;
        scrollActive = false;
        middlePending = true;
        suppressAnchor = true;
        abortPendingClick();
        H.postDelayed(MIDDLE_CONFIRM, MIDDLE_CONFIRM_MS);
    }

    private static void scrollMove(MotionEvent e) {
        int si = e.findPointerIndex(secondPtr);
        if (si < 0) return;
        float y = rawY(e, si) - surfT;
        float dy = y - scrollLastY;
        scrollLastY = y;
        scrollAccum += dy;
        if (!scrollActive) {
            if (middlePending && Math.abs(dy) > dp(2f)) {
                H.removeCallbacks(MIDDLE_CONFIRM);
                H.postDelayed(MIDDLE_CONFIRM, MIDDLE_CONFIRM_MS);
            }
            if (Math.abs(scrollAccum) < dp(SCROLL_SLOP_DP)) return;
            H.removeCallbacks(MIDDLE_CONFIRM);
            middlePending = false;
            if (midDown) {
                midDown = false;
                releaseNow();
            }
            scrollActive = true;
            scrollAccum = 0f;
            hover(scrollAnchorX, scrollAnchorY);
            vibrate(8);
            return;
        }
        float step = dp(SCROLL_STEP_DP);
        float cap = step * 6f;
        if (scrollAccum > cap) scrollAccum = cap;
        else if (scrollAccum < -cap) scrollAccum = -cap;
        int n = (int) (scrollAccum / step);
        if (n == 0) return;
        scrollAccum -= n * step;
        for (int i = 0; i < Math.abs(n); i++) wheel(n > 0 ? -1f : 1f);
    }

    private static void resetTwo() {
        H.removeCallbacks(MIDDLE_CONFIRM);
        secondPtr = -1;
        scrollActive = false;
        middlePending = false;
        scrollAccum = 0f;
    }

    // ------------------------------------------------------------------ 猫爪

    private static void padDown(float rx, float ry) {
        padDragging = false;
        dropProbe();
        // 新一轮猫爪手势开始：这一轮还没在画面上按过键（padUp 靠它区分"点猫爪"和"拿猫爪按键"）
        vmHeld = false;
        padRawX = rx;
        padRawY = ry;
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) pad.getLayoutParams();
        padStartL = lp.leftMargin;
        padStartT = lp.topMargin;
        if (rightLock) {
            vibrate(8);
            return;                 // 锁定时按住猫爪不动，单击才解锁
        }
        rightMode = true;
        // 画面上如果还按着左键，先放掉，免得变成左右同按（游戏会判成中键）
        if (leftDown) {
            leftDown = false;
            releaseNow();
        }
        if (mode == MODE_VIRTUAL) {
            // 虚拟鼠标下猫爪只是"武装右键"，真正按下去要等手指落到触摸板上
            log("右键武装（按住猫爪）");
        }
        paintPad();
        placePointer();             // 箭头跟着变色，一眼看出现在是右键
        vibrate(8);
    }

    private static void padMove(MotionEvent e, int pid) {
        int pi = e.findPointerIndex(pid);
        if (pi < 0) return;
        float dx = rawX(e, pi) - padRawX;
        float dy = rawY(e, pi) - padRawY;
        if (!padDragging) {
            if (dx * dx + dy * dy < dp(PAD_DRAG_DP) * dp(PAD_DRAG_DP)) return;
            padDragging = true;
            if (rightMode) {
                rightMode = false;
                paintPad();
                if (rightDown) {
                    rightDown = false;
                    releaseNow();
                }
                placePointer();
            }
            vibrate(6);
        }
        movePad(padStartL + dx, padStartT + dy);
    }

    private static void padUp() {
        padPtr = -1;
        if (padDragging) {
            padDragging = false;
            savePad();
            return;
        }
        if (rightMode) {
            /* 一次轻点猫爪：rightMode 只覆盖"按住"这段时间，抬起就结束，所以它自己
             * 那套计数必须在这里做。以前计数写在下面对 rightLock 的检查之后，而
             * padDown 总会先把 rightMode 置上，这里又直接 return —— 双击永远走不到，
             * 锁定也就一直没生效过。 */
            boolean tapped = !rightDown && !vmHeld;   // 手指没在画面上按着键 = 纯点猫爪
            rightMode = false;
            paintPad();
            if (rightDown) {
                rightDown = false;
                releaseNow();
            }
            if (tapped) {
                long now = SystemClock.uptimeMillis();
                if (lastPadTap != 0 && now - lastPadTap < DOUBLE_TAP_MS) {
                    rightLock = true;
                    lastPadTap = 0;
                    paintPad();
                    vibrate(22);
                    log("右键锁定：开（双击猫爪）");
                } else {
                    lastPadTap = now;
                    vibrate(8);
                }
            } else {
                lastPadTap = 0;              // 按住期间点过画面：这不是双击的一半
            }
            placePointer();
            return;
        }
        if (rightLock) {
            rightLock = false;
            lastPadTap = 0;
            paintPad();
            placePointer();
            vibrate(14);
            log("右键锁定：关");
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastPadTap < DOUBLE_TAP_MS) {
            rightLock = true;
            lastPadTap = 0;
            paintPad();
            placePointer();
            vibrate(20);
            log("右键锁定：开");
        } else {
            lastPadTap = now;
        }
    }

    private static void movePad(float left, float top) {
        if (root == null || pad == null) return;
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) pad.getLayoutParams();
        int maxL = Math.max(0, root.getWidth() - pad.getWidth());
        int maxT = Math.max(0, root.getHeight() - pad.getHeight());
        int l = (int) clamp(left, 0, maxL);
        int t = (int) clamp(top, 0, maxT);
        padDx = Math.round(l / density());
        padDy = Math.round(t / density());
        if (lp.leftMargin == l && lp.topMargin == t) return;
        lp.leftMargin = l;
        lp.topMargin = t;
        pad.setLayoutParams(lp);
    }

    private static void savePad() {
        try {
            act.getSharedPreferences(Launcher.PREFS_GAME, Context.MODE_PRIVATE).edit()
                    .putInt("pad_x", padDx).putInt("pad_y", padDy).apply();
        } catch (Throwable ignored) {
        }
    }

    private static void paintPad() {
        if (pad == null) return;
        pad.setActive(rightMode || rightLock);
        pad.setLocked(rightLock);
    }

    private static void pauseTouch(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            pause.setActive(true);
        } else if (a == MotionEvent.ACTION_UP) {
            pause.setActive(false);
            sendKey(111);
            vibrate(8);
        } else if (a == MotionEvent.ACTION_CANCEL) {
            pause.setActive(false);
        }
    }

    // -------------------------------------------------------------- 鼠标注入

    private static void hover(float x, float y) {
        curX = x;
        curY = y;
        float dx = x - sentX;
        float dy = y - sentY;
        float step = dp(MOVE_DP);
        if (sentX < 0f || dx * dx + dy * dy >= step * step) {
            sentX = x;
            sentY = y;
            mouse(sentMask, A_MOVE, x, y);
        }
        placePointer();
    }

    private static void moveTo(float x, float y) {
        hover(x, y);
    }

    private static void pressAt(int btn, float x, float y) {
        cancelPending();
        if (sentMask != 0) {
            mouse(0, A_UP, curX, curY);
            sentMask = 0;
        }
        curX = x;
        curY = y;
        sentX = x;
        sentY = y;
        mouse(btn, A_DOWN, x, y);
        sentMask = btn;
        pressTime = SystemClock.uptimeMillis();
        placePointer();
    }

    private static void scheduleRelease() {
        long held = SystemClock.uptimeMillis() - pressTime;
        long wait = CLICK_MIN_MS - held;
        if (wait <= 0) {
            releaseNow();
            return;
        }
        pendingRelease = true;
        H.removeCallbacks(RELEASE_RUN);
        H.postDelayed(RELEASE_RUN, wait);
    }

    private static void releaseNow() {
        if (sentMask == 0) return;
        mouse(0, A_UP, curX, curY);
        sentMask = 0;
        placePointer();
    }

    private static void releaseAllQuiet() {
        cancelPending();
        releaseNow();
        H.removeCallbacks(HOLD_GUARD);
    }

    private static void cancelPending() {
        if (pendingRelease) {
            pendingRelease = false;
            H.removeCallbacks(RELEASE_RUN);
        }
    }

    private static void abortPendingClick() {
        // 双指介入时，第一根手指的抬手不再补点击
        cancelPending();
        releaseNow();
    }

    private static void mouse(int mask, int action, float x, float y) {
        try {
            // 缩放必须每次实时读：SDL 的 sViewToSurfaceX/Y 在 surfaceChanged / onSizeChanged
            // 里更新，顺序可能晚于我们的 onLayoutChanged。缓存一份旧值 = 鼠标位置偏移。
            // 反射读静态 float 字段开销极小，这里全量实时读，杜绝"指哪不打哪"。
            resolveScale();
            float sx = x * scaleX, sy = y * scaleY;
            SDLActivity.onNativeMouse(mask, action, sx, sy, false);
        } catch (Throwable t) {
            Log.w(TAG, "onNativeMouse failed", t);
        }
    }

    /**
     * 滚轮刻度。SDL 的 Java 端处理真实滚轮时发的是
     * onNativeMouse(0, ACTION_SCROLL(8), 水平, 垂直, false)，参数是格数，不能乘缩放。
     */
    private static void wheel(float notches) {
        try {
            SDLActivity.onNativeMouse(0, 8, 0f, notches, false);
        } catch (Throwable t) {
            Log.w(TAG, "wheel failed", t);
        }
    }

    private static void sendKey(final int code) {
        try {
            SDLActivity.onNativeKeyDown(code);
            H.postDelayed(new Runnable() {
                public void run() {
                    try {
                        SDLActivity.onNativeKeyUp(code);
                    } catch (Throwable ignored) {
                    }
                }
            }, 70L);
        } catch (Throwable t) {
            Log.w(TAG, "sendKey failed", t);
        }
    }

    // -------------------------------------------------------------- 两侧黑边装饰

    /**
     * 游戏按 16:9 出画面，宽屏手机上左右会留黑边。这里把黑边换成史蒂文图的竖条装饰。
     *
     * <p>移植自旧版 TouchOverlay.addSideBars，挂到 decorView（窗口最底层内容之上、
     * 但游戏 Surface 与猫爪/暂停键都会压在它上面，天然不挡操作）。
     *
     * <p>黑边为 0（16:9 及更窄的屏）就不画，绝不压到游戏画面；
     * 靠画面那一侧做 alpha 渐隐，让图案慢慢淡进黑边，不硬切。
     */
    private static void layoutSideBars() {
        try {
            // 挂到 root（mLayout，RelativeLayout，游戏画面 + 猫爪 + 暂停都在这一层）。
            // 尺寸用 decor（和 content 同宽高）；root 为 null 时退回 content 那层兜底。
            ViewGroup host = (root != null) ? root : contentHost();
            if (decor == null || host == null) return;
            boolean on = act.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE)
                    .getBoolean("side_bars", true);
            int W = decor.getWidth();
            int H = decor.getHeight();
            if (W <= 0 || H <= 0) return;

            // 游戏内容按 16:9 居中渲染，两侧黑边宽 = (W - H*16/9)/2。
            // 注意不能用 surfW（SDLSurface 是 MATCH_PARENT 全屏，getWidth() 返回整屏宽，
            // 会把 gameW 错算成整屏宽、slack 虚高；旧底座 surface 是 16:9 letterbox 才对得上）。
            int gameW = Math.round(H * 16f / 9f);
            int slack = Math.round((W - gameW) / 2f);
            if (!on || slack < dp(6)) {
                removeSideBars();
                return;
            }

            int bar = Math.min(slack + dp(10), Math.round(W * 0.12f));   // 咬进画面一点，渐隐落在画面边
            if (bar == sBarW && H == sBarH && sBarL != null && sBarR != null
                    && sBarL.getParent() == host) {
                return;
            }

            Bitmap l = loadAsset(act, "side_l.png");
            Bitmap r = loadAsset(act, "side_r.png");
            if (l == null || r == null) {
                Log.w(TAG, "side art missing, skip");
                return;
            }

            // 两条 bar x H 的 ARGB 位图 + 素材；剩余堆不够就放弃，低内存机上更安全
            Runtime rt = Runtime.getRuntime();
            long free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
            long need = (long) bar * H * 4L * 2L + (long) l.getWidth() * l.getHeight() * 8L;
            if (need > free / 2) {
                Log.w(TAG, "skip side bars: need " + need + " free " + free);
                removeSideBars();
                if (!l.isRecycled()) l.recycle();
                if (!r.isRecycled()) r.recycle();
                return;
            }

            removeSideBars();
            sBarW = bar;
            sBarH = H;

            // 插入位置：root 的子顺序是 [mSurface(游戏画面), pad(猫爪), pause(暂停)]。
            // 要"在游戏画面上、但在猫爪/暂停之下"，得插到 index 1（mSurface 之后）。
            // 直接 addView 到末尾会压到猫爪/暂停；挂 content 末尾也会盖住它们（上一版的 bug）。
            int insert = (host == root) ? 1 : -1;

            sBarL = new ImageView(act);
            sBarL.setImageBitmap(buildSideBar(l, bar, H, true));
            sBarL.setScaleType(ImageView.ScaleType.FIT_XY);
            sBarL.setClickable(false);
            sBarL.setFocusable(false);
            if (host == root) {
                RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(bar, H);
                lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                host.addView(sBarL, insert, lp);
            } else {
                host.addView(sBarL, new android.widget.FrameLayout.LayoutParams(
                        bar, H, Gravity.START | Gravity.TOP));
            }

            sBarR = new ImageView(act);
            sBarR.setImageBitmap(buildSideBar(r, bar, H, false));
            sBarR.setScaleType(ImageView.ScaleType.FIT_XY);
            sBarR.setClickable(false);
            sBarR.setFocusable(false);
            if (host == root) {
                RelativeLayout.LayoutParams rp = new RelativeLayout.LayoutParams(bar, H);
                rp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
                rp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                host.addView(sBarR, insert, rp);
            } else {
                host.addView(sBarR, new android.widget.FrameLayout.LayoutParams(
                        bar, H, Gravity.END | Gravity.TOP));
            }

            Log.i(TAG, "side bars: " + bar + "px x " + H + "px (window " + W + "x" + H + ", host "
                    + host.getClass().getSimpleName() + ")");
        } catch (Throwable t) {
            Log.w(TAG, "layoutSideBars failed", t);
        }
    }

    /**
     * 兜底那一层：android.R.id.content（一个 FrameLayout），游戏画面（setContentView）是它的
     * 子级。正常走 root（mLayout）；root 拿不到时退回这里，加末尾 = 在游戏画面之上。
     */
    private static ViewGroup contentHost() {
        try {
            if (act != null) {
                View ct = act.findViewById(android.R.id.content);
                if (ct instanceof ViewGroup) return (ViewGroup) ct;
            }
        } catch (Throwable t) {
            Log.w(TAG, "find content failed", t);
        }
        return decor;
    }

    private static void removeSideBars() {
        ImageView l = sBarL;
        ImageView r = sBarR;
        try {
            if (l != null && l.getParent() instanceof ViewGroup) {
                ((ViewGroup) l.getParent()).removeView(l);
            }
            if (r != null && r.getParent() instanceof ViewGroup) {
                ((ViewGroup) r.getParent()).removeView(r);
            }
        } catch (Throwable ignored) {
        }
        recycleView(l);
        recycleView(r);
        sBarL = null;
        sBarR = null;
        sBarW = 0;
        sBarH = 0;
    }

    private static void recycleView(ImageView v) {
        if (v == null) return;
        try {
            android.graphics.drawable.Drawable d = v.getDrawable();
            v.setImageDrawable(null);
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) b.recycle();
            }
        } catch (Throwable ignored) {
        }
    }

    private static Bitmap loadAsset(Context c, String name) {
        InputStream is = null;
        try {
            is = c.getAssets().open(name);
            return BitmapFactory.decodeStream(is);
        } catch (Throwable t) {
            Log.w(TAG, "asset " + name + " failed", t);
            return null;
        } finally {
            try {
                if (is != null) is.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 把一条素材铺成 bar x h 的装饰条：垂直镜像平铺（接缝对称看不出），
     * 靠画面那一侧 DST_IN 渐隐。
     *
     * @param innerRight true = 靠画面的一侧在右边（左边那条），false = 在左边
     */
    private static Bitmap buildSideBar(Bitmap src, int bar, int h, boolean innerRight) {
        Bitmap out = Bitmap.createBitmap(bar, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);

        float seg = (float) bar * src.getHeight() / src.getWidth();
        RectF dst = new RectF();
        int i = 0;
        for (float y = 0f; y < h; y += seg, i++) {
            c.save();
            if ((i & 1) == 1) {
                c.scale(1f, -1f, 0f, y + seg / 2f);   // 奇数段上下翻，接缝对称
            }
            dst.set(0f, y, bar, y + seg);
            c.drawBitmap(src, null, dst, p);
            c.restore();
        }

        // 靠画面那一侧渐隐：不透明端在画面外侧
        float fadeW = bar * 0.45f;
        float xOpaque = innerRight ? bar - fadeW : fadeW;
        float xClear = innerRight ? bar : 0f;
        Paint fade = new Paint(Paint.ANTI_ALIAS_FLAG);
        fade.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        fade.setShader(new LinearGradient(xOpaque, 0f, xClear, 0f,
                0xFFFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawRect(0f, 0f, bar, h, fade);
        return out;
    }

    private static void placePointer() {
        try {
            float px = surfL + curX - dp(PTR_TIP_X);
            float py = surfT + curY - dp(PTR_TIP_Y);
            boolean pressed = sentMask != 0 && sentMask != B_MIDDLE;
            boolean right = (sentMask & B_RIGHT) != 0 || rightMode || rightLock;
            if (cursor != null && cursor.isReady()) {
                cursor.setTip(px, py);
                cursor.setState(pressed, right);
            }
            if (ptr != null && ptr.getVisibility() == View.VISIBLE) {
                float vx = px, vy = py;
                if (overlay != null) {
                    int[] ol = new int[2];
                    overlay.getLocationOnScreen(ol);
                    vx -= ol[0];
                    vy -= ol[1];
                }
                ptr.setX(vx);
                ptr.setY(vy);
                ptr.setPressedState(pressed);
                ptr.setRight(right);
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 杂项

    private static boolean hit(View v, float rx, float ry) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            float pad = dp(8f);
            return rx >= loc[0] - pad && rx <= loc[0] + v.getWidth() + pad
                    && ry >= loc[1] - pad && ry <= loc[1] + v.getHeight() + pad;
        } catch (Throwable t) {
            return false;
        }
    }

    private static float rawX(MotionEvent e, int i) {
        return e.getRawX() + (e.getX(i) - e.getX(0));
    }

    private static float rawY(MotionEvent e, int i) {
        return e.getRawY() + (e.getY(i) - e.getY(0));
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2, dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float density() {
        try {
            return act == null ? 1f : act.getResources().getDisplayMetrics().density;
        } catch (Throwable t) {
            return 1f;
        }
    }

    private static int dp(float v) {
        return Math.round(v * density());
    }

    static void vibrate(int ms) {
        try {
            if (act == null) return;
            boolean on = act.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE)
                    .getBoolean("vibrate", true);
            if (!on) return;
            if (vib == null) vib = (Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE);
            if (vib != null) vib.vibrate(ms);
        } catch (Throwable ignored) {
        }
    }

    private static void log(String s) {
        Log.i(TAG, s);
    }

    // ------------------------------------------------------------- 自绘控件

    /** 左上角猫爪：常态半透明黑底白爪，按住/锁定米白底黑爪。 */
    static final class Pad extends View {
        private static final int INK_OFF = 0xFFFFFFFF;
        private static final int INK_ON = 0xFF1A1816;
        private static final int BG_OFF = 0x99000000;
        private static final int BG_ON = 0xFFF2EFE6;
        private static final int RING_OFF = 0xCCFFFFFF;
        private static final int RING_ON = 0xFF1A1816;
        private static final int LOCK_RING = 0xFFE08A20;

        private static Bitmap sPaw;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final Rect dst = new Rect();
        private boolean active, locked;

        Pad(Context c) {
            super(c);
            setClickable(false);
            setFocusable(false);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            loadPaw(c);
        }

        private static synchronized void loadPaw(Context c) {
            if (sPaw != null) return;
            InputStream is = null;
            try {
                is = c.getApplicationContext().getAssets().open("paw.png");
                sPaw = BitmapFactory.decodeStream(is);
            } catch (Throwable t) {
                Log.w(TAG, "paw.png missing", t);
            } finally {
                try {
                    if (is != null) is.close();
                } catch (Throwable ignored) {
                }
            }
        }

        void setActive(boolean on) {
            if (active != on) {
                active = on;
                invalidate();
            }
        }

        void setLocked(boolean on) {
            if (locked != on) {
                locked = on;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f, cy = h / 2f;
            float rad = Math.min(w, h) / 2f - dpi(1.5f);

            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active ? BG_ON : BG_OFF);
            cv.drawCircle(cx, cy, rad, fill);

            stroke.setStrokeWidth(dpi(locked ? 2.2f : 1.4f));
            stroke.setColor(locked ? LOCK_RING : (active ? RING_ON : RING_OFF));
            cv.drawCircle(cx, cy, rad, stroke);

            Bitmap bmp = sPaw;
            if (bmp != null) {
                dst.set(Math.round(cx - rad), Math.round(cy - rad),
                        Math.round(cx + rad), Math.round(cy + rad));
                fill.setStyle(Paint.Style.FILL);
                fill.setFilterBitmap(true);
                fill.setColorFilter(new PorterDuffColorFilter(
                        active ? INK_ON : INK_OFF, PorterDuff.Mode.SRC_IN));
                cv.drawBitmap(bmp, null, dst, fill);
                fill.setColorFilter(null);
            } else {
                fill.setColor(active ? INK_ON : INK_OFF);
                float u = rad * 0.92f;
                oval(cv, cx - u * 0.03f, cy + u * 0.22f, u * 0.36f, u * 0.26f, -9f);
                toe(cv, cx, cy, u, -136f, 0.52f, 0.134f, 0.142f, -12f);
                toe(cv, cx, cy, u, -108f, 0.60f, 0.155f, 0.166f, -4f);
                toe(cv, cx, cy, u, -72f, 0.60f, 0.158f, 0.170f, 4f);
                toe(cv, cx, cy, u, -44f, 0.52f, 0.132f, 0.140f, 13f);
            }
        }

        private void toe(Canvas cv, float cx, float cy, float u,
                         float deg, float dist, float rx, float ry, float rot) {
            double a = Math.toRadians(deg);
            oval(cv, cx + (float) (Math.cos(a) * u * dist),
                    cy + (float) (Math.sin(a) * u * dist), u * rx, u * ry, rot);
        }

        private void oval(Canvas cv, float x, float y, float rx, float ry, float rot) {
            cv.save();
            cv.rotate(rot, x, y);
            rf.set(x - rx, y - ry, x + rx, y + ry);
            cv.drawOval(rf, fill);
            cv.restore();
        }

        private float dpi(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }

    /** 右上角暂停键：一次 ESC。 */
    static final class PauseBtn extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bar = new RectF();
        private final RectF box = new RectF();
        private boolean active;

        PauseBtn(Context c) {
            super(c);
            setClickable(false);
            setFocusable(false);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
        }

        void setActive(boolean on) {
            if (active != on) {
                active = on;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f, cy = h / 2f;
            float half = (Math.min(w, h) - dpi(3f)) / 2f;
            float corner = dpi(7f);
            box.set(cx - half, cy - half, cx + half, cy + half);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active ? 0xFFF2EFE6 : 0x99000000);
            cv.drawRoundRect(box, corner, corner, fill);
            stroke.setStrokeWidth(dpi(1.4f));
            stroke.setColor(active ? 0xFF1A1816 : 0xCCFFFFFF);
            cv.drawRoundRect(box, corner, corner, stroke);

            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active ? 0xFF1A1816 : 0xFFFFFFFF);
            float bw = half * 0.20f, bh = half * 0.78f, gap = half * 0.22f, r = bw * 0.32f;
            bar.set(cx - gap - bw, cy - bh / 2f, cx - gap, cy + bh / 2f);
            cv.drawRoundRect(bar, r, r, fill);
            bar.set(cx + gap, cy - bh / 2f, cx + gap + bw, cy + bh / 2f);
            cv.drawRoundRect(bar, r, r, fill);
        }

        private float dpi(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }

    // ---------------------------------------------------------------- 箭头绘制

    /** 复用的绘制对象：只在 UI 线程画，不存在并发。 */
    private static final Path ARROW = new Path();
    private static final Paint A_FILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint A_STROKE = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * 画一个鼠标箭头（尖端在 tx,ty，u = 1dp 对应的像素）。
     *
     * <p>白底 + 黑边 + 右下投影：浅色地板和深色地板都看得清。按住变灰，
     * 右键武装变橙（一眼看出现在点下去是右键），点击时尖端扩散一圈白光。
     */
    static void drawArrow(Canvas cv, float tx, float ty, float u,
                          boolean pressed, boolean right, long age) {
        ARROW.reset();
        ARROW.moveTo(tx, ty);
        ARROW.lineTo(tx, ty + 24.0f * u);
        ARROW.lineTo(tx + 5.9f * u, ty + 18.4f * u);
        ARROW.lineTo(tx + 9.3f * u, ty + 26.8f * u);
        ARROW.lineTo(tx + 13.1f * u, ty + 25.1f * u);
        ARROW.lineTo(tx + 9.8f * u, ty + 16.9f * u);
        ARROW.lineTo(tx + 16.3f * u, ty + 16.1f * u);
        ARROW.close();

        A_FILL.setStyle(Paint.Style.FILL);
        A_FILL.setColor(0x70000000);
        cv.save();
        cv.translate(1.2f * u, 2.2f * u);
        cv.drawPath(ARROW, A_FILL);              // 投影
        cv.restore();

        A_FILL.setColor(right ? (pressed ? 0xFFE8B478 : 0xFFFFDFB8)
                : (pressed ? 0xFFCFCFCF : 0xFFFFFFFF));
        cv.drawPath(ARROW, A_FILL);

        A_STROKE.setStyle(Paint.Style.STROKE);
        A_STROKE.setStrokeJoin(Paint.Join.ROUND);
        A_STROKE.setStrokeWidth(1.6f * u);
        A_STROKE.setColor(right ? 0xFFCE7A16 : 0xCC000000);
        cv.drawPath(ARROW, A_STROKE);

        if (age >= 0 && age < RIPPLE_MS) {
            float t = age / (float) RIPPLE_MS;
            int a = (int) (0x78 * (1f - t));
            A_STROKE.setStrokeWidth((2.6f - 1.8f * t) * u);
            A_STROKE.setColor((a << 24) | 0x00FFFFFF);
            cv.drawCircle(tx, ty, (6f + 20f * t) * u, A_STROKE);
        }
    }

    /**
     * 箭头真正的那一层：setZOrderOnTop(true) 的透明 SurfaceView。
     *
     * <p>由 SurfaceFlinger 直接合成到窗口之上 —— 游戏的 SurfaceView、任何面板、
     * 任何视图树重建都压不住它。这是模拟器画鼠标指针的通行做法，
     * 也是"箭头老是消失 / 像被什么盖住了"的根治。
     */
    static final class CursorView extends SurfaceView implements SurfaceHolder.Callback {
        private boolean ready;
        private float tipX = -9999f, tipY = -9999f;
        private boolean pressed, right;
        private long rippleAt;
        private final Rect prev = new Rect();
        private boolean drawn;
        private int fails;

        private final Runnable tick = new Runnable() {
            public void run() {
                draw();
                long age = rippleAt == 0 ? -1 : SystemClock.uptimeMillis() - rippleAt;
                if (age >= 0 && age < RIPPLE_MS) H.postDelayed(this, 16L);
            }
        };

        CursorView(Context c) {
            super(c);
            setClickable(false);
            setFocusable(false);
            setWillNotDraw(true);
            getHolder().setFormat(PixelFormat.TRANSLUCENT);
            // 必须赶在 surface 创建之前：之后这块 surface 就压在窗口上面了
            setZOrderOnTop(true);
            getHolder().addCallback(this);
        }

        boolean isReady() {
            return ready;
        }

        void setTip(float x, float y) {
            if (Float.isNaN(x) || Float.isNaN(y)) return;
            if (drawn && Math.abs(x - tipX) < 0.5f && Math.abs(y - tipY) < 0.5f) return;
            tipX = x;
            tipY = y;
            draw();
        }

        void setState(boolean p, boolean r) {
            if (pressed == p && right == r) return;
            pressed = p;
            right = r;
            draw();
        }

        void ripple() {
            rippleAt = SystemClock.uptimeMillis();
            H.removeCallbacks(tick);
            H.post(tick);
        }

        public void surfaceCreated(SurfaceHolder h) {
            ready = true;
            drawn = false;
            prev.setEmpty();
            draw();
            TouchController.onCursorReady();
        }

        public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
            ready = true;
            drawn = false;
            prev.setEmpty();
            draw();
        }

        public void surfaceDestroyed(SurfaceHolder h) {
            ready = false;
            drawn = false;
            prev.setEmpty();
            H.removeCallbacks(tick);
        }

        /**
         * 整层清掉再画一个箭头。
         *
         * <p>为什么不只画"动过的那一块"（lockCanvas 带 dirty）：Surface 是双/三缓冲，
         * 带 dirty 的下一帧很可能拿到另一块 buffer，上一块里还留着旧位置的箭头，
         * 结果就是"两个箭头交替闪"。整层 CLEAR 一次约 10MB memset，1~2ms，
         * 只有手指真的在动时才会走到这里，换来的是绝对干净的指针。
         */
        private void draw() {
            if (!ready) return;
            float u;
            int w = getWidth(), ht = getHeight();
            if (w <= 1 || ht <= 1) return;
            if (Float.isNaN(tipX) || Float.isNaN(tipY)) return;
            try {
                u = getResources().getDisplayMetrics().density;
            } catch (Throwable t) {
                u = 1f;
            }
            long age = rippleAt == 0 ? -1 : SystemClock.uptimeMillis() - rippleAt;
            if (age >= RIPPLE_MS) rippleAt = 0;

            SurfaceHolder h = getHolder();
            Canvas c = null;
            try {
                c = h.lockCanvas();
                if (c == null) return;
                c.drawColor(0, PorterDuff.Mode.CLEAR);
                drawArrow(c, tipX, tipY, u, pressed, right, age);
            } catch (Throwable t) {
                if (++fails > 8) {
                    Log.w(TAG, "cursor lockCanvas keeps failing: " + t);
                    ready = false;
                    TouchController.onCursorBroken();
                }
                return;
            } finally {
                if (c != null) {
                    try {
                        h.unlockCanvasAndPost(c);
                    } catch (Throwable ignored) {
                    }
                }
            }
            fails = 0;
            drawn = true;
        }
    }

    /**
     * 视图版箭头 —— 只是兜底：那块 z-on-top 的 Surface 迟迟不就绪（个别机型）时顶上，
     * 保证"至少还有个指针"。正常情况永远是 GONE。
     */
    static final class Pointer extends View {
        private boolean pressed, right;
        private long rippleAt;

        Pointer(Context c) {
            super(c);
            setClickable(false);
            setFocusable(false);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }

        void setPressedState(boolean b) {
            if (pressed == b) return;
            pressed = b;
            invalidate();
        }

        void setRight(boolean b) {
            if (right == b) return;
            right = b;
            invalidate();
        }

        /** 在箭头尖上扩散一圈白光（轻点 / 右击时用）。 */
        void ripple() {
            rippleAt = SystemClock.uptimeMillis();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float u = getResources().getDisplayMetrics().density;
            long age = rippleAt == 0 ? -1 : SystemClock.uptimeMillis() - rippleAt;
            drawArrow(cv, PTR_TIP_X * u, PTR_TIP_Y * u, u, pressed, right, age);
            if (age >= 0 && age < RIPPLE_MS) postInvalidateOnAnimation();
        }
    }
}
