package com.gibox.tool

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.text.rememberCouiTextStyle
import com.itos.coui.theme.CouiTheme

private const val VK_MODE_SMART = 0
private const val VK_MODE_QWERTY = 1
private const val VK_MODE_NUMPAD = 2

internal val PC_FN_ROW = listOf("F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12")
internal val PC_NUM_ROW = listOf("`", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "-", "=")
internal val PC_TOP_ROW = listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P", "[", "]")
internal val PC_MID_ROW = listOf("A", "S", "D", "F", "G", "H", "J", "K", "L", ";", "'")
internal val PC_BOT_ROW = listOf("Z", "X", "C", "V", "B", "N", "M", ",", ".", "/")
internal val PC_NAV_ROW = listOf("TAB", "SPACE", "LEFT", "UP", "DOWN", "RIGHT", "PGUP", "PGDN")
internal val PC_NUMPAD_ROWS = listOf(
    listOf("NUM7", "NUM8", "NUM9", "NUM/"),
    listOf("NUM4", "NUM5", "NUM6", "NUM*"),
    listOf("NUM1", "NUM2", "NUM3", "NUM-"),
    listOf("NUM0", "NUM.", "NUM+", "ENTER"),
    listOf("LEFT", "UP", "DOWN", "RIGHT"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VirtualKeyboardPanel(
    state: AppState,
    mod: Importer.Mod,
    keySet: KeyBinds.KeySet,
    variants: Variants?,
    currentChoices: Map<String, Int>,
) {
    val colors = CouiTheme.colorScheme
    var mode by remember(mod.name) { mutableIntStateOf(VK_MODE_SMART) }
    var heldMods by remember(mod.name) { mutableIntStateOf(0) }
    var showFnRow by remember(mod.name) { mutableStateOf(false) }
    var feedback by remember(mod.name) { mutableStateOf("") }
    val sessionRaw = remember(mod.name) { LinkedHashMap<String, Int>() }
    val cycleIndices = remember(mod.name) { HashMap<String, Int>() }
    val activeHolds = remember(mod.name) { HashSet<String>() }

    val effectiveChoices = remember(currentChoices, state.revision, mod.name) {
        val out = LinkedHashMap(currentChoices)
        for (v in variants?.values?.keys.orEmpty()) {
            state.pendingVariant(mod.name, v)?.let { out[v] = it }
        }
        out
    }
    val rawSnapshot = remember(keySet, effectiveChoices, sessionRaw.size, feedback) {
        KeyBinds.buildRawState(keySet, effectiveChoices, sessionRaw)
    }
    val smartButtons = remember(keySet) { keySet.smartButtons() }
    val boundForMods = remember(keySet, heldMods) { keySet.boundKeysForMods(heldMods) }
    val usedMods = remember(keySet) { keySet.usedModifierMask() }
    val hasFnKeys = remember(keySet) {
        keySet.entries.any { e ->
            e.binds.any { it.key.startsWith("F") && it.key.length in 2..3 } ||
                e.backBinds.any { it.key.startsWith("F") && it.key.length in 2..3 }
        }
    }
    val inGameOn = remember(state.game, state.revision) { state.inGameKeyboard() }
    val overlayOn = VirtualKeyboardOverlayService.running

    fun fireKey(code: String, mods: Int) {
        val result = KeyBinds.trigger(
            keySet, code, mods, effectiveChoices, sessionRaw,
            variants?.values, variants?.defaults, cycleIndices, activeHolds,
        )
        sessionRaw.clear()
        sessionRaw.putAll(result.rawState)
        feedback = result.summary
        if (result.handled()) state.applyVirtualKeyResult(mod, result)
    }

    fun fireEntry(entry: KeyBinds.Entry, back: Boolean) {
        val result = KeyBinds.triggerEntry(
            keySet, entry, back, effectiveChoices, sessionRaw,
            variants?.values, variants?.defaults, cycleIndices, activeHolds,
        )
        sessionRaw.clear()
        sessionRaw.putAll(result.rawState)
        feedback = result.summary
        if (result.handled()) state.applyVirtualKeyResult(mod, result)
    }

    Group(title = "PC 虚拟键盘") {
        ToggleRow(
            "游戏内虚拟键盘（Xposed 免权限）",
            inGameOn,
            "挂在游戏窗口内，无需悬浮窗权限、不杀后台，进游戏自动显示浮球",
            Glyph.Grid,
        ) { state.setInGameKeyboard(it) }
        Divider()
        ActionRow(
            if (overlayOn) "关闭独立进程悬浮键盘" else "打开独立进程悬浮键盘（支持 ROOT 授权）",
            if (overlayOn) "独立悬浮窗运行中 · 与游戏进程完全隔离" else "运行在 GIBox 进程，无权限时支持 ROOT 一键静默授权",
            Glyph.Grid,
        ) {
            state.setFloatingKeyboard(!overlayOn, mod.name)
        }
        Divider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Mode tabs
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(VK_MODE_SMART to "智能键位", VK_MODE_QWERTY to "PC 键盘", VK_MODE_NUMPAD to "小键盘").forEach { (m, label) ->
                    val active = mode == m
                    val shape = RoundedCornerShape(10.dp)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .background(if (active) colors.accentOnSurface.copy(alpha = 0.16f) else colors.card)
                            .border(1.dp, if (active) colors.accentOnSurface else colors.outlineVariant, shape)
                            .clickable { mode = m }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            kind = CouiTextKind.ItemValue,
                            color = if (active) colors.accentOnSurface else colors.onSurface,
                        )
                    }
                }
            }

            // Live status line
            if (feedback.isNotEmpty()) {
                val pillShape = RoundedCornerShape(8.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(pillShape)
                        .background(colors.accentOnSurface.copy(alpha = 0.10f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(text = feedback, kind = CouiTextKind.ItemSummary, color = colors.accentOnSurface)
                }
            }

            when (mode) {
                VK_MODE_SMART -> {
                    if (smartButtons.isEmpty()) {
                        Text(text = "未检测到非鼠标键盘绑定，可切换至 PC 键盘或款式列表操作", kind = CouiTextKind.ItemSummary)
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (btn in smartButtons) {
                                val stepText = if (btn.primary.type == "cycle" && btn.primary.presets.isNotEmpty()) {
                                    val idx = KeyBinds.currentCycleIndex(
                                        btn.primary, rawSnapshot, keySet.defaults,
                                        cycleIndices[btn.primary.stateKey()],
                                    )
                                    if (idx >= 0) "${idx + 1}/${btn.primary.presets.size}" else "${btn.primary.presets.size}档"
                                } else when (btn.primary.type) {
                                    "toggle" -> "开关"
                                    "hold" -> if (activeHolds.contains(btn.primary.stateKey())) "已按住" else "按住"
                                    else -> ""
                                }
                                val cardShape = RoundedCornerShape(12.dp)
                                Column(
                                    modifier = Modifier
                                        .clip(cardShape)
                                        .background(colors.card)
                                        .border(1.dp, colors.accentOnSurface.copy(alpha = 0.45f), cardShape)
                                        .clickable { fireKey(btn.chord.key, btn.chord.reqMods) }
                                        .padding(horizontal = 11.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val capShape = RoundedCornerShape(6.dp)
                                        Box(
                                            modifier = Modifier
                                                .clip(capShape)
                                                .background(colors.accentOnSurface.copy(alpha = 0.16f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            BasicText(
                                                text = btn.chord.label(),
                                                style = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(
                                                    color = colors.accentOnSurface,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp,
                                                ),
                                            )
                                        }
                                        if (stepText.isNotEmpty()) {
                                            BasicText(
                                                text = stepText,
                                                style = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(
                                                    color = colors.onSurfaceVariant,
                                                    fontSize = 11.sp,
                                                ),
                                            )
                                        }
                                    }
                                    BasicText(
                                        text = btn.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = rememberCouiTextStyle(CouiTextKind.ItemValue).copy(
                                            color = colors.onSurface,
                                            fontSize = 12.sp,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                VK_MODE_QWERTY -> {
                    ModifierStrip(
                        heldMods = heldMods,
                        usedMods = usedMods,
                        showFnToggle = true,
                        fnVisible = showFnRow || hasFnKeys,
                        onToggleMod = { bit -> heldMods = heldMods xor bit },
                        onToggleFn = { showFnRow = !(showFnRow || hasFnKeys) },
                    )
                    if (showFnRow || hasFnKeys) {
                        PcKeyRow(PC_FN_ROW, boundForMods) { fireKey(it, heldMods) }
                    }
                    PcKeyRow(PC_NUM_ROW, boundForMods) { fireKey(it, heldMods) }
                    PcKeyRow(PC_TOP_ROW, boundForMods) { fireKey(it, heldMods) }
                    PcKeyRow(PC_MID_ROW, boundForMods) { fireKey(it, heldMods) }
                    PcKeyRow(PC_BOT_ROW, boundForMods) { fireKey(it, heldMods) }
                    PcKeyRow(PC_NAV_ROW, boundForMods) { fireKey(it, heldMods) }
                }

                VK_MODE_NUMPAD -> {
                    ModifierStrip(
                        heldMods = heldMods,
                        usedMods = usedMods,
                        showFnToggle = false,
                        fnVisible = false,
                        onToggleMod = { bit -> heldMods = heldMods xor bit },
                        onToggleFn = {},
                    )
                    for (row in PC_NUMPAD_ROWS) {
                        PcKeyRow(row, boundForMods) { fireKey(it, heldMods) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModifierStrip(
    heldMods: Int,
    usedMods: Int,
    showFnToggle: Boolean,
    fnVisible: Boolean,
    onToggleMod: (Int) -> Unit,
    onToggleFn: () -> Unit,
) {
    val colors = CouiTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(
            KeyBinds.MOD_CTRL to "CTRL",
            KeyBinds.MOD_ALT to "ALT",
            KeyBinds.MOD_SHIFT to "SHIFT",
        ).forEach { (bit, label) ->
            val latched = (heldMods and bit) != 0
            val used = (usedMods and bit) != 0
            val shape = RoundedCornerShape(8.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(
                        when {
                            latched -> colors.accentOnSurface
                            used -> colors.accentOnSurface.copy(alpha = 0.12f)
                            else -> colors.card
                        }
                    )
                    .border(
                        1.dp,
                        if (latched || used) colors.accentOnSurface else colors.outlineVariant,
                        shape,
                    )
                    .clickable { onToggleMod(bit) }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (used && !latched) "$label •" else label,
                    style = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(
                        color = if (latched) Color.White else if (used) colors.accentOnSurface else colors.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                    ),
                )
            }
        }
        if (showFnToggle) {
            val shape = RoundedCornerShape(8.dp)
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (fnVisible) colors.accentOnSurface.copy(alpha = 0.14f) else colors.card)
                    .border(1.dp, if (fnVisible) colors.accentOnSurface else colors.outlineVariant, shape)
                    .clickable { onToggleFn() }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "F1-12",
                    style = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(
                        color = if (fnVisible) colors.accentOnSurface else colors.onSurfaceVariant,
                        fontSize = 11.sp,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun PcKeyRow(keys: List<String>, bound: Set<String>, onPress: (String) -> Unit) {
    val colors = CouiTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (code in keys) {
            val hit = bound.contains(code)
            val shape = RoundedCornerShape(7.dp)
            Box(
                modifier = Modifier
                    .weight(if (code == "SPACE") 1.8f else if (code.length > 3) 1.25f else 1f)
                    .heightIn(min = 34.dp)
                    .clip(shape)
                    .background(if (hit) colors.accentOnSurface.copy(alpha = 0.20f) else colors.card)
                    .border(1.dp, if (hit) colors.accentOnSurface else colors.outlineVariant.copy(alpha = 0.7f), shape)
                    .clickable { onPress(code) }
                    .padding(horizontal = 2.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = KeyBinds.KeyChord.prettyKey(code).replace("NUM ", "N"),
                    maxLines = 1,
                    style = rememberCouiTextStyle(CouiTextKind.ItemSummary).copy(
                        color = if (hit) colors.accentOnSurface else colors.onSurface.copy(alpha = 0.72f),
                        fontWeight = if (hit) FontWeight.Bold else FontWeight.Normal,
                        fontSize = if (code.length > 3) 9.sp else 11.sp,
                    ),
                )
            }
        }
    }
}
