# 表达式与命令分支差分测试

本测试与 [INI 结构测试](ini-parity.md) 独立。前者检查表达式求值、条件分支和绘制参数，后者检查如何从文本读取段与键。环境为 Linux、Python 3.9+、JDK 17/21 和 g++（C++17）。

## 运行

在 GIBox 工程根目录运行 `python3 tools/test_host.py` 会自动进行 Java 与原生核心对比。要加入上游参考端，先准备与 [来源记录](../third_party/3dmigoto/README.md) 一致的文件：

```sh
mkdir -p build/ini-reference
curl -fL --retry 3 -o build/ini-reference/CommandList.cpp \
  https://raw.githubusercontent.com/SpectrumQT/XXMI-Libs-Package/a7847eae82aaac32175c9a7d199673d5c9323bcd/DirectX11/CommandList.cpp
export GIBOX_XXMI_COMMAND="$PWD/build/ini-reference/CommandList.cpp"
python3 tools/test_host.py
```

全量编译过后，若未修改 Java 文件，可用 `python3 tools/expr_parity.py` 单独重跑。若还要与上游比较 INI，按 INI 测试说明同时设置 `GIBOX_XXMI_INI`。两项参考端开关彼此独立，仅在提供源码时启用；不在 APK 内运行，不自动下载或执行 MOD。

## 对比内容

1. Python 生成可复现的中缀表达式和独立的后缀求值顺序。包括 46 组针对性样例与 1,500 对随机算式和条件，种子为 `0xa7847eae`。
2. Java 调用转换器的 `Expr`、`Ini.active`、按键条件与整数绘制参数转换。键盘判断必须与同一输入下转换器的真假值相等。
3. GIBox C++ 解析实际 INI 并运行一帧：`Present` 赋值、`run` 调用、`if/else` 的 pre/post 两个阶段各写一次变量，模拟一次 TextureOverride 绘制，读取 drawindexed 第三个参数。没有运行图形 API。
4. 可选参考端校验完整文件 SHA-256，提取上游 47 个非随机运算符的计算式、`IfCommand::run`、`VariableAssignment::run`、`DrawCommand::eval_args`。Linux 适配器代替命令容器、日志和设备上下文，使用后缀序列指定运算顺序。它不运行 XXMI 自己的词法分析、语法树转换或完整指令调度，也不证明任意 MOD 与 PC 渲染一致。

## 判定

- GIBox C++ 与上游计算结果按 float32 原始位比对。三方分支写入、可表示的绘制参数必须一致。非有限或超出有符号 32 位整数范围的值不执行绘制参数转换。
- Java 的 `Math.pow` 经过 double 中间值，C++ 的 `pow(float,float)` 在主机上可能落到相邻的 float。默认仅允许最后一个操作为幂、结果为正有限非零值、差异恰好 1 ULP 且分支和绘制参数都一致的情况。报告明确列出例外。`GIBOX_EXPR_STRICT=1 python3 tools/expr_parity.py` 要求逐位相等；当前主机的 `76.25 ** 3` 和 `69.25 ** 3` 会触发此严格检查。不要把该容差套用到 `===` 或条件结果。
- 不覆盖 `random()`、真实帧时钟、设备状态、资源查找、所有键盘环境或所有语法错误。Java 键盘缺少变量时沿用回退策略，不作为上游等价性保证。
