package com.gibox.tool

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.effect.couiButtonFeedback
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.rememberCouiTextStyle
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Footer
import com.itos.coui.layout.Group
import com.itos.coui.theme.CouiTheme

@Composable
internal fun ModuleActivation(state: AppState) {
    val scope = LspService.scope
    val active = state.moduleActive
    val colors = CouiTheme.colorScheme
    val framework = LspService.framework ?: when {
        scope != null -> "LSPosed 服务已连接"
        state.frameworkApi > 0 -> "LSPosed · 框架 API ${state.frameworkApi}"
        else -> "LSPosed 服务未连接"
    }
    val title = if (active) "模块已激活" else "模块未激活"
    val scopeSummary = when {
        scope == null -> "作用域暂未获取"
        scope.isEmpty() -> "0 个作用域"
        else -> {
            val clients = scope.filter { it in AppState.SUPPORTED_GAMES }.joinToString("、", transform = ::serverName)
            "${scope.size} 个作用域" + if (clients.isEmpty()) "" else " · $clients"
        }
    }
    val page = CouiPageDefaults.themeColors()
    val dark = CouiTheme.isDark
    val feedback = remember { MutableInteractionSource() }
    val caption = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(fontSize = 15.sp, color = colors.onSurface)
    Group(colors = page) {
        Box(Modifier.fillMaxWidth().heightIn(min = 144.dp)
            .couiButtonFeedback(dark, feedback, list = true)
            .clickable(feedback, null, role = Role.Button) {
                val details = buildList {
                    add("模块版本 ${state.appVersion} · $framework")
                    add("作用域 · " + (scope?.joinToString("、")?.ifEmpty { "未选择应用" } ?: "暂未获取"))
                    if (!active) add("在 LSPosed 中启用 GIBox，勾选所用的原神客户端，然后重启游戏。")
                }
                state.prompt = Prompt(title, details.joinToString("\n\n"))
            }) {
            CardStickerBackground(state.aboutCard, Modifier.matchParentSize())
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                BasicText(title, style = rememberCouiTextStyle(CouiTextKind.ItemTitle)
                    .copy(color = colors.onSurface, fontSize = 22.sp, fontWeight = FontWeight.SemiBold))
                BasicText("模块版本 ${state.appVersion}", style = caption)
                Spacer(Modifier.height(12.dp))
                BasicText(framework, style = caption)
                BasicText(scopeSummary, style = caption)
            }
        }
    }
}

@Composable
internal fun FeatureSearchScreen(state: AppState, open: (Feature) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    Page("搜索功能", state::back, topContent = {
        SearchControl(query, { query = it }, "搜索功能", initiallyExpanded = true, exit = state::back)
    }) { padding -> ColumnPage(padding) { FeatureResults(state, query, open) } }
}

@Composable
internal fun FeatureResults(state: AppState, query: String, open: (Feature) -> Unit) {
    val results = remember(query) {
        val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        if (terms.isEmpty()) emptyList() else features.filter { feature ->
            terms.all { (feature.title + " " + feature.words).contains(it, ignoreCase = true) }
        }
    }
    ClientRow(state)
    if (results.isEmpty()) Footer(text = if (query.isBlank()) "可搜索模组 辅助功能以及设置" else "没有找到相关功能")
    else Group {
        results.forEachIndexed { index, feature ->
            if (index > 0) Divider()
            ActionRow(feature.title, glyph = feature.icon, showNext = true) { open(feature) }
        }
    }
}

@Composable
private fun focusRow(title: String, target: String?): Modifier {
    if (title != target) return Modifier
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(requester) { withFrameNanos { }; requester.bringIntoView() }
    return Modifier.bringIntoViewRequester(requester)
}

@Composable
internal fun AccessibilityScreen(state: AppState, target: String?) {
    PreferencePage("辅助功能", state::back) {
        ClientRow(state, showIcon = false)
        val revision = state.revision
        val values = remember(state.game, revision) {
            listOf(state.hideUid(), state.synthesisButton(), state.cameraFade() == "disabled")
        }
        val fit = remember(state.game, revision) { state.loadingFit() }
        val inGameKb = remember(state.game, revision) { state.inGameKeyboard() }
        val overlayOn = VirtualKeyboardOverlayService.running
        Group {
            ToggleRow(
                "游戏内虚拟键盘（Xposed 免权限）",
                inGameKb,
                "在游戏窗口内显示可拖动的按键面板，无需悬浮窗权限",
                modifier = focusRow("游戏内虚拟键盘（Xposed 免权限）", target),
            ) { state.setInGameKeyboard(it) }
            Divider()
            ToggleRow(
                "独立进程悬浮键盘（支持 ROOT 授权）",
                overlayOn,
                "由 GIBox 显示，需悬浮窗权限。与游戏内虚拟键盘二选一",
                modifier = focusRow("独立进程悬浮键盘（支持 ROOT 授权）", target),
            ) { state.setFloatingKeyboard(it) }
            Divider()
            ToggleRow("隐藏用户UID", values[0], modifier = focusRow("隐藏用户UID", target), change = state::setHideUid)
            Divider()
            ToggleRow("随身合成台", values[1], "在游戏右上角显示合成台图标", modifier = focusRow("随身合成台", target), change = state::setSynthesisButton)
            Divider()
            ToggleRow("取消角色渐隐", values[2], modifier = focusRow("取消角色渐隐", target)) { state.setCameraFade(if (it) "disabled" else "original") }
            Divider()
            ChoiceRow("加载图片比例", fit, Control.LOADING_FITS.zip(Control.LOADING_FIT_LABELS),
                modifier = focusRow("加载图片比例", target), change = state::setLoadingFit)
        }
    }
}

@Composable
internal fun SettingsScreen(state: AppState, target: String?) {
    PreferencePage("设置", state::back) {
        ClientRow(state, showIcon = false)
        val revision = state.revision
        val textureResolution = remember(state.game, revision) { state.textureResolution() }
        val hashMode = remember(state.game, revision) { state.hashMode() }
        Group {
            ActionRow("打开 Mods 文件夹", showNext = true,
                modifier = focusRow("打开 Mods 文件夹", target)) { state.openFolder(state.modsRoot) }
            Divider()
            ActionRow("打开模型文件夹", showNext = true,
                modifier = focusRow("打开模型文件夹", target)) { state.openFolder(state.modelsRoot) }
            Divider()
            ActionRow("打开骨骼库文件夹", showNext = true,
                modifier = focusRow("打开骨骼库文件夹", target)) { state.openFolder(state.boneRoot) }
            Divider()
            ChoiceRow("MOD 贴图分辨率", textureResolution,
                listOf("auto" to "默认", "1024" to "1K", "2048" to "2K", "4096" to "4K"),
                "新导入或重新转换时生效。模型贴图和纯贴图的回退图默认上限 1K，高分辨率会增加内存和存储占用",
                modifier = focusRow("MOD 贴图分辨率", target), change = state::setTextureResolution)
            Divider()
            val budgets = listOf(0 to "自动（256–512 MiB）", 256 to "256 MiB", 512 to "512 MiB", 768 to "768 MiB",
                1024 to "1 GiB", 1536 to "1.5 GiB", 2048 to "2 GiB", 3072 to "3 GiB", 4096 to "4 GiB")
            val budget = remember(state.game, revision) { state.gpuBudgetMiB() }
            ChoiceRow("GPU 资源预算", budget.takeIf { n -> budgets.any { it.first == n } } ?: 0, budgets,
                "完全重启游戏后生效。按需分配，受设备本地堆大小限制。高档位可能导致卡顿或游戏被系统关闭。",
                enabled = state.busy == null, modifier = focusRow("GPU 资源预算", target), change = state::setGpuBudgetMiB)
            Divider()
            val quality = remember(state.game, revision) { state.astcQuality() }
            ChoiceRow("ASTC 贴图压缩", quality,
                listOf(GpuTextures.HIGH to "高质量", GpuTextures.BALANCED to "均衡（默认）",
                    GpuTextures.FAST to "极速", GpuTextures.OFF to "关闭"),
                when (quality) {
                    GpuTextures.HIGH -> "严格控制压缩误差，转换可能较慢"
                    GpuTextures.FAST -> "优先转换速度，细节和光照可能变化"
                    GpuTextures.OFF -> "不生成 ASTC，保留原有 BC 或 RGBA，显存占用可能增加"
                    else -> "允许轻微压缩误差，兼顾画质和转换速度"
                } + "。新导入或重新转换时生效",
                enabled = state.busy == null, modifier = focusRow("ASTC 贴图压缩", target), change = state::setAstcQuality)
            Divider()
            val disk = state.diskCacheMiB
            val idle = state.busy == null
            ChoiceRow("原生编译内存", state.nativeCompileMiB,
                listOf(512 to "512 MiB", 1024 to "1 GiB", 2048 to "2 GiB（默认）", 4096 to "4 GiB", 0 to "兼容模式"),
                "模型 DDS 贴图任务共用的预算，按需分配，内存紧张时减少并行。兼容模式使用旧路径。",
                enabled = idle, modifier = focusRow("原生编译内存", target), change = state::changeNativeCompileMiB)
            Divider()
            var usage by remember { mutableStateOf("正在读取用量…") }
            LaunchedEffect(disk, idle) { if (idle) usage = state.diskCacheInfo() }
            ChoiceRow("贴图磁盘缓存", disk,
                listOf(0 to "自动", 512 to "512 MiB", 1024 to "1 GiB", 2048 to "2 GiB",
                    4096 to "4 GiB", 8192 to "8 GiB", -1 to "停用"),
                "$usage。所有客户端共用，按需占用。自动模式根据可用空间调整，最多 8 GiB。停用保留已有缓存。",
                enabled = idle, modifier = focusRow("贴图磁盘缓存", target), change = state::changeDiskCacheMiB)
            Divider()
            ActionRow("清理转换缓存", "清理贴图缓存与智能编译记录，保留已安装的 MOD。",
                enabled = state.busy == null, modifier = focusRow("清理转换缓存", target), click = state::clearConversionCache)
            Divider()
            ChoiceRow("hash 模式", hashMode, listOf("off" to "关闭", "match" to "匹配", "collect" to "采集", "full" to "完整诊断"),
                when (hashMode) {
                    "match" -> "模型上传时计算 hash 匹配角色 NPC 和怪物部件"
                    "collect" -> "匹配并记录出现过的网格"
                    "full" -> "计算全部 hash 并记录诊断报告"
                    else -> "仅使用内置和本机已采集的 hash 表"
                } + "。重启游戏后生效", modifier = focusRow("hash 模式", target), change = state::setHashMode)
        }
        Group {
            ActionRow("关于界面设置", showNext = true, click = { state.open(Screen.AboutSettings) })
            Divider()
            ActionRow("调试", showNext = true, click = { state.open(Screen.Debug) })
            Divider()
            ActionRow("在游戏中打开 GIMI 指南", "运行游戏并启用 MOD 后使用", click = state::openGimiGuide)
        }
    }
}

private fun exportPublicZip(context: Context, pkg: String, createMod: Boolean): String {
    val shared = Control.shared(pkg)
    val probe = if (createMod) PublicValidation.probe(shared) else null
    val session = if (probe == null) PublicValidation.session(shared) else null
    val filename = if (probe != null) "GIBox-Public-Test.zip" else "GIBox-Public-" + session!!.name + ".zip"
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
        put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error("无法创建下载文件")
    try {
        val out = resolver.openOutputStream(uri) ?: error("无法写入下载目录")
        out.use { stream ->
            if (probe != null) {
                val template = context.assets.open("validation/public.ini").bufferedReader().use { it.readText() }
                probe.write(template, stream)
            } else {
                PublicValidation.export(session!!, stream)
            }
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        check(resolver.update(uri, values, null, null) == 1) { "无法完成导出" }
    } catch (failure: Throwable) {
        runCatching { resolver.delete(uri, null, null) }
        throw failure
    }
    val name = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: filename
    return if (probe == null) name else "$name\n验证范围为 " + probe.model
}

@Composable
private fun PublicValidationGroup(state: AppState, target: String?) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val game = state.game
    val revision = state.revision
    val active = remember(game, revision) { state.experiment("publicValidation") }
    val panel = remember(game, revision) { state.experiment("publicValidationPanel") }
    var exporting by remember { mutableStateOf(false) }
    var guide by rememberSaveable(game, target) { mutableStateOf(target == "实机验收步骤") }
    fun saveZip(createMod: Boolean) {
        if (!exporting) {
            exporting = true
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { exportPublicZip(context, game, createMod) }
                    Toast.makeText(context, "已保存到下载目录\n$file", Toast.LENGTH_LONG).show()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    Toast.makeText(context, failure.message ?: "导出失败", Toast.LENGTH_LONG).show()
                } finally {
                    exporting = false
                }
            }
        }
    }
    Group {
        ToggleRow("公共组件验证", active, "记录 Tracking、HealthBar 和 Offset。更改开关后请重启游戏",
            modifier = focusRow("公共组件验证", target)) { state.setExperiment("publicValidation", it) }
        Divider()
        ToggleRow("游戏内验证面板", active && panel, "只读显示，问号表示尚未验证", enabled = active,
            modifier = focusRow("游戏内验证面板", target)) { state.setExperiment("publicValidationPanel", it) }
        Divider()
        ActionRow("生成公共组件测试 MOD", "取第一个启用模型的原始绘制范围，保存到下载目录后可直接导入",
            enabled = !exporting, modifier = focusRow("生成公共组件测试 MOD", target)) { saveZip(true) }
        Divider()
        ActionRow("导出公共组件验证包", if (exporting) "正在导出…" else "将最近一次状态、着色器和资源绑定记录保存到下载目录",
            enabled = !exporting, modifier = focusRow("导出公共组件验证包", target)) {
            saveZip(false)
        }
        Divider()
        ActionRow("实机验收步骤", if (guide) "收起步骤" else "展开查看如何一次验证三个公共组件",
            modifier = focusRow("实机验收步骤", target)) { guide = !guide }
        if (guide) {
            Divider()
            ActionRow("1  准备", "选择游戏版本，启用目标模型。生成并导入测试 MOD，和目标模型一起开启。打开验证及面板后重启游戏。问号表示证据不足。")
            Divider()
            ActionRow("2  动作与天气", "从陆地进入水面，潜水后上岸，等潮湿消退。再攀爬、滑翔、落地、开关菜单并传送。遇到雨天时观察雨停前后，无需等雨。")
            Divider()
            ActionRow("3  血量", "选 0，切到生成测试包时绑定的角色和衣装。HPActive 为 1 表示已请求血量，0 表示未请求。unmapped 表示尚未验证血条绘制。依次测试满血、受伤、治疗和切人。")
            Divider()
            ActionRow("4  位置", "在测试 MOD 里选数字，或用 Alt+F8 轮换。0 原位，1 和 2 上下移 0.1，3 和 4 上下移 0.5，5 测面部联动。转动镜头、跑跳和攻击，检查武器、描边、阴影、反射、发光和拖影。")
            Divider()
            ActionRow("5  恢复并导出", "选 6 恢复位置，选 7 停止本包的血量请求。禁用测试 MOD 并切人确认恢复。等两秒，导出一次验证包。关闭两个验证开关后重启游戏。")
        }
    }
}

@Composable
internal fun DebugScreen(state: AppState, target: String?) {
    PreferencePage("调试", state::back) {
        ClientRow(state, showIcon = false)
        val revision = state.revision
        val skip3dm = remember(state.game, revision) { state.experiment("skip3dmConversion") }
        val keySteps = remember(state.game, revision) { state.experiment("keySteps") }
        val upstreamRender = remember(state.game, revision) { state.experiment("upstreamRenderLogic") }
        Group {
            ToggleRow("使用作者原版渲染逻辑", upstreamRender, "关闭大世界 LOD1 兼容与大世界打包 IB 扫描，用于对比作者原版 LOD 表现（即时生效，无需重启）",
                modifier = focusRow("使用作者原版渲染逻辑", target)) { state.setExperiment("upstreamRenderLogic", it) }
            Divider()
            ToggleRow("不使用 3DMigoto 转换", skip3dm, "开启后使用内置转换器。应用到已有 MOD 需重新转换",
                modifier = focusRow("不使用 3DMigoto 转换", target)) { state.setExperiment("skip3dmConversion", it) }
            Divider()
            ToggleRow("逐个切换按钮", keySteps, "按键切换里显示上一个、下一个",
                modifier = focusRow("逐个切换按钮", target)) { state.setExperiment("keySteps", it) }
            Divider()
            ActionRow("一键重新转换", "所有 MOD 按各自角色重新转换",
                modifier = focusRow("一键重新转换", target), click = state::reconvertAll)
            Divider()
            ActionRow("导出当前角色骨骼", "供手动转换使用",
                modifier = focusRow("导出当前角色骨骼", target), click = state::exportBones)
            Divider()
            ActionRow("手动转换（旧流程）", "指定骨骼、角色 ID 和部件映射", showNext = true) { state.open(Screen.Manual) }
        }
        PublicValidationGroup(state, target)
    }
}

@Composable
internal fun AboutScreen(state: AppState) {
    PreferencePage("关于 GIBox", state::back) {
        AboutWordmark(state.aboutCard)
        Group {
            ActionRow("开发者", "Yuanqi314")
            Divider()
            ActionRow("开源许可证", "GNU General Public License v3.0")
        }
        Group {
            ActionRow("查看源代码", click = state::viewSource)
            Divider()
            ActionRow("加入 Telegram 频道", click = state::joinTelegramChannel)
        }
    }
}
