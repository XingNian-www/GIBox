package com.gibox.tool

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Footer
import com.itos.coui.layout.Group
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private data class ModDetails(
    val manifest: ModelManifest?,
    val variants: Variants?,
    val keySet: KeyBinds.KeySet?,
    val schemes: List<Pair<String, String>>,
    val scheme: String,
    val record: File?,
)

@Composable
internal fun DetailScreen(state: AppState, name: String, active: Boolean) {
    val mod = state.mod(name)
    val revision = state.revision
    val pkg = state.game
    val model = mod?.model
    val source = mod?.source
    val details by produceState<ModDetails?>(null, mod, pkg) {
        value = withContext(Dispatchers.IO) {
            val manifest = model?.let { runCatching { ModelManifest.readForControls(it) }.getOrNull() }
            val variants = manifest?.let(Variants::fromManifest)
            val keySet = if (manifest?.keys.isNullOrEmpty() && (model != null || source != null)) runCatching { KeyBinds.load(model, source) }.getOrNull() else null
            val schemes = state.schemes(source)
            ModDetails(
                manifest = manifest,
                variants = variants,
                keySet = keySet,
                schemes = schemes.map { it to schemeLabel(it, schemes) },
                scheme = state.scheme(source),
                record = model?.let { File(it, "conversion.log") }?.takeIf { it.isFile },
            )
        }
    }
    val modelDetails = details
    val manifest = modelDetails?.manifest
    val keys = manifest?.keys.orEmpty()
    val modEnabled = mod?.converted == true && state.selected(name)
    val steps = remember(revision) { state.experiment("keySteps") }
    val showKeyPanel = modEnabled && keys.isNotEmpty()
    if (active && modEnabled && (showKeyPanel || modelDetails?.variants != null)) LaunchedEffect(pkg, name) {
        while (isActive) {
            state.acceptStatus(pkg, withContext(Dispatchers.IO) { Control.status(pkg) })
            delay(500)
        }
    }

    PreferencePage(state.label(name), state::back) {
        if (mod == null) {
            Footer(text = if (state.libraryReady) "这个 MOD 已不存在" else "正在读取模组…")
            return@PreferencePage
        }
        Group(title = "状态") {
            ToggleRow("启用", modEnabled,
                if (mod.converted) state.targetLabels(mod).joinToString("、").ifBlank { who(mod) } else "尚未转换",
                enabled = mod.converted) { state.setSelected(mod, it) }
        }
        Group(title = "名称") {
            ActionRow("重命名", state.label(mod.name), Glyph.Edit, showNext = true) { state.renaming = mod.name }
        }
        if (source != null) {
            Group(title = "分类") {
                ActionRow("编辑分类", state.targetLabels(mod).joinToString("、").ifBlank { "未分类" },
                    showNext = true) { state.chooseCharacter(mod) }
                Divider()
                ActionRow("重新识别") { state.identifyAgain(mod) }
                if (mod.targets.manual != null) {
                    Divider()
                    ActionRow("恢复自动分类") { state.clearManualCategory(mod) }
                }
                val candidates = mod.targets.candidates.mapNotNull { t ->
                    if (t.id in 10000000..10001999) {
                        listOf(Characters.nameOf(t.id), Outfits.current().label(t.outfit))
                            .filter(String::isNotEmpty).joinToString(" · ")
                    } else t.kind.takeIf(String::isNotEmpty)
                }.distinct()
                if (candidates.isNotEmpty()) Footer(text = "候选目标 ${candidates.joinToString("、")}")
                Divider()
                ActionRow(if (mod.converted) "重新转换" else "转换", "mod修改后需重新转换") { state.reconvert(mod) }
            }
            if (modelDetails != null && modelDetails.schemes.size > 1) Group(title = "INI 方案") {
                ChoiceRow("转换方案", modelDetails.scheme, modelDetails.schemes,
                    if (mod.converted) "换一套会重新转换" else "指定后可手动转换") { state.chooseScheme(mod, it) }
            }
        }
        if (model != null && remember(model, revision) { File(model, "menu2d/menu.json").isFile }) {
            Group(title = "2D 菜单") {
                ActionRow("打开 2D 菜单", "显示 MOD 原有的菜单或按键说明", Glyph.Grid, showNext = true) {
                    state.openMenu2d(name)
                }
            }
        }
        val variants = modelDetails?.variants
        val choices = if (variants != null) state.variantChoices(variants, name) else emptyMap()
        val keySet = modelDetails?.keySet
        if (!showKeyPanel && mod.converted && keySet != null && keySet.hasKeyboardKeys()) {
            VirtualKeyboardPanel(state, mod, keySet, variants, choices)
        }
        if (variants != null && manifest?.driven != true) {
            val keyVariables = if (showKeyPanel) {
                keys.filter { it.file == manifest?.mainKeyFile }.flatMap { key -> key.presets.flatMap { it.values.keys } }.toSet()
            } else emptySet()
            val names = variants.values.keys.filterNot { variants.hidden(it) || it in keyVariables }
            val showReplacing = variants.hasSwitch() && manifest?.replaceVars.orEmpty().none { it in keyVariables }
            if (names.isNotEmpty() || showReplacing) Group(title = "款式") {
                if (showReplacing) {
                    ToggleRow("显示替换", variants.replacing(choices)) {
                        state.setReplacing(mod, variants, it)
                    }
                }
                names.forEachIndexed { i, variable ->
                    if (i != 0 || showReplacing) Divider()
                    val values = variants.values[variable].orEmpty()
                    val selectedValue = (state.pendingVariant(name, variable) ?: choices[variable])
                        ?.takeIf { it in values } ?: values.firstOrNull() ?: return@forEachIndexed
                    if (Characters.isLoading(mod.id) && variable == "\$skip_ui") {
                        ChoiceRow("隐藏加载提示", selectedValue, values.map { it to if (it == 1) "开" else "关" }) {
                            state.setVariable(mod, variable, it)
                        }
                    } else {
                        NumberedChips(variable.removePrefix("$"), values, selectedValue) {
                            state.setVariable(mod, variable, it)
                        }
                    }
                }
            }
        }
        if (showKeyPanel && manifest != null) KeyPanel(state, mod, manifest, steps)
        Group(title = "其他") {
            val record = modelDetails?.record
            if (record != null) {
                ActionRow("转换记录", "部件、骨骼、款式变量", showNext = true) {
                    state.showConversionRecord(record)
                }
                Divider()
            }
            ActionRow(
                "删除", if (source != null) "删除原 Mod 和已转换的模型" else "删除转换完成的模型",
                Glyph.Delete, titleColor = CouiDialogDefaults.themeColors().destructive,
            ) {
                state.delete(mod)
            }
        }
        if (source == null) Footer(text = "手动转换的模型不保存源文件 如需再次转换请重新导入")
    }
}
