# GIBox

![license](https://img.shields.io/badge/license-GPL--3.0-blue)
![android](https://img.shields.io/badge/Android-12%2B-3DDC84)
![abi](https://img.shields.io/badge/ABI-arm64--v8a-informational)
![lsposed](https://img.shields.io/badge/LSPosed-module-orange)

---

GIBox 是一个原神的 xposed 模块

### 使用方法

打开LSPosed管理器(api102+)→模块→启用此模块并勾选原神即可使用

### 进展&未来计划

<details>
<summary>查看已支持的特性</summary>
 
- 支持 Vulkan VB替换
- 支持 Vulkan IB替换
- 支持资源描述及尺寸匹配
- 支持 match_first_index 匹配
- 支持 R16 / R32 索引格式
- 支持动态几何及绘制范围切换
- 支持 TextureOverride
- 支持 ShaderOverride
- 部分支持 ShaderRegex
- 部分支持 CustomShader
- 支持 CommandList
- 支持 Present 帧逻辑
- 支持 Constants 及全局变量
- 支持 persist 持久化变量
- 支持 namespace 命名空间
- 支持跨 MOD 资源引用及命令调用
- 支持 Key、Cycle、Toggle、Hold
- 支持 Preset 预设及过渡恢复
- 支持 Pool 资源池、别名及范围访问
- 支持 draw / drawindexed 绘制
- 支持间接绘制及原生批量绘制重放
- 支持 from_caller（已覆盖的调用类型）
- 支持 skip 原始绘制
- 支持 IniParams 着色器参数
- 支持 HLSL Include 公共着色器引用
- 支持 GIMI 公共库
- 部分支持 ORFix
- 部分支持 TexFx
- 支持自发光及辉光效果
- 支持自定义描边颜色
- 支持 TexFx 双层透明合成
- 支持 NuraThings 交互菜单
- 支持贴图预热及 GPU 资源缓存
- 支持实时蒙皮结果复用

</details>

- [x] 随身合成台(不支持传参)
- [x] 关闭角色渐隐

## 鸣谢

- [XXMI-Launcher](https://github.com/SpectrumQT/XXMI-Launcher)
- [GI-Model-Importer（GIMI）](https://github.com/SilentNightSound/GI-Model-Importer)
- [3DMigoto](https://github.com/bo3b/3Dmigoto)
- [Dobby](https://github.com/jmpews/Dobby)、[bcdec](https://github.com/iOrange/bcdec)、[COUI-Kit](https://github.com/ItosEO/COUI-Kit)、[LSPosed](https://github.com/LSPosed/LSPosed)
