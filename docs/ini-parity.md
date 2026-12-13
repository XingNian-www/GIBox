# INI 解析差分验证

在 GIBox 工程根目录执行。需要 Python 3.9+、JDK 17/21、g++（C++17），无需 Android SDK、游戏、ROOT 或联网运行 MOD。

## 独立运行

```sh
python3 tools/ini_parity.py --build
```

默认用固定种子 `0xa7847eae` 生成 2,000 组输入，另跑边界用例和 `tests/fixtures` 下的 INI。比较 Java `MigotoIni` 严格模式和 C++ `migoto::IniSet` 的段顺序、命名空间、来源、行号、原文、键值及诊断。`tools/test_host.py` 已自动编译和调用同一套测试；单独运行时建议始终加 `--build`，避免复用旧二进制。

## 和 XXMI 的原始解析函数比较

上游来源与许可见 [3DMigoto 记录](../third_party/3dmigoto/README.md)。首次下载一次，之后可以离线运行。工具会核对整份源码 SHA-256，不接受其他版本或被编辑过的文件。

```sh
mkdir -p build/ini-reference
curl -fL --retry 3 -o build/ini-reference/IniHandler.full.cpp \
  https://raw.githubusercontent.com/SpectrumQT/XXMI-Libs-Package/a7847eae82aaac32175c9a7d199673d5c9323bcd/DirectX11/IniHandler.cpp
export GIBOX_XXMI_INI="$PWD/build/ini-reference/IniHandler.full.cpp"
# 可选：指定单个 INI、ZIP 或包含两者的目录
export GIBOX_INI_CORPUS='/path/to/Mods'
python3 tools/ini_parity.py --build
```

只有输出含 `vs XXMI a7847eae` 才说明进行了三方验证。参考程序从固定提交抽取段类型表、命名空间规则、`ParseIniStream` 及其段头、前导区、键值解析函数。仅适配编译器、日志、文本输入与数据容器，向各方传入相同的解码文本；参考端不比本地化警告、行号或段遍历顺序。按段名比较有效路径、命名空间和有序行向量（含原文、逐行命名空间、键和值），不测试上游键查找表或实际图形执行。

外部语料逐个 INI 处理，包括 DISABLED 样例，不解压其他资源，不模拟整包启用顺序；单文件上限 4 MiB。目录为空、文件读取失败、编译失败或比对失败均返回非零退出码。发现差异时会打印首个差异字段及用例编号，并在对应构建目录保存 `ini-failure.jsonl`，其中包含原始文本，分享前注意隐私。可将该文件重定向到对应的 `ini_dump`、`ini_ref` 或 `java -cp .../classes com.gibox.tool.IniDump` 重放。

## 范围与例外

- 文件前导区的 condition 统一按通过处理，不测试条件求值、按键执行、资源存在性或渲染结果。
- 转换器单独保留旧 MOD 的 Resource 条件分支扩展，触发时写入兼容提示。严格模式不启用；转换结果由 `ConverterTest` 单独检查。
- 更新上游时需审核提交和函数范围，再同步散列、提取行号、编译适配及测试。不要只改散列跳过审核。
