package com.gibox.tool

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Footer
import com.itos.coui.layout.Group
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class Menu2dIniFile(val namespace: String, val text: String)

private data class Menu2dBundle(val members: List<String>, val presets: List<List<Int>>)

private data class Menu2dPackage(
    val modelDir: File,
    val main: String,
    val files: List<Menu2dIniFile>,
    val resources: Map<String, String>,
    val bundles: Map<String, Menu2dBundle>,
    val manifest: ModelManifest?,
    val variants: Variants?,
    val staticGuide: Boolean,
) {
    val engineSession = Menu2dEngineSession()
}

private class Menu2dEngineSession {
    val id: String = java.util.UUID.randomUUID().toString()
    var loaded = false
    var omitFiles = true
}

private class Menu2dCursorRef(var value: Pair<Float, Float> = 0.5f to 0.5f)

private data class Menu2dAtlas(
    val slot: Int,
    val cols: Int,
    val rows: Int,
    val selected: Int,
    val count: Int,
    val hovered: Boolean,
)

private data class Menu2dQuad(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val texture: String,
    val shader: String,
    val slot: String,
    val atlas: Menu2dAtlas? = null,
)

private data class Menu2dKey(
    val section: String,
    val fullSection: String,
    val type: String,
    val binds: List<String>,
    val mouse: Boolean,
)

private data class Menu2dFrame(
    val quads: List<Menu2dQuad>,
    val keys: List<Menu2dKey>,
    val allVars: Map<String, Double>,
    val vars: Map<String, Double>,
    val notes: List<String>,
    val error: String?,
    val persistVars: List<String> = emptyList(),
)

private fun loadMenu2dPackage(modelDir: File): Menu2dPackage {
    val menuJson = File(modelDir, "menu2d/menu.json")
    require(menuJson.isFile) { "未找到 2D 菜单包（请先重新转换此 MOD）" }
    val root = JSONObject(menuJson.readText(Charsets.UTF_8))
    val main = root.optString("main", "")
    val filesArr = root.optJSONArray("files") ?: JSONArray()
    val files = ArrayList<Menu2dIniFile>(filesArr.length())
    for (i in 0 until filesArr.length()) {
        val f = filesArr.getJSONObject(i)
        val rel = f.getString("file")
        val path = File(modelDir, rel)
        if (path.isFile) {
            files.add(Menu2dIniFile(f.optString("namespace", ""), path.readText(Charsets.UTF_8)))
        }
    }
    val resObj = root.optJSONObject("resources") ?: JSONObject()
    val resources = LinkedHashMap<String, String>()
    val resKeys = resObj.keys()
    while (resKeys.hasNext()) {
        val k = resKeys.next()
        resources[k.lowercase()] = resObj.getString(k)
    }
    val bundles = LinkedHashMap<String, Menu2dBundle>()
    val bObj = root.optJSONObject("bundles")
    if (bObj != null) {
        val bKeys = bObj.keys()
        while (bKeys.hasNext()) {
            val k = bKeys.next()
            val entry = bObj.getJSONObject(k)
            val mArr = entry.optJSONArray("members") ?: continue
            val pArr = entry.optJSONArray("presets") ?: continue
            val members = ArrayList<String>(mArr.length())
            for (i in 0 until mArr.length()) members.add(mArr.getString(i))
            val presets = ArrayList<List<Int>>(pArr.length())
            for (i in 0 until pArr.length()) {
                val row = pArr.getJSONArray(i)
                val vals = ArrayList<Int>(row.length())
                for (j in 0 until row.length()) vals.add(row.getInt(j))
                presets.add(vals)
            }
            bundles[k] = Menu2dBundle(members, presets)
        }
    }
    val manifest = runCatching { ModelManifest.read(modelDir) }.getOrNull()
    val variants = manifest?.let(Variants::fromManifest)
    return Menu2dPackage(modelDir, main, files, resources, bundles, manifest, variants, root.optBoolean("staticGuide", false))
}

private fun decodeMenuAsset(file: File): ImageBitmap? {
    if (!file.isFile) return null
    val bytes = file.readBytes()
    if (bytes.size < 4) return null
    val isDds = bytes[0] == 'D'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
        bytes[2] == 'S'.code.toByte() && bytes[3] == ' '.code.toByte()
    if (!isDds) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
            inSampleSize = sample
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
    val rgba = NativeBridge.decodeTexture(bytes) ?: return null
    if (rgba.size < 8) return null
    val header = ByteBuffer.wrap(rgba, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
    val w = header.int
    val h = header.int
    if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || rgba.size < 8 + w * h * 4) return null
    val pixels = IntArray(w * h)
    var off = 8
    for (i in pixels.indices) {
        val r = rgba[off].toInt() and 0xff
        val g = rgba[off + 1].toInt() and 0xff
        val b = rgba[off + 2].toInt() and 0xff
        val a = rgba[off + 3].toInt() and 0xff
        pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        off += 4
    }
    val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    return bmp.asImageBitmap()
}

private fun resolveResourcePath(pkg: Menu2dPackage, textureKey: String): File? {
    if (textureKey.isEmpty()) return null
    val low = textureKey.lowercase()
    val rel = pkg.resources[low]
        ?: run {
            val slash = low.lastIndexOf('\\')
            if (slash >= 0) pkg.resources["resource" + low.substring(slash + 1)] else null
        }
        ?: return null
    return File(pkg.modelDir, rel)
}

private val MENU2D_RES_PRESETS = listOf(
    "auto" to "自动",
    "1080p" to "1080p",
    "2k" to "2K",
    "4k" to "4K",
)

private val MENU2D_AUTO_TIERS = listOf(1920 to 1080, 2560 to 1440, 3840 to 2160)

private fun presetVirtualSize(preset: String): Pair<Int, Int> = when (preset) {
    "2k" -> 2560 to 1440
    "4k" -> 3840 to 2160
    else -> 1920 to 1080
}

private fun quadsOverflowScreen(quads: List<Menu2dQuad>): Boolean = quads.any { q ->
    q.w > 0f && q.h > 0f && (q.x < -0.02f || q.y < -0.02f || q.x + q.w > 1.02f || q.y + q.h > 1.02f)
}

private data class Menu2dViewport(
    val virtualW: Float,
    val virtualH: Float,
    val vpX: Float,
    val vpY: Float,
    val vpW: Float,
    val vpH: Float,
    val canvasAspect: Float,
) {
    fun layout(canvasW: Float, canvasH: Float): Triple<Float, Float, Float> {
        val scale = minOf(canvasW / vpW, canvasH / vpH).coerceAtLeast(1e-4f)
        val offX = (canvasW - vpW * scale) * 0.5f
        val offY = (canvasH - vpH * scale) * 0.5f
        return Triple(scale, offX, offY)
    }

    fun toNormalized(pos: Offset, canvasW: Float, canvasH: Float): Pair<Float, Float> {
        val (scale, offX, offY) = layout(canvasW, canvasH)
        val nx = (((pos.x - offX) / scale) + vpX) / virtualW
        val ny = (((pos.y - offY) / scale) + vpY) / virtualH
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }
}

private fun computeMenu2dViewport(
    quads: List<Menu2dQuad>,
    virtualW: Int,
    virtualH: Int,
    fitContent: Boolean,
): Menu2dViewport {
    val vw = virtualW.toFloat().coerceAtLeast(1f)
    val vh = virtualH.toFloat().coerceAtLeast(1f)
    val fullAspect = vw / vh
    val visible = quads.filter { it.w > 0f && it.h > 0f }
    if (!fitContent || visible.isEmpty()) {
        return Menu2dViewport(vw, vh, 0f, 0f, vw, vh, fullAspect)
    }
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (q in visible) {
        val x0 = q.x * vw
        val y0 = q.y * vh
        val x1 = (q.x + q.w) * vw
        val y1 = (q.y + q.h) * vh
        if (x0 < minX) minX = x0
        if (y0 < minY) minY = y0
        if (x1 > maxX) maxX = x1
        if (y1 > maxY) maxY = y1
    }
    val rawW = (maxX - minX).coerceAtLeast(64f)
    val rawH = (maxY - minY).coerceAtLeast(64f)
    val pad = maxOf(16f, maxOf(rawW, rawH) * 0.06f)
    val vpX = minX - pad
    val vpY = minY - pad
    val vpW = rawW + pad * 2f
    val vpH = rawH + pad * 2f
    // Keep portrait menus comfortably tall and full-screen menus at 16:9.
    val canvasAspect = (vpW / vpH).coerceIn(minOf(0.62f, fullAspect), fullAspect)
    return Menu2dViewport(vw, vh, vpX, vpY, vpW, vpH, canvasAspect)
}

private fun runMenu2dEngine(
    pkg: Menu2dPackage,
    allVars: Map<String, Double>,
    seedVars: Map<String, Double>,
    cursor: Pair<Float, Float>,
    autoOpen: Boolean,
    actions: List<JSONObject>,
    virtualWidth: Int = 1920,
    virtualHeight: Int = 1080,
): Menu2dFrame {
    val req = JSONObject()
    val session = pkg.engineSession
    req.put("keyboardSession", session.id)
    req.put("main", pkg.main)
    req.put("width", virtualWidth)
    req.put("height", virtualHeight)
    req.put("forceActive", true)
    req.put("autoOpen", autoOpen)
    fun putFiles(target: JSONObject) {
        val filesArr = JSONArray()
        for (f in pkg.files) {
            filesArr.put(JSONObject().put("namespace", f.namespace).put("text", f.text))
        }
        target.put("files", filesArr)
    }
    val sendFiles = !session.loaded || !session.omitFiles
    if (sendFiles) putFiles(req)
    if (allVars.isNotEmpty()) {
        val obj = JSONObject()
        for ((k, v) in allVars) obj.put(k, v)
        req.put("allVars", obj)
    }
    if (seedVars.isNotEmpty()) {
        val obj = JSONObject()
        for ((k, v) in seedVars) obj.put(k, v)
        req.put("vars", obj)
    }
    req.put(
        "cursor",
        JSONObject().put("x", cursor.first.toDouble()).put("y", cursor.second.toDouble()).put("showing", true)
    )
    if (actions.isNotEmpty()) {
        val actArr = JSONArray()
        for (a in actions) actArr.put(a)
        req.put("actions", actArr)
    }
    var reply = JSONObject(NativeBridge.menu2d(req.toString()))
    var includedFiles = sendFiles
    if (!includedFiles) {
        val sessionMissing = reply.optBoolean("sessionMissing", false)
        val reason = reply.optString("reason", "")
        val filesRejected = !reply.optBoolean("ok", false) && reason.contains("files", ignoreCase = true)
        if (sessionMissing || filesRejected) {
            // Native worker lost the cached engine (or is older): resend files once.
            if (!sessionMissing) session.omitFiles = false
            putFiles(req)
            includedFiles = true
            reply = JSONObject(NativeBridge.menu2d(req.toString()))
        }
    }
    val ok = reply.optBoolean("ok", false)
    if (ok) session.loaded = true else if (includedFiles) session.loaded = false
    if (!ok) {
        return Menu2dFrame(
            emptyList(), emptyList(), allVars, emptyMap(), emptyList(),
            reply.optString("reason", "2D 菜单执行失败"),
        )
    }
    val quads = ArrayList<Menu2dQuad>()
    val qArr = reply.optJSONArray("quads") ?: JSONArray()
    for (i in 0 until qArr.length()) {
        val q = qArr.getJSONObject(i)
        val aObj = q.optJSONObject("atlas")
        val atlas = if (aObj != null) {
            Menu2dAtlas(
                slot = aObj.optInt("slot", 1).coerceAtLeast(1),
                cols = aObj.optInt("cols", 1).coerceAtLeast(1),
                rows = aObj.optInt("rows", 1).coerceAtLeast(1),
                selected = aObj.optInt("selected", -1),
                count = aObj.optInt("count", 0),
                hovered = aObj.optBoolean("hovered", false),
            )
        } else null
        quads.add(
            Menu2dQuad(
                x = q.optDouble("x", 0.0).toFloat(),
                y = q.optDouble("y", 0.0).toFloat(),
                w = q.optDouble("w", 0.0).toFloat(),
                h = q.optDouble("h", 0.0).toFloat(),
                texture = q.optString("texture", ""),
                shader = q.optString("shader", ""),
                slot = q.optString("slot", ""),
                atlas = atlas,
            )
        )
    }
    val keys = ArrayList<Menu2dKey>()
    val kArr = reply.optJSONArray("keys") ?: JSONArray()
    for (i in 0 until kArr.length()) {
        val k = kArr.getJSONObject(i)
        val bArr = k.optJSONArray("binds") ?: JSONArray()
        val binds = ArrayList<String>(bArr.length())
        for (j in 0 until bArr.length()) binds.add(bArr.getString(j))
        keys.add(
            Menu2dKey(
                section = k.optString("section", ""),
                fullSection = k.optString("fullSection", ""),
                type = k.optString("type", ""),
                binds = binds,
                mouse = k.optBoolean("mouse", false),
            )
        )
    }
    val outAll = LinkedHashMap<String, Double>()
    reply.optJSONObject("allVars")?.let { obj ->
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            outAll[k] = obj.optDouble(k, 0.0)
        }
    }
    val outVars = LinkedHashMap<String, Double>()
    reply.optJSONObject("vars")?.let { obj ->
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            outVars[k] = obj.optDouble(k, 0.0)
        }
    }
    val notes = ArrayList<String>()
    val nArr = reply.optJSONArray("notes") ?: JSONArray()
    for (i in 0 until nArr.length()) notes.add(nArr.getString(i))
    val persistVars = ArrayList<String>()
    val pArr = reply.optJSONArray("persistVars") ?: JSONArray()
    for (i in 0 until pArr.length()) persistVars.add(pArr.getString(i))
    return Menu2dFrame(quads, keys, outAll, outVars, notes, null, persistVars)
}

/** Expand current manifest variable choices (including collapsed KeyBundles) to raw INI variable values. */
private fun expandToIniVars(pkg: Menu2dPackage, choices: Map<String, Int>): Map<String, Double> {
    val out = LinkedHashMap<String, Double>()
    for ((k, v) in choices) {
        val bundle = pkg.bundles[k]
        if (bundle != null) {
            val row = bundle.presets.getOrNull(v) ?: continue
            for (i in bundle.members.indices) {
                if (i < row.size) out[bundle.members[i]] = row[i].toDouble()
            }
        } else {
            out[k] = v.toDouble()
        }
    }
    return out
}

/** Map raw INI variables returned by the 2D menu back into manifest variant changes (including collapsed KeyBundles). */
private fun extractManifestChanges(
    pkg: Menu2dPackage,
    menuVars: Map<String, Double>,
    currentChoices: Map<String, Int>,
): Map<String, Int> {
    val manifest = pkg.manifest ?: return emptyMap()
    val changes = LinkedHashMap<String, Int>()
    for ((varName, allowed) in manifest.vars) {
        val bundle = pkg.bundles[varName]
        if (bundle != null) {
            val idx = bundle.presets.indexOfFirst { preset ->
                bundle.members.indices.all { i ->
                    val raw = menuVars[bundle.members[i]] ?: return@all false
                    raw.roundToInt() == preset[i]
                }
            }
            if (idx >= 0 && idx in allowed && currentChoices[varName] != idx) {
                changes[varName] = idx
            }
        } else {
            val raw = menuVars[varName] ?: continue
            val intVal = raw.roundToInt()
            if (kotlin.math.abs(raw - intVal) < 1e-4 && intVal in allowed && currentChoices[varName] != intVal) {
                changes[varName] = intVal
            }
        }
    }
    return changes
}

private fun formatMenuKeyLabel(key: Menu2dKey): String {
    val name = key.section.removePrefix("Key").removePrefix("key").trim('_', ' ', '.')
        .ifEmpty { key.section }
    val bind = key.binds.firstOrNull()
        ?.split(' ', '\t')
        ?.filter { it.isNotBlank() && !it.lowercase().startsWith("no_") }
        ?.joinToString("+") { it.uppercase().removePrefix("VK_") }
        .orEmpty()
    return if (bind.isNotEmpty()) "$name ($bind)" else name
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Menu2DScreen(state: AppState, name: String) {
    val mod = state.mod(name)
    val modelDir = mod?.model
    val scope = rememberCoroutineScope()
    val engineLock = remember { Mutex() }
    val touchSlop = LocalViewConfiguration.current.touchSlop

    var pkg by remember(modelDir) { mutableStateOf<Menu2dPackage?>(null) }
    var frame by remember(modelDir) { mutableStateOf<Menu2dFrame?>(null) }
    var error by remember(modelDir) { mutableStateOf<String?>(null) }
    val cursor = remember(modelDir) { Menu2dCursorRef() }
    var syncedSummary by remember(modelDir) { mutableStateOf("") }
    var resPreset by remember(modelDir) { mutableStateOf("auto") }
    var activeSize by remember(modelDir) { mutableStateOf(1920 to 1080) }
    var fitContent by remember(modelDir) { mutableStateOf(true) }
    var showMenuKeyboard by remember(modelDir) { mutableStateOf(false) }
    var menuHeldMods by remember(modelDir) { mutableIntStateOf(0) }
    var menuShowFn by remember(modelDir) { mutableStateOf(false) }
    var bitmaps by remember(modelDir) { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    val bitmapCache = remember(modelDir) { LinkedHashMap<String, ImageBitmap?>() }

    suspend fun ensureQuadsDecoded(p: Menu2dPackage, quads: List<Menu2dQuad>) {
        var added = false
        withContext(Dispatchers.IO) {
            for (q in quads) {
                val key = q.texture.lowercase()
                if (key.isEmpty() || bitmapCache.containsKey(key)) continue
                val file = resolveResourcePath(p, q.texture)
                val img = if (file != null) runCatching { decodeMenuAsset(file) }.getOrNull() else null
                bitmapCache[key] = img
                if (img != null) added = true
            }
        }
        if (added) {
            val ready = LinkedHashMap<String, ImageBitmap>()
            for ((k, v) in bitmapCache) if (v != null) ready[k] = v
            bitmaps = ready
        }
    }

    fun dispatch(
        actions: List<JSONObject>,
        nextCursor: Pair<Float, Float> = cursor.value,
        autoOpen: Boolean = false,
        reset: Boolean = false,
        presetOverride: String = resPreset,
    ) {
        val p = pkg ?: return
        if (p.staticGuide) return
        val m = mod ?: return
        scope.launch {
            engineLock.withLock {
                cursor.value = nextCursor
                val currentChoices = p.variants?.let { state.variantChoices(it, name) }.orEmpty()
                val allVars = if (reset) emptyMap() else frame?.allVars.orEmpty()
                val seedVars = if (reset || allVars.isEmpty()) expandToIniVars(p, currentChoices) else emptyMap()
                val (chosenSize, next) = withContext(Dispatchers.IO) {
                    if (presetOverride == "auto") {
                        val startIdx = if (reset || frame == null) 0
                        else MENU2D_AUTO_TIERS.indexOf(activeSize).coerceAtLeast(0)
                        var pickedSize = MENU2D_AUTO_TIERS[startIdx]
                        var pickedFrame = runCatching {
                            runMenu2dEngine(p, allVars, seedVars, nextCursor, autoOpen, actions, pickedSize.first, pickedSize.second)
                        }.getOrElse {
                            Menu2dFrame(emptyList(), emptyList(), allVars, emptyMap(), emptyList(), it.message ?: "执行失败")
                        }
                        if (pickedFrame.error == null && quadsOverflowScreen(pickedFrame.quads)) {
                            for (idx in (startIdx + 1) until MENU2D_AUTO_TIERS.size) {
                                val cand = MENU2D_AUTO_TIERS[idx]
                                val retry = runCatching {
                                    runMenu2dEngine(p, allVars, seedVars, nextCursor, autoOpen, actions, cand.first, cand.second)
                                }.getOrNull() ?: break
                                if (retry.error != null) break
                                pickedSize = cand
                                pickedFrame = retry
                                if (!quadsOverflowScreen(retry.quads)) break
                            }
                        }
                        pickedSize to pickedFrame
                    } else {
                        val fixed = presetVirtualSize(presetOverride)
                        val result = runCatching {
                            runMenu2dEngine(p, allVars, seedVars, nextCursor, autoOpen, actions, fixed.first, fixed.second)
                        }.getOrElse {
                            Menu2dFrame(emptyList(), emptyList(), allVars, emptyMap(), emptyList(), it.message ?: "执行失败")
                        }
                        fixed to result
                    }
                }
                if (next.error != null) {
                    error = next.error
                } else {
                    error = null
                    activeSize = chosenSize
                    ensureQuadsDecoded(p, next.quads)
                    val prevFrame = frame
                    frame = next
                    val missing = next.quads.filter { it.texture.lowercase() !in bitmaps }
                    if (missing.isNotEmpty()) {
                        val first = missing.first()
                        error = "${missing.size} 个图层缺少贴图或解码失败：${first.slot} · ${first.texture}。请重新转换或检查原图。"
                    }
                    val changed = extractManifestChanges(p, next.vars, currentChoices).toMutableMap()
                    if (changed.isEmpty() && (p.manifest == null || p.manifest.vars.isEmpty()) && prevFrame != null && actions.isNotEmpty()) {
                        val candidates = next.persistVars.ifEmpty { next.vars.keys.toList() }
                        for (varName in candidates) {
                            if (!varName.startsWith("$") || varName.length <= 1) continue
                            val rawNext = next.vars[varName] ?: continue
                            val intNext = rawNext.roundToInt()
                            if (kotlin.math.abs(rawNext - intNext) >= 1e-4 || kotlin.math.abs(intNext) > 1000000) continue
                            val rawPrev = prevFrame.vars[varName]
                            val intPrev = if (rawPrev != null && kotlin.math.abs(rawPrev - rawPrev.roundToInt()) < 1e-4) rawPrev.roundToInt() else null
                            if (intNext != intPrev) changed[varName] = intNext
                        }
                    }
                    if (changed.isNotEmpty()) {
                        state.setVariables(m, changed)
                        syncedSummary = "已同步：" + changed.entries.joinToString("，") { "${it.key.removePrefix("$")}=${it.value}" }
                    }
                }
            }
        }
    }

    LaunchedEffect(modelDir) {
        if (modelDir == null) {
            error = "此 MOD 尚未转换"
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) { runCatching { loadMenu2dPackage(modelDir) } }
        loaded.onFailure {
            error = it.message ?: "读取 2D 菜单失败"
        }.onSuccess { p ->
            pkg = p
            if (p.staticGuide) {
                val guide = withContext(Dispatchers.IO) {
                    runCatching { decodeMenuAsset(File(p.modelDir, "menu2d/guide.dds")) }.getOrNull()
                }
                if (guide == null) error = "菜单指南贴图解码失败" else {
                    bitmaps = mapOf("guide" to guide)
                    activeSize = guide.width to guide.height
                    frame = Menu2dFrame(listOf(Menu2dQuad(0f,0f,1f,1f,"guide","","")), emptyList(), emptyMap(), emptyMap(), emptyList(), null)
                }
            } else dispatch(emptyList(), 0.5f to 0.5f, autoOpen = true, reset = true)
        }
    }

    Page(
        title = "${state.label(name)} · 2D 菜单",
        back = state::back,
        actions = {
            ToolbarButton({ dispatch(emptyList(), 0.5f to 0.5f, autoOpen = true, reset = true) }) {
                GlyphImage(Glyph.Refresh, "重置菜单", monochrome = true)
            }
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(insets)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val currentFrame = frame
            val err = error
            if (err != null) {
                Group(title = "状态") {
                    ActionRow("无法渲染 2D 菜单", err, Glyph.Inactive)
                }
            }

            val quads = currentFrame?.quads.orEmpty()
            val viewport = remember(quads, activeSize, fitContent) {
                computeMenu2dViewport(quads, activeSize.first, activeSize.second, fitContent)
            }
            val latestViewport by rememberUpdatedState(viewport)
            val mouseBinds = currentFrame?.keys.orEmpty().filter { it.mouse }.flatMap { it.binds }
            val canLeft by rememberUpdatedState(mouseBinds.any { it.contains("lbutton", ignoreCase = true) })
            val canRight by rememberUpdatedState(mouseBinds.any { it.contains("rbutton", ignoreCase = true) })

            // Adaptive 2D menu viewport (normalized 0..1 virtual screen coordinates mapped with true aspect ratio).
            val shape = RoundedCornerShape(14.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(viewport.canvasAspect)
                    .clip(shape)
                    .background(Color(0xFF141820))
                    .border(1.dp, CouiTheme.colorScheme.outlineVariant, shape)
                    .pointerInput(pkg != null) {
                        if (pkg == null || pkg?.staticGuide == true) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            val gestureVp = latestViewport
                            var dragging = false
                            var dragStart = down.position
                            var lastPos = down.position
                            var lastDragDispatch = 0L
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    val (nx, ny) = gestureVp.toNormalized(if (dragging) lastPos else down.position, w, h)
                                    if (dragging) {
                                        val (sx, sy) = gestureVp.toNormalized(dragStart, w, h)
                                        dispatch(
                                            listOf(
                                                JSONObject().put("type", "drag")
                                                    .put("x0", sx.toDouble()).put("y0", sy.toDouble())
                                                    .put("x1", nx.toDouble()).put("y1", ny.toDouble())
                                            ),
                                            nx to ny,
                                        )
                                    } else {
                                        val button = GameMenuSession.touchButton(change.uptimeMillis - down.uptimeMillis, canLeft, canRight) ?: break
                                        dispatch(
                                            listOf(JSONObject().put("type", "click").put("button", button).put("x", nx.toDouble()).put("y", ny.toDouble())),
                                            nx to ny,
                                        )
                                    }
                                    break
                                }
                                lastPos = change.position
                                if (!dragging && hypot(lastPos.x - down.position.x, lastPos.y - down.position.y) > touchSlop) {
                                    dragging = true
                                }
                                if (dragging && change.positionChange() != Offset.Zero) {
                                    change.consume()
                                    val now = System.currentTimeMillis()
                                    if (now - lastDragDispatch >= 60L) {
                                        lastDragDispatch = now
                                        val (sx, sy) = gestureVp.toNormalized(dragStart, w, h)
                                        val (nx, ny) = gestureVp.toNormalized(lastPos, w, h)
                                        dragStart = lastPos
                                        dispatch(
                                            listOf(
                                                JSONObject().put("type", "drag")
                                                    .put("x0", sx.toDouble()).put("y0", sy.toDouble())
                                                    .put("x1", nx.toDouble()).put("y1", ny.toDouble())
                                            ),
                                            nx to ny,
                                        )
                                    }
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    // Subtle grid backdrop so transparent menus remain clearly legible.
                    val step = 28.dp.toPx()
                    val cols = (size.width / step).toInt() + 1
                    val rows = (size.height / step).toInt() + 1
                    for (r in 0 until rows) {
                        for (c in 0 until cols) {
                            if ((r + c) % 2 == 0) {
                                drawRect(
                                    color = Color(0xFF1B212C),
                                    topLeft = Offset(c * step, r * step),
                                    size = Size(step, step),
                                )
                            }
                        }
                    }
                    val (scale, offX, offY) = viewport.layout(size.width, size.height)
                    for (q in quads) {
                        val dstX = (offX + (q.x * viewport.virtualW - viewport.vpX) * scale).roundToInt()
                        val dstY = (offY + (q.y * viewport.virtualH - viewport.vpY) * scale).roundToInt()
                        val dstW = (q.w * viewport.virtualW * scale).roundToInt().coerceAtLeast(1)
                        val dstH = (q.h * viewport.virtualH * scale).roundToInt().coerceAtLeast(1)
                        val img = bitmaps[q.texture.lowercase()]
                        if (img != null) {
                            val atlas = q.atlas
                            if (atlas != null && atlas.cols >= 1 && atlas.rows >= 1) {
                                if (atlas.hovered) {
                                    drawRect(
                                        color = Color(0x28FFC043),
                                        topLeft = Offset(dstX.toFloat(), dstY.toFloat()),
                                        size = Size(dstW.toFloat(), dstH.toFloat()),
                                    )
                                }
                                val cw = (img.width / atlas.cols).coerceAtLeast(1)
                                val ch = (img.height / atlas.rows).coerceAtLeast(1)
                                val col = (atlas.slot - 1) % atlas.cols
                                val row = (atlas.slot - 1) / atlas.cols
                                val side = (minOf(dstW, dstH) * 0.76f).roundToInt().coerceAtLeast(1)
                                val iconX = dstX + (dstW - side) / 2
                                val iconY = dstY + (dstH * 0.41f - side * 0.5f).roundToInt()
                                drawImage(
                                    image = img,
                                    srcOffset = IntOffset(col * cw, row * ch),
                                    srcSize = IntSize(cw.coerceAtMost(img.width - col * cw), ch.coerceAtMost(img.height - row * ch)),
                                    dstOffset = IntOffset(iconX, iconY),
                                    dstSize = IntSize(side, side),
                                    filterQuality = FilterQuality.Medium,
                                )
                                if (atlas.count >= 2) {
                                    val stride = minOf(dstW * 0.81f / atlas.count, dstW * 0.14f)
                                    val dotY = dstY + dstH * 0.853f
                                    val baseR = maxOf(2f, dstW * 0.028f)
                                    val cx = dstX + dstW * 0.5f
                                    for (idx in 0 until atlas.count) {
                                        val dotX = cx + (idx - (atlas.count - 1) * 0.5f) * stride
                                        val active = idx == atlas.selected
                                        drawCircle(
                                            color = if (active) Color(0xFFFFC043) else Color(0xFFA7BDDB),
                                            radius = if (active) baseR * 1.32f else baseR,
                                            center = Offset(dotX, dotY),
                                        )
                                    }
                                }
                            } else {
                                drawImage(
                                    image = img,
                                    dstOffset = IntOffset(dstX, dstY),
                                    dstSize = IntSize(dstW, dstH),
                                    filterQuality = FilterQuality.Medium,
                                )
                            }
                        } else {
                            drawRect(
                                color = Color(0x44FFFFFF),
                                topLeft = Offset(dstX.toFloat(), dstY.toFloat()),
                                size = Size(dstW.toFloat(), dstH.toFloat()),
                            )
                        }
                    }
                }
                if (currentFrame == null && err == null) {
                    Text(text = "正在加载 2D 菜单…", kind = CouiTextKind.ItemSummary, color = Color(0xFFB0BEC5))
                } else if (currentFrame != null && quads.isEmpty()) {
                    Text(
                        text = "当前菜单未展开（点击下方开关按键或右上角重置）",
                        kind = CouiTextKind.ItemSummary,
                        color = Color(0xFFB0BEC5),
                    )
                }
            }

            if (pkg?.staticGuide == true) {
                Text(text = "静态按键指南 · 没有启用交互菜单脚本，请通过虚拟键盘切换。", kind = CouiTextKind.ItemSummary)
                return@Column
            }
            if (syncedSummary.isNotEmpty()) {
                Text(
                    text = syncedSummary,
                    kind = CouiTextKind.ItemSummary,
                    color = CouiTheme.colorScheme.accentOnSurface,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            // Viewport & virtual resolution controls for PC menus targeting 1080p / 2K / 4K or small floating panels.
            Group(title = "画布与虚拟分辨率") {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val chipShape = RoundedCornerShape(10.dp)
                    val modeOptions = listOf(true to "适配菜单", false to "16:9 全屏")
                    for ((modeVal, modeLabel) in modeOptions) {
                        val selected = fitContent == modeVal
                        Box(
                            modifier = Modifier
                                .clip(chipShape)
                                .background(CouiTheme.colorScheme.card)
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) CouiTheme.colorScheme.accentOnSurface else CouiTheme.colorScheme.outlineVariant,
                                    shape = chipShape,
                                )
                                .clickable { fitContent = modeVal }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = modeLabel,
                                kind = CouiTextKind.ItemValue,
                                color = if (selected) CouiTheme.colorScheme.accentOnSurface else CouiTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    for ((presetKey, presetLabel) in MENU2D_RES_PRESETS) {
                        val selected = resPreset == presetKey
                        Box(
                            modifier = Modifier
                                .clip(chipShape)
                                .background(CouiTheme.colorScheme.card)
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) CouiTheme.colorScheme.accentOnSurface else CouiTheme.colorScheme.outlineVariant,
                                    shape = chipShape,
                                )
                                .clickable {
                                    resPreset = presetKey
                                    dispatch(emptyList(), cursor.value, autoOpen = false, reset = false, presetOverride = presetKey)
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = presetLabel,
                                kind = CouiTextKind.ItemValue,
                                color = if (selected) CouiTheme.colorScheme.accentOnSurface else CouiTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            // Non-mouse [Key*] triggers exposed by the 2D menu's INI logic.
            val nonMouseKeys = remember(currentFrame) {
                currentFrame?.keys?.filterNot { it.mouse }.orEmpty()
            }
            val parsedMenuChords = remember(currentFrame) {
                nonMouseKeys.map { k ->
                    k to k.binds.mapNotNull { KeyBinds.KeyChord.parse(it) }.filterNot { it.mouse }
                }
            }
            if (nonMouseKeys.isNotEmpty()) {
                val boundForMenuMods = remember(parsedMenuChords, menuHeldMods) {
                    val s = LinkedHashSet<String>()
                    for ((_, chords) in parsedMenuChords) {
                        for (c in chords) {
                            if ((menuHeldMods and c.reqMods) == c.reqMods && (menuHeldMods and c.forbidMods) == 0 && (c.reqMods == menuHeldMods || (menuHeldMods == 0 && c.reqMods == 0))) {
                                s.add(c.key)
                            }
                        }
                    }
                    s
                }
                val usedMenuMods = remember(parsedMenuChords) {
                    var mask = 0
                    for ((_, chords) in parsedMenuChords) for (c in chords) mask = mask or c.reqMods
                    mask
                }
                Group(title = "菜单按键") {
                    ToggleRow(
                        "使用 PC 虚拟键盘视图",
                        showMenuKeyboard,
                        "切换为完整 PC 键盘布局，按快捷键直接触发 2D 菜单按键",
                    ) { showMenuKeyboard = it }
                    Divider()
                    if (!showMenuKeyboard) {
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (k in nonMouseKeys) {
                                val chipShape = RoundedCornerShape(10.dp)
                                Box(
                                    modifier = Modifier
                                        .clip(chipShape)
                                        .background(CouiTheme.colorScheme.card)
                                        .border(1.dp, CouiTheme.colorScheme.outlineVariant, chipShape)
                                        .clickable {
                                            dispatch(
                                                listOf(
                                                    JSONObject()
                                                        .put("type", "key")
                                                        .put("section", k.fullSection.ifEmpty { k.section })
                                                )
                                            )
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text(text = formatMenuKeyLabel(k), kind = CouiTextKind.ItemValue)
                                }
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ModifierStrip(
                                heldMods = menuHeldMods,
                                usedMods = usedMenuMods,
                                showFnToggle = true,
                                fnVisible = menuShowFn,
                                onToggleMod = { bit -> menuHeldMods = menuHeldMods xor bit },
                                onToggleFn = { menuShowFn = !menuShowFn },
                            )
                            fun fireMenuChord(code: String) {
                                val hitActions = parsedMenuChords.mapNotNull { (k, chords) ->
                                    if (chords.any { it.matches(code, menuHeldMods) }) {
                                        JSONObject()
                                            .put("type", "key")
                                            .put("section", k.fullSection.ifEmpty { k.section })
                                    } else null
                                }
                                if (hitActions.isNotEmpty()) dispatch(hitActions)
                            }
                            if (menuShowFn) PcKeyRow(PC_FN_ROW, boundForMenuMods, ::fireMenuChord)
                            PcKeyRow(PC_NUM_ROW, boundForMenuMods, ::fireMenuChord)
                            PcKeyRow(PC_TOP_ROW, boundForMenuMods, ::fireMenuChord)
                            PcKeyRow(PC_MID_ROW, boundForMenuMods, ::fireMenuChord)
                            PcKeyRow(PC_BOT_ROW, boundForMenuMods, ::fireMenuChord)
                            PcKeyRow(PC_NAV_ROW, boundForMenuMods, ::fireMenuChord)
                        }
                    }
                }
            }

            // Quick status and controls
            Group(title = "操作与状态") {
                ActionRow(
                    "重新展开菜单",
                    if (currentFrame != null) "当前绘制 ${currentFrame.quads.size} 个图层 · 虚拟分辨率 ${activeSize.first}×${activeSize.second}" else "加载中…",
                    Glyph.Refresh,
                ) {
                    dispatch(emptyList(), 0.5f to 0.5f, autoOpen = true, reset = false)
                }
                val notes = currentFrame?.notes.orEmpty()
                if (notes.isNotEmpty()) {
                    Divider()
                    ActionRow("菜单引擎提示", notes.take(3).joinToString("；"), Glyph.Info)
                }
            }

            Footer(text = "轻点为左键，长按半秒松开为右键，拖动为左键按住移动；也可点击下方按键。变动会自动同步到该 MOD 的款式变量，无需重启游戏。")
            Spacer(Modifier.height(12.dp))
        }
    }
}
