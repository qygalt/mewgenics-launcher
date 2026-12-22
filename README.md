# Mewgenics 安卓移植版（源码）

Mewgenics PC 版的 Android arm64 移植：把 Steam 版 `Mewgenics.exe`（x86-64）静态重编译成 C，
再用 Android NDK 编译为 `libmain.so`，配合自带的 Win64 运行时、SDL3 与 OpenGL ES 在手机上运行
（不用 Wine / Box64 / 模拟器）。

本仓库基于上游 [zwaetschge](https://github.com/) 的 MIT 许可工程 `mewgenics-android`，
并加入了我们后续的适配与增强：中文启动器与触控界面、调试控制台、成就系统、模组管理、
数据包导入、内存/对象池修复、性能优化等（详见 `src/port/RECOMP_STATUS.md` 与 `src/CHANGELOG.md`）。

> **本仓库不包含任何游戏本体与游戏资源**，需要你自行合法拥有游戏。

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `src/runtime/` | Win64 运行时：loader/dispatch、堆与锁、文件、GL/GLES 桥、SDL3 桥、Steam 模拟、控制台桥、成就清理 |
| `src/android/` | Android 工程：`app/` 下的 Java 启动器 / 控制台 / 成就 / 模组面板 / 触控，`native/` 下的入口与预加载库 |
| `src/tools/`、`src/host/`、`src/config/`、`src/docker/`、`src/port/` | 上游的 lift 工具、host 运行器、构建配置与状态记录 |
| `build_so_win.sh` | Windows(MinGW bash) 下用 NDK 构建 `libmain.so` / `libSDL3.so` / `libmewpre.so` |
| `make_apk.sh` | 不依赖 Gradle 的手工打包脚本（`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`） |
| `patch_*.py` | 对 lift 生成的 C 代码打的幂等补丁（钱包上限、名单遍历 UAF、对象池分配器、UTF-8 等） |
| `assemble_apk.py`、`get_deps.sh`、`fix_*.py` 等 | 打包组装、第三方源码获取、辅助修复脚本 |
| `modtool/` | 模组/成就数据处理脚本（`gen_ach_names.py` 等，数据文件不在仓库内） |

## 需要自备（不入库）

- 正版游戏文件：`src/ref/Mewgenics.exe`（本分支改动针对 Steam 版 **1.2.21765**；上游原始版本为 1.1.21239）、
  `resources.gpak`
- `src/gen/`：由 `src/tools/regen.sh`（或 `src/tools/build.sh`）从 `Mewgenics.exe` 生成的 C 代码（约 780 MB）
- `src/android/app/src/main/jniLibs/arm64-v8a/`：构建出的 `libmain.so`、`libSDL3.so`、`libmewpre.so`
- 游戏资源与模组：`src/android/app/src/main/assets/mods/`、`fixshader/`、`ach/`、
  `mew_logo.png`、`paw.png`、`side_l.png`、`side_r.png`
  （缺失时启动器会自动降级：logo 回退为文字标题，装饰条/猫爪不显示）
- `local.env`：本地工具链路径与签名 keystore 信息（模板见 `local.env.example`）

## 构建（Windows）

1. 安装 NDK r27c、CMake、Ninja、JDK 17、`android.jar`、`aapt2`/`d8`/`zipalign`/`apksigner`。
2. 复制 `local.env.example` 为 `local.env`，填入工具链路径与签名 keystore 路径/密码。
3. 把游戏 exe 放到 `src/ref/Mewgenics.exe`，先生成 `src/gen/`（见 `src/README.md` 与 `src/tools/`）。
4. 构建 native 库并打包：

```sh
sh build_so_win.sh
VERCODE=1 VERNAME=0.0.1 sh make_apk.sh
```

上游的 Docker 构建流程见 `src/README.md`。

## 声明

- 上游工程（`src/` 中的原始工具与运行时）版权归 zwaetschge 所有，MIT 许可，见 `LICENSE`。
- Mewgenics 及相关名称、素材、商标归 Glaiel Games / Edmund McMillen / Tyler Glaiel 所有，本项目与其无关。
- 本仓库仅包含工具、运行时与适配代码，**不包含游戏本体、游戏资源或由游戏生成的重编译代码**；
  使用前请确保你已合法拥有游戏本体，仅供学习与交流使用。
