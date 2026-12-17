# Mewgenics 安卓启动器（外壳）源码

Mewgenics 安卓版的启动器 / 外壳界面源码，纯 Java 实现，界面全部用代码构建（不依赖 layout xml）。
配合游戏数据目录使用，**本仓库只包含启动器外壳代码，不含游戏本体、游戏资源与 native 运行时**。

## 包含内容

| 文件 | 作用 |
| --- | --- |
| `Launcher.java` | 主界面：数据状态检测、开始游戏 / 导入数据、分辨率与显示设置、存档 / 诊断入口 |
| `MewActivity.java` | 游戏进程 Activity（`:game` 独立进程），加载 native 库并启动游戏 |
| `TouchController.java` | 触控按键映射、虚拟按键、侧边装饰条、猫爪提示 |
| `ModPanel.java` | 模组管理面板 |
| `Mods.java` | 模组清单解析、`.merge/.append` 合并、烘焙变体选取、松散文件写入 |
| `SaveManager.java` | 存档导入 / 导出 / 备份 |
| `GameImporter.java` | 选择并导入游戏数据目录 |
| `ShaderFix.java` | 着色器文件校验与修复 |
| `UiProbe.java` | 界面 / 触控诊断辅助 |

另含 `AndroidManifest.xml` 与 `res/mipmap-*/ic_launcher.png`（**占位图标**，可自行替换）。

## 不包含内容（需自备）

- 游戏本体与 `resources.gpak` 等游戏资源（请自备正版游戏）
- native 库 `libmain.so` / `libSDL3.so` / `libmewpre.so`（放在 `app/src/main/jniLibs/arm64-v8a/`）
- `assets/mods/`（模组清单 `manifest.json`、模组数据与烘焙变体）
- `assets/fixshader/`（着色器修复文件）
- 图片素材：`assets/mew_logo.png`、`paw.png`、`side_l.png`、`side_r.png`
  （缺失时启动器会自动降级：logo 回退为文字标题，装饰条 / 猫爪不显示）

## 构建

工程本身是手工打包流程（`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`），
不是 Gradle 工程；也可以自行建一个 Gradle 工程，把 `app/src/main` 当作 `src/main` 使用。

要点：

- 包名：`ch.plum.mewgenics`
- `minSdk 29` / `targetSdk 35`
- `allowNativeHeapPointerTagging="false"` 与 `largeHeap="true"` 必须保留
- `MewActivity` 使用 `android:process=":game"` 独立进程
- Java 源码以 UTF-8 编译

## 声明

- 本仓库仅包含启动器外壳的 Java 源码，**不包含任何游戏本体、游戏资源、反编译或重编译的游戏代码**。
- Mewgenics 及相关名称、素材、商标归其原作者所有。
- 使用本代码需要你已合法拥有游戏本体；仅供学习与交流使用。
