package ch.plum.mewgenics;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/**
 * 水面 shader 修补（v0.3.52）。
 *
 * <p><b>为什么需要</b>：这游戏里洋红 (1,0,1) 是「水面」的占位色，美术把水画成洋红，
 * water pass 检测到洋红再替换成水色。所以只要这条 pass 有一环失效，玩家看到的就是
 * 一大片紫 —— 少数机型上确实会这样（反射 FBO 或水面贴图取不到有效内容）。
 * 包里的 shader 加了「采样到洋红就当没有」的兜底，正常设备上不会命中。
 *
 * <p><b>为什么两条路都写</b>：引擎是「真实文件优先」，游戏目录下
 * {@code shaders/water.shader} 会盖住 resources.gpak 里的同名条目（Mods 里清理旧
 * 噪点 shader 的逻辑也是基于这一点）。但「少数机型水变紫」修过两轮松散文件都没效果，
 * 而引擎读 shader 这一步在日志里完全没有审计信息，没法证实松散文件到底进没进加载流程，
 * 所以从 v0.3.60 起同时把补丁<b>等长覆盖进 resources.gpak</b>（超过原条目长度的那几个
 * 仍只写松散文件）。文件总长、条目表、data 段指纹都不变，玩家不用重下数据包。
 *
 * <p><b>为什么每次启动都检查</b>：玩家可能重装/重新导入数据包，目录会被覆盖；
 * 也可能换设备恢复备份。内容一致时直接跳过，不产生写入。
 */
final class ShaderFix {

    private static final String TAG = "Mewgenics";

    /** assets/fixshader/ 下的文件名，目标路径是 gameDir/shaders/同名。 */
    private static final String[] NAMES = {
            "water.shader", "water_flow.shader",          // 水面洋红占位色
            "textured_tile.shader",                       // 地砖层的水面（地图上的水池走这个）
            "ice.shader",                                 // 冰雪场景的水面
            "water_borders.shader",                       // 水岸线（洋红没认出来就不 discard，压在水上）
            "godray_with_noise.shader",                   // 洞穴光柱的条纹/摩尔纹
            "fog_with_noise.shader",                      // 洞穴雾的条纹/摩尔纹
            "noise_and_vignette.shader",                  // 噪点开关下的全屏模糊量随时间起伏
    };

    /**
     * 需要同时写进 resources.gpak 的那几个（水面）。
     *
     * <p>引擎读 shader 这一步在日志里没有任何审计信息，松散文件到底进没进加载流程
     * 没法从日志证实 —— 而「少数机型水变紫」已经修过两轮都没效果，不能再赌这一层。
     * gpak 是「真实文件优先」的回落层，直接写进包里就绕开了这个不确定性。
     *
     * <p>洞穴光效那两个不在这里：它们补丁后的体积比包内原文件大（多了平滑采样），
     * 而 gpak 条目首尾相接、没有偏移表，只能等长替换。
     */
    private static final String[] GPAK_NAMES = {
            "water.shader", "water_flow.shader", "textured_tile.shader", "ice.shader",
            "water_borders.shader",
            // 噪点/暗角：原版把全屏模糊半径取自**会滚动**的噪声图，采样位置每 1/24 秒
            // 整片平移，同一像素的模糊量跟着起伏 —— 开关一开就「一会糊一会清」。
            // 补丁保留 5 次采样（颗粒还在），只把半径改成空间随机、时间恒定的那张。
            // 补丁 4,717 B 与原条目等长，可以直接原地覆盖。
            "noise_and_vignette.shader",
    };

    private ShaderFix() {
    }

    /**
     * 启动横幅：把「这一局跑的到底是哪个版本、包里带的水面补丁是哪一代」写进 probe.log。
     *
     * <p>之前判断「补丁有没有装上」只能靠 shader 体积（3113 / 3132）反推，来回猜了三轮，
     * 结果发现对面跑的还是老版本。以后日志第一行就把版本号和判据代号写死，不用再推。
     */
    static void noteBuild(Context c) {
        String ver = "?", code = "?";
        try {
            android.content.pm.PackageInfo pi =
                    c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            ver = pi.versionName;
            code = String.valueOf(pi.versionCode);
        } catch (Throwable ignored) {
        }
        String gen = "读不到";
        try {
            byte[] w = readAsset(c, "fixshader/water.shader");
            if (w != null && w.length > 0) {
                String s = new String(w, "UTF-8");
                gen = w.length + " B · " + (s.contains("WPFIX2") ? "v2 比率判据"
                        : s.contains("purple(") ? "v1 绝对阈值" : "原版（没有补丁）");
            }
        } catch (Throwable ignored) {
        }
        try {
            UiProbe.append(c, "[app] Mewgenics 安卓版 " + ver + " (code " + code + ") · 水面补丁 " + gen);
        } catch (Throwable ignored) {
        }
    }

    static void apply(Context c, File gameDir) {
        if (c == null || gameDir == null) {
            return;
        }
        File dir = new File(gameDir, "shaders");
        for (String name : NAMES) {
            try {
                byte[] want = readAsset(c, "fixshader/" + name);
                if (want == null || want.length == 0) {
                    continue;
                }
                // 自检：写进去的东西至少得是两个 stage 都齐的 shader。
                // 万一下次改坏了资源、或者打包时截断，宁可退回原版也不要写个
                // 编不过的 shader 上去（那会让所有机型的水都变成紫色）。
                String src = new String(want, "UTF-8");
                if (!src.contains("void vert()") || !src.contains("void frag()")) {
                    Log.w(TAG, "[shaderfix] " + name + " 内容不完整，跳过");
                    continue;
                }
                File dst = new File(dir, name);
                if (dst.isFile() && dst.length() == want.length && same(dst, want)) {
                    probe(c, "松散文件 shaders/" + name + " 已是修补版");
                    continue;
                }
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    Log.w(TAG, "[shaderfix] 建不了目录 " + dir);
                    continue;
                }
                // 先写临时文件再改名：中途被杀也不会留下半截 shader 把画面搞坏。
                File tmp = new File(dir, name + ".tmp");
                write(tmp, want);
                if (dst.isFile() && !dst.delete()) {
                    Log.w(TAG, "[shaderfix] 删不掉旧 " + dst);
                }
                if (!tmp.renameTo(dst)) {
                    // 某些文件系统不支持改名，退化成直接覆盖。
                    write(dst, want);
                    tmp.delete();
                }
                Log.i(TAG, "[shaderfix] 写入 " + name + " (" + want.length + " B)");
                probe(c, "写入松散文件 shaders/" + name + " (" + want.length + " B)");
            } catch (Throwable t) {
                // 修补失败不能挡住进游戏：原版 shader 最多是水面颜色不对，游戏还能玩。
                Log.w(TAG, "[shaderfix] " + name + " 失败", t);
                probe(c, "松散文件 shaders/" + name + " 失败：" + t);
            }
        }
        try {
            patchGpak(c, gameDir);
        } catch (Throwable t) {
            Log.w(TAG, "[shaderfix] 写资源包失败", t);
        }
    }

    /**
     * 把水面 shader 等长覆盖进 resources.gpak。
     *
     * <p>gpak 没有偏移表，条目首尾相接，所以只能「新内容不超出原长度」地原地覆盖，
     * 短了就用空格补齐（GLSL 末尾的空格/换行是合法的）。这样文件总长、条目表、
     * data 段指纹全都不变 —— {@code Mods} 那套校验和「不用重下数据包」都不受影响。
     *
     * <p>写入策略：先读原字节留底，写完读回比对，不一致就写回去。
     */
    private static void patchGpak(Context c, File gameDir) {
        File gpak = new File(gameDir, "resources.gpak");
        if (!gpak.isFile() || gpak.length() < (1L << 20)) {
            probe(c, "资源包不存在或过小：" + gpak);
            return;
        }
        Mods.Index ix;
        try {
            ix = Mods.readIndex(gpak);
        } catch (Throwable t) {
            Log.w(TAG, "[shaderfix] 资源包读不了条目表", t);
            probe(c, "资源包条目表读不了：" + t.getMessage());
            return;
        }
        // 这里**不再**要求 data 段贴在文件末尾（ix.ready）。那个条件只在 Mods.apply
        // 「整段重写 data 区」时才必要；这里是等长原地写，偏移是否可信只取决于条目表
        // 与文件长度是否自洽，而 readIndex 已经把不自洽的包直接判成损坏抛出来了。
        //
        // v0.4.0 起数据包换回官方原版布局（data 段在中间，后面还有 levels/swfs），
        // 旧代码在 ready 处就 return 了 —— 于是水面那五个 shader 也一起没写进包，
        // 只剩松散文件那条路。这是「换了包以后画面又变回去」的真正原因。
        if (ix.paths.isEmpty() || ix.calcLen + ix.tailExtra != ix.fileLen) {
            probe(c, "资源包条目表不自洽（calcLen " + ix.calcLen + " / file " + ix.fileLen
                    + " / tail " + ix.tailExtra + "），跳过原地覆盖");
            return;
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(gpak, "rw");
            for (String name : GPAK_NAMES) {
                String path = "shaders/" + name;
                int i = ix.paths.indexOf(path);
                if (i < 0) {
                    probe(c, "资源包里没有 " + path);
                    continue;
                }
                int size = ix.sizes.get(i);
                long off = ix.offs.get(i);
                byte[] want = readAsset(c, "fixshader/" + name);
                if (want == null || want.length == 0 || want.length > size) {
                    // 比原条目大就没法等长替换了，松散文件那条路还留着。
                    Log.w(TAG, "[shaderfix] " + path + " 放不进 " + size + " B，跳过");
                    probe(c, path + " 放不进 " + size + " B（补丁 " + (want == null ? -1 : want.length) + " B）");
                    continue;
                }
                byte[] padded = new byte[size];
                System.arraycopy(want, 0, padded, 0, want.length);
                java.util.Arrays.fill(padded, want.length, size, (byte) ' ');
                raf.seek(off);
                byte[] old = new byte[size];
                raf.readFully(old);
                if (java.util.Arrays.equals(old, padded)) {
                    probe(c, path + " 包内已是修补版（" + size + " B）");
                    continue;                       // 已经是修好的版本
                }
                raf.seek(off);
                raf.write(padded);
                raf.getFD().sync();
                // 读回校验：写坏了就把原内容放回去，宁可水紫也不要把包搞坏。
                raf.seek(off);
                byte[] back = new byte[size];
                raf.readFully(back);
                if (!java.util.Arrays.equals(back, padded)) {
                    raf.seek(off);
                    raf.write(old);
                    raf.getFD().sync();
                    Log.w(TAG, "[shaderfix] " + path + " 写入校验失败，已回滚");
                    probe(c, path + " 写入校验失败，已回滚");
                    continue;
                }
                Log.i(TAG, "[shaderfix] 资源包内 " + path + " 已更新");
                probe(c, path + " 已等长覆盖进资源包（" + want.length + "/" + size + " B）");
            }
            probeWallet(c, raf, ix, gameDir);
        } catch (Throwable t) {
            Log.w(TAG, "[shaderfix] 资源包写入失败", t);
            probe(c, "资源包写入失败：" + t);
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
     * 把钱包上限的当前状态打进诊断：**包内那份**和**松散文件那份**分别是多少。
     *
     * <p>「模组开了、游戏里还是 99」这件事查了很久都没有结论，缺的就是这一行：
     * 包内 999 + 松散 999 却还是 99 → 引擎两条都没读，得换思路；
     * 包内 99 + 松散 999 → 引擎读的是包内，说明包内补丁没落上；
     * 两份都是 99 → 根本没应用成功。
     */
    private static void probeWallet(Context c, RandomAccessFile raf, Mods.Index ix, File gameDir) {
        try {
            byte[] k = "wallet_size 999".getBytes("UTF-8");
            String inPak = "无此条目";
            int i = ix.paths.indexOf(Mods.WALLET_PATH);
            if (i >= 0) {
                int size = ix.sizes.get(i);
                if (size > 0 && size < (1 << 20)) {
                    byte[] b = new byte[size];
                    raf.seek(ix.offs.get(i));
                    raf.readFully(b);
                    int n = Mods.countOf(b, k);
                    inPak = n > 0 ? ("999×" + n) : "99";
                }
            }
            String loose = "无";
            File f = new File(gameDir, Mods.WALLET_PATH);
            if (f.isFile() && f.length() > 0 && f.length() < (1 << 20)) {
                byte[] b = new byte[(int) f.length()];
                FileInputStream in = new FileInputStream(f);
                try {
                    int off = 0;
                    while (off < b.length) {
                        int n = in.read(b, off, b.length - off);
                        if (n <= 0) {
                            break;
                        }
                        off += n;
                    }
                } finally {
                    in.close();
                }
                int n = Mods.countOf(b, k);
                loose = n > 0 ? ("999×" + n) : "99";
            }
            probe(c, "[wallet] 包内 " + inPak + " · 松散 " + loose);
        } catch (Throwable t) {
            probe(c, "[wallet] 读取失败：" + t);
        }
    }

    /**
     * 把修补结果同时写一行进 probe.log。
     *
     * <p>logcat 不随诊断文件导出，而「水还是紫的」已经修过三轮，不能再靠猜
     * 每一步到底做了什么 —— 这一行会跟着诊断文件一起带回来。
     */
    private static void probe(Context c, String msg) {
        try {
            UiProbe.append(c, "[shaderfix] " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAsset(Context c, String path) {        InputStream in = null;
        try {
            in = c.getAssets().open(path);
            ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(1024, in.available()));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "[shaderfix] 读不到 assets/" + path, t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean same(File f, byte[] want) {
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[8192];
            int off = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (off + n > want.length) {
                    return false;
                }
                for (int i = 0; i < n; i++) {
                    if (buf[i] != want[off + i]) {
                        return false;
                    }
                }
                off += n;
            }
            return off == want.length;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void write(File f, byte[] data) throws Exception {
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
            out.flush();
        } finally {
            out.close();
        }
    }
}
