# 第三方依赖

这些是通用开源依赖，来自官方源码或构建仓库。

包含 3DMigoto 衍生代码以后，GIBox 组合版本按 GPLv3 发布（见 `LICENSE`、`COPYING`）；发布时需随附完整对应源码和构建脚本，并保留第三方内容各自的许可和来源声明。

| 依赖 | 来源与固定版本 | 用途 / 交付形式 |
|---|---|---|
| 3DMigoto（XXMI 分支） | https://github.com/SpectrumQT/XXMI-Libs-Package · commit `a7847eae82aaac32175c9a7d199673d5c9323bcd`（原项目 https://github.com/bo3b/3Dmigoto） | INI 命令列表逻辑核心 `app/src/main/cpp/migoto/`：按上游语义移植的衍生代码，不含上游原文件。GPLv3。来源、对应的上游函数、文件哈希、修改记录、上游 `COPYING.txt` 和 `AUTHORS.txt` 在 `third_party/3dmigoto/`。 |
| GI-Model-Importer-Assets（PC hash 数据库） | https://github.com/SilentNightSound/GI-Model-Importer-Assets · commit `2039d16d4b64696098ba53cd69888ce967397be9`（2026-08-03）· `PlayerCharacterData/*/hash.json` | `app/src/main/assets/pc-hashes.json`：每个角色各部件在 PC 上的索引缓冲 hash、各段起点（match_first_index）和贴图 hash，由 `tools/make_pc_hashes.py` 从上游文件压缩而来（只删字段、不改数值），用于在安卓上认出纯贴图 MOD 写的是哪个部件、哪张贴图。GPLv3。 |
| 7.2 Fix All Character Mods!（GameBanana） | https://gamebanana.com/tools/16433 · `GIFixVersion72.py`（SilentNightSound / Gustav0 / LeoTorreZ 等） | `app/src/main/assets/hash-history.json`：从修复脚本提取的角色 MOD 旧→新 hash 映射链表（4.1→4.3→4.4-4.7→5.4→7.2），经 GIMI Assets 历史快照核验并解析为幂等的终态映射，由 `tools/make_hash_history.py` 生成；只保留可玩角色的 8 位 hash 事实映射，不含脚本代码，也不含敌人/NPC/武器项。用于导入和批量更新旧版角色 MOD 的 INI hash。 |
| 7.2 新角色补充 hash | 本机 Android 7.2 采集 `app/src/main/assets/device-hashes.json`（`as uploaded, desc DEFAULT, Bind=IB|SRV|UAV` 变体与 PC IB hash 一致）；Odette / Vesna / Vodyanitsa 的顶点流 hash 来自其 7.2 修复后的 MOD INI | `tools/pc-hashes-supplement.json` 由 `tools/make_pc_hashes.py` 合并进 `pc-hashes.json`，补齐 GIMI Assets 6.7 快照尚未包含的 13 个角色（Odette、Vesna、Vodyanitsa、Lanyan、Mitya、Valeriy、Danica、Alyosha、Anastasya、LittleIdolBoy/Girl、Aether/LumineShadow）；不覆盖 GIMI Assets 已提供的角色，贴图 hash 未知的保持为空。 |
| GIMI 默认公共组件 | [GIMI-Package](https://github.com/SilentNightSound/GIMI-Package/tree/5c5328968d189726660337d1a00cbef895bd8120/GIMI/Core/GIMI) · `5c5328968d189726660337d1a00cbef895bd8120` | APK 随附 `main.ini`、`API.ini` 及其启用的库、Shader、字体图集和文字资源。构建时校验原始文件 SHA-256，生成适用的 VS/PS SPIR-V 与内联 Buffer。组件清单记录仅打包源码的着色器阶段。GIMIv8、ORFix 0.9.21 与 ORFixAPI 沿用 GIMI 快照的 GPLv3，TexFx 1.0661 保留 SinsOfSeven 等作者的 CC BY-SA 4.0，原始文件及许可见 `third_party/gimi-libraries/`。 |
| YuanShenResources（游戏数据表） | https://gitlab.com/GuraFoundation/YuanShenResources · commit `f11cf545a7eee32a29999f960ebfba305f896ed3`（CNCBWin7.2.50，2026-11-04）· `ExcelBinOutput/AvatarCostumeExcelConfigData.json`、`TextMap/TextMap_MediumCHS.json`、`TextMap/TextMap_MediumEN.json` | `app/src/main/assets/outfits.json`：GIBox 自己的外观对照表，每个有皮肤的角色的原皮和各皮肤（皮肤 ID、游戏模型名、中英文名），由 `tools/make_outfits.py` 生成；只取编号和名称这类事实数据。与 PC 角色名的对应由 GIBox 核对：手机采集的 hash 表能定的按它，其余在脚本里逐条写明（JeanCN、XingqiuBamboo 的 PC 索引缓冲 hash 与原皮相同，不能按 hash 认）。 |
| Dobby | https://github.com/jmpews/Dobby · commit `0932d69c320e786672361ab53825ba8f4245e9d3` | Tick instrumentation；CMake 下载完整源码并编译静态链接。Apache-2.0，许可证 `third_party/Dobby-LICENSE`。官方头文件另存 `third_party/dobby-api/dobby.h` 供宿主语法检查。该版本使用内建 ARM64 assembler，避免原固定版本的 Mach-O 汇编与 Linux 平台接口编译错误。 |
| bcdec | https://github.com/iOrange/bcdec · commit `80859ed3b7afb1c527a2a99d70c61457bea72d0c` · v0.985 | BC 压缩块解码；完整单头文件包含在 `third_party/bcdec/bcdec.h`，许可证在文件末尾（MIT / Unlicense 可选）。DDS 容器和 JNI 是本工程编写。 |
| Arm ASTC Encoder | https://github.com/ARM-software/astc-encoder · commit `27270637eb14e997baaa94a82a8839bae6f8f914` · v5.5.0 | 导入阶段的 ASTC LDR 编码。CMake 获取源码并静态链接 NEON 库。Apache-2.0，许可证见 `third_party/astcenc-LICENSE`。 |
| Xposed API | `de.robv.android.xposed:api:82` · https://api.xposed.info/ | 仅 compileOnly；正式运行由 LSPosed 提供。 |
| libxposed API / Service | `io.github.libxposed:api:102.0.0`（compileOnly）、`io.github.libxposed:service:102.0.0` · https://github.com/libxposed | 新接口入口 `ModernEntry`（`META-INF/xposed`）和 App 里读取 LSPosed 作用域的服务。Apache-2.0。由 Gradle 下载。 |
| Jetpack Compose / Activity | `androidx.activity:activity-compose:1.13.0` 及 COUI-Kit 的 Compose 依赖（Google Maven） | Compose 页面宿主与基础布局。Apache-2.0。由 Gradle 下载。 |
| COUI-Kit | https://github.com/ItosEO/COUI-Kit · `io.github.itoseo:coui:0.0.1-alpha11`、`io.github.itoseo:coui-icons:0.0.1-alpha11`（Maven Central） | App 控件及图标库。库自己的代码为 MPL-2.0，所含第三方内容见[上游 NOTICE](https://github.com/ItosEO/COUI-Kit/blob/main/NOTICE)。由 Gradle 下载。 |
| suqi8/coui | https://github.com/suqi8/coui · commit `e4e915ca67ea0f2689c746822dcc5fda1f84e817` | 运行日志使用 `Refresh`、`Delete`、`Share` 的 Regular 矢量路径，转换为 Android drawable。底栏「关于」使用 df5883f 分支快照中的 Regular.Info。Apache-2.0，许可证见 `third_party/suqi8-coui-LICENSE`。 |
| Kotlin | Kotlin 2.4.20 与 Compose 编译器插件 | App 界面用 Kotlin 写；转换器、导入、游戏端仍是 Java / C++。 |
| Android SDK / NDK / Gradle / AGP | 工程与 README 中的指定版本 | 标准构建工具与系统 API，不包含在源码 ZIP 中。 |
