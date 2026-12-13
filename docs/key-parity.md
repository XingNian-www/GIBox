# Key 与嵌套 CommandList 验证

在 GIBox 根目录运行 `python3 tools/test_host.py` 默认校验键盘与 C++ 的逐步状态，另用预期轨迹校验嵌套调用。完整上游对照使用固定提交的两个源码文件：

```sh
mkdir -p build/ini-reference
base=https://raw.githubusercontent.com/SpectrumQT/XXMI-Libs-Package/a7847eae82aaac32175c9a7d199673d5c9323bcd/DirectX11
for f in Override.cpp CommandList.cpp; do
  curl -fL "$base/$f" -o "build/ini-reference/$f" || exit 1
done
export GIBOX_XXMI_OVERRIDE=build/ini-reference/Override.cpp
export GIBOX_XXMI_COMMAND=build/ini-reference/CommandList.cpp
python3 tools/test_host.py
```

在 Java 测试已编译且 Java 未变化的情况下可单独运行 `python3 tools/key_parity.py`。工具校验 SHA-256，临时抽取代码到 build/host，不会把参考端打进 APK。

- 192 步：`smart` 与 `wrap` 的四种组合、三个初值、两条八步正反向序列。Java 经过按键缓存写入、读取及触发；C++ 使用 INI 加载和逐帧事件。上游用 `KeyOverrideCycleParam::next`、`UpdateCurrent`、`DownEvent`、`BackEvent`；主机适配器只模拟两个整数变量的匹配和 0/1 条件激活。逐步比对游标及两个变量，而不只检查最后一帧。
- 6 步：Java 与 GIBox C++ 比对 hold/toggle 交叠保存、条件变化后释放和非默认值恢复。未调用上游完整的 OverrideSave。虚拟键盘仍用两次点按表示 hold 的按下和松开。
- 36 组：Key 触发 2、3、8、16、32、64 层调用，分别包含普通 run、pre run 或 post run，再分别测试最深一层有无 pre abort。C++ 执行真实 INI，参考端用手工建立的对应命令树，实际运行上游 `_RunCommandList` 和 `RunExplicitCommandList::run`；标记命令记录顺序。拒绝任何顺序偏差。该测试不代表 Java 静态转换器也能处理 64 层调用。
- 单独的 C++ 回归检查 cycle 单个 condition 在后续档位仍然生效，以及上游 Override.cpp 解析时复用命令列表、按值保存每档前缀的行为。主机测试不包含完整 DirectX、物理键盘输入、delay/release_delay 或游戏画面。

键盘缓存版本为 4；旧缓存需要原始 INI 才能恢复以前未保存的选项，必要时重新转换。Java 预设最多 64 档；原生含 run 的 cycle 超过 256 档会报告限制并跳过，以限制累计命令列表的内存用量。
