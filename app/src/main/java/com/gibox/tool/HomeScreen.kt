package com.gibox.tool

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.itos.coui.effect.CouiFloatingRenderer
import com.itos.coui.effect.couiButtonFeedback
import com.itos.coui.floatingactionbutton.CouiFabColor
import com.itos.coui.floatingactionbutton.CouiFabDefaults
import com.itos.coui.floatingactionbutton.Fab
import com.itos.coui.icons.CouiIcons
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Footer
import com.itos.coui.layout.Group
import com.itos.coui.scroll.rememberCouiOverscrollEffect
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme

@Composable
private fun PerformanceOverview(state: AppState) {
    var expanded by remember { mutableStateOf(false) }
    val pkg = state.game
    ActionRow("设备余量与 MOD 排行", if (expanded) "收起" else "内存、渲染预算、帧间隔与独占资源") { expanded = !expanded }
    if (!expanded) return
    val report by produceState<PerformanceReport.Summary?>(null, pkg) {
        value = null
        while (isActive) {
            value = withContext(Dispatchers.IO) { PerformanceReport.read(Control.shared(pkg), null, System.currentTimeMillis()) }
            delay(3000)
        }
    }
    report?.let { sample ->
        Footer(text = sample.time + "\n" + sample.global.ifEmpty { sample.activity })
        if (sample.global.isNotEmpty()) {
            Footer(text = "贴图额度计入 GIBox 总预算。帧间隔按成功呈现请求统计，60 FPS 对应约 16.7 ms。")
            if (sample.detail.isNotEmpty()) {
                val top = sample.detail.split("\n\n").take(5).joinToString("\n") {
                    it.substringBefore('\n') + "\n" + it.substringAfter('\n').substringBefore('\n')
                }
                Footer(text = sample.activity + "\n" + top)
            }
            ActionRow("复制性能报告", "包含所有已采样 MOD 的绘制和匹配数据") { state.copy("性能报告", sample.text) }
        }
    }
}

@Composable
internal fun ModManagementScreen(
    state: AppState,
    openFeature: ((Feature) -> Unit)? = null,
    searchState: MutableState<Boolean> = rememberSaveable { mutableStateOf(false) },
    pickZip: (() -> Unit)? = null,
) {
    var searching by searchState
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val searchList = rememberLazyListState()
    val groups = state.groups()
    val filter = query.trim()
    val (characters, otherGroups) = remember(groups) {
        groups.partition { !Characters.isScene(it.id) && !Characters.isLoading(it.id) }
    }
    val results = remember(characters, searching, filter) {
        if (!searching) characters else characters.filter { group ->
            filter.isNotEmpty() && (group.title.contains(filter, true) || group.id.toString().contains(filter) ||
                group.mods.any { state.matchesMod(it, filter) })
        }
    }
    val flatMods = remember(otherGroups, searching, filter) {
        otherGroups.flatMap { group ->
            when {
                !searching -> group.mods
                filter.isEmpty() -> emptyList()
                group.title.contains(filter, true) -> group.mods
                else -> group.mods.filter { state.matchesMod(it, filter) }
            }
        }.distinctBy { it.name }
    }
    val home = openFeature != null
    val showFloatingImport = pickZip != null && state.libraryReady && !searching
    Page("模组管理", toolbar = {
        SearchToolbar("模组管理", if (home) "搜索功能、模组、角色或衣装" else "搜索模组、分类、角色或衣装", query, { query = it }, searching, {
            searching = it
            if (!it) query = ""
        }, back = if (home) null else state::back,
            leadingAction = if (home) ({ ToolbarAction(Glyph.Log, "运行日志") { state.open(Screen.Log) } }) else null)
    }, floatingActionButton = if (showFloatingImport) ({
        ImportModButton(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            if (state.storage) pickZip() else state.needStorage()
        }
    }) else null
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().consumeWindowInsets(padding),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + if (showFloatingImport) 80.dp else 8.dp,
            ),
            state = if (searching) searchList else listState,
            overscrollEffect = rememberCouiOverscrollEffect(),
        ) {
            if (home && !searching) item(key = "activation") { ModuleActivation(state) }
            if (searching && openFeature != null) item(key = "features") {
                FeatureResults(state, query) { feature ->
                    searching = false
                    query = ""
                    if (feature.page == Screen.Home || feature.page == Screen.Mods) listState.requestScrollToItem(0)
                    openFeature(feature)
                }
            }
            if (!searching) {
                item {
                    Group {
                        ToggleRow("全局模型替换", state.enabled,
                            if (state.enabled) "在游戏里替换已启用的 MOD" else "在游戏里显示原模型",
                            enabled = state.libraryReady, change = state::setReplacement)
                        Divider()
                        ActionRow("刷新", click = state::refreshInBackground)
                        Divider()
                        PerformanceOverview(state)
                        Divider()
                        ActionRow("第三方公共库", showNext = true) { state.open(Screen.ExternalLibraries) }
                        Divider()
                        ActionRow("一键重新编译", "全部分类共 ${state.reconvertCount} 个可编译 MOD · 智能编译或强制全部",
                            Glyph.Refresh, enabled = state.libraryReady && state.busy == null, click = state::reconvertAll)
                        Divider()
                        ActionRow("更新旧版 MOD 哈希", "按 7.2 Fix All 映射链改写已导入 MOD 的旧版 hash",
                            Glyph.Refresh, enabled = state.libraryReady && state.busy == null, click = state::hashUpdateAll)
                    }
                }
            }
            if (!state.libraryReady) item { Footer(text = "正在读取模组…") }
            if (state.libraryReady && results.isEmpty() && flatMods.isEmpty() && (!searching || filter.isNotEmpty())) item {
                Footer(text = if (searching) "没有找到“$filter”" else "还没有 MOD。点右下角的加号，选择 ZIP 或 7z 压缩包。")
            }
            items(results, key = { it.id }) { group ->
                Group {
                    ActionRow(group.title, showNext = true, trailing = {
                        Text(text = "${group.mods.size} 个", kind = CouiTextKind.ItemValue, color = CouiTheme.colorScheme.onSurfaceVariant)
                    }) { state.open(Screen.Character(group.id)) }
                }
            }
            items(flatMods, key = { "mod:${it.name}" }) { mod -> Group { ModRow(state, mod) } }
        }
    }
}

@Composable
internal fun ImportModButton(modifier: Modifier = Modifier, click: () -> Unit) {
    val dark = CouiTheme.isDark
    val color = CouiFabDefaults.containerColor(CouiFabColor.InfraredRemote, dark)
    val shape = CouiFabDefaults.circleShape
    val icon: @Composable () -> Unit = {
        Image(CouiIcons.Outlined.Add, "导入 MOD", Modifier.size(24.dp),
            colorFilter = ColorFilter.tint(CouiFabDefaults.contentColor))
    }
    if (Build.VERSION.SDK_INT >= 34) {
        val renderer = remember { runCatching { CouiFloatingRenderer.standalone() }.getOrNull() }
        if (renderer != null) {
            val material = remember(color, dark) { CouiFabDefaults.material(color, dark) }
            Fab(modifier = modifier, renderer = renderer, onClick = click,
                shape = shape, material = material, content = icon)
            return
        }
    }
    val interaction = remember { MutableInteractionSource() }
    Box(modifier.size(56.dp).shadow(6.dp, shape).clip(shape).background(color)
        .couiButtonFeedback(interactionSource = interaction)
        .clickable(interaction, indication = null, role = Role.Button, onClick = click),
        contentAlignment = Alignment.Center, content = { icon() })
}
