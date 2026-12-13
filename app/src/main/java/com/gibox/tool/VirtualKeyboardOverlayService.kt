package com.gibox.tool

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-game floating PC virtual keyboard running strictly inside the GIBox App process.
 *
 * Security / anti-cheat isolation:
 * - Zero hooks or input injection into the game process.
 * - Uses exact WRAP_CONTENT bounds with FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL (never a full-screen touch filter).
 * - Communicates solely via control.json (polled every 100ms by the existing native runtime).
 */
class VirtualKeyboardOverlayService : Service() {

    companion object {
        private const val ACTION_START = "com.gibox.tool.VKEY_START"
        private const val ACTION_STOP = "com.gibox.tool.VKEY_STOP"
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_MOD = "mod"
        private const val CHANNEL_ID = "gibox_vkey"
        private const val NOTIF_ID = 4109

        var running by mutableStateOf(false)
            private set

        fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

        /** Silently grant SYSTEM_ALERT_WINDOW via ROOT (su appops) to bypass manual ROM settings. */
        fun grantOverlayWithRoot(context: Context): Boolean {
            if (canDrawOverlays(context)) return true
            val pkgName = context.packageName
            val cmd = "cmd appops set --uid $pkgName SYSTEM_ALERT_WINDOW allow || appops set $pkgName SYSTEM_ALERT_WINDOW allow"
            runCatching {
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val ok = proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                if (!ok) proc.destroyForcibly()
            }
            return canDrawOverlays(context)
        }

        fun requestOverlayPermission(context: Context) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }

        fun start(context: Context, pkg: String, initialMod: String? = null) {
            val intent = Intent(context, VirtualKeyboardOverlayService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PKG, pkg)
            if (!initialMod.isNullOrEmpty()) intent.putExtra(EXTRA_MOD, initialMod)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VirtualKeyboardOverlayService::class.java))
        }
    }

    private data class LoadedMod(
        val name: String,
        val label: String,
        val enabled: Boolean,
        val manifest: ModelManifest?,
        val variants: Variants?,
        val keySet: KeyBinds.KeySet,
    )

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var pkg: String = Control.GAMES[0]
    private var preferredMod: String? = null
    private var loadedMods: List<LoadedMod> = emptyList()
    private var activeModIndex: Int = 0
    private var currentVarsByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val sessionRawByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val cycleIndicesByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val activeHoldsByMod: MutableMap<String, MutableSet<String>> = HashMap()

    private var expanded = false
    private var mode = 0 // 0=Smart, 1=PC Keyboard, 2=Numpad
    private var heldMods = 0
    private var showFnRow = false
    private val opacity = KeyboardSurface.Opacity()
    private var feedback = "点亮键帽即可实时切换游戏内款式"

    private var rootView: KeyboardSurface? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var bubbleX = 16
    private var bubbleY = 220
    private var panelX = 24
    private var panelY = 120

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startInForeground()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        // A sticky restart has lost the target package. Never attach to the default game.
        val target = intent?.getStringExtra(EXTRA_PKG)
        if (target.isNullOrBlank() || !Control.supported(target) || Control.inGameKeyboard(target)) {
            stopSelf()
            return START_NOT_STICKY
        }
        pkg = target
        intent?.getStringExtra(EXTRA_MOD)?.takeIf { it.isNotBlank() }?.let { preferredMod = it }
        if (rootView == null) {
            attachView()
        }
        reloadModsAsync()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampAndReattach()
    }

    override fun onDestroy() {
        running = false
        detachView()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun startInForeground() {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "游戏内虚拟键盘", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                description = "保持游戏内悬浮 PC 虚拟键盘运行"
            }
            nm.createNotificationChannel(ch)
            val stopIntent = Intent(this, VirtualKeyboardOverlayService::class.java).setAction(ACTION_STOP)
            val stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val openPi = PendingIntent.getActivity(
                this, 2, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("GIBox 悬浮虚拟键盘已开启")
                .setContentText("游戏内点悬浮球切换 PC 按键 · 点此返回 App")
                .setContentIntent(openPi)
                .addAction(Notification.Action.Builder(null, "关闭键盘", stopPi).build())
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    private fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun activeMod(): LoadedMod? = loadedMods.getOrNull(activeModIndex)

    private fun reloadModsAsync() {
        val targetPkg = pkg
        worker.execute {
            val result = runCatching {
                val ctl = Control.load(targetPkg)
                val selected = LinkedHashSet<String>()
                val selArr = ctl.optJSONArray("selected")
                if (selArr != null) {
                    for (i in 0 until selArr.length()) selArr.optString(i).takeIf { it.isNotEmpty() }?.let(selected::add)
                }
                val labels = Labels.read(File(filesDir, "labels/library.json"))
                val allMods = Importer.list(Control.mods(filesDir), Control.models(targetPkg))
                val varsObj = ctl.optJSONObject("variables")
                val varsMap = HashMap<String, MutableMap<String, Int>>()
                val enabledList = ArrayList<LoadedMod>()
                val otherList = ArrayList<LoadedMod>()
                for (m in allMods) {
                    if (!m.converted || m.model == null) continue
                    val isEn = selected.contains(m.name)
                    if (!isEn && m.name != preferredMod) continue
                    val ks = KeyBinds.load(m.model, m.source)
                    if (ks.isEmpty()) continue
                    val manifest = runCatching { ModelManifest.read(m.model) }.getOrNull()
                    val variants = manifest?.let(Variants::fromManifest)
                    val cur = LinkedHashMap<String, Int>()
                    if (variants != null) cur.putAll(variants.defaults)
                    val mv = varsObj?.optJSONObject(m.name)
                    if (mv != null) {
                        val it = mv.keys()
                        while (it.hasNext()) {
                            val k = it.next()
                            cur[k] = mv.optInt(k, cur[k] ?: 0)
                        }
                    }
                    varsMap[m.name] = cur
                    val display = labels[m.name]?.takeIf { it.isNotBlank() } ?: m.name
                    val lm = LoadedMod(m.name, display, isEn && ctl.optBoolean("enabled", false), manifest, variants, ks)
                    if (isEn) enabledList.add(lm) else otherList.add(lm)
                }
                // Fallback: if no enabled mod has keys, also scan any converted mod with keys so the user still sees something useful.
                if (enabledList.isEmpty() && otherList.isEmpty()) {
                    for (m in allMods) {
                        if (!m.converted || m.model == null) continue
                        val ks = KeyBinds.load(m.model, m.source)
                        if (ks.isEmpty()) continue
                        val manifest = runCatching { ModelManifest.read(m.model) }.getOrNull()
                        val variants = manifest?.let(Variants::fromManifest)
                        val cur = LinkedHashMap<String, Int>()
                        if (variants != null) cur.putAll(variants.defaults)
                        varsMap[m.name] = cur
                        val display = labels[m.name]?.takeIf { it.isNotBlank() } ?: m.name
                        otherList.add(LoadedMod(m.name, display, false, manifest, variants, ks))
                        if (otherList.size >= 8) break
                    }
                }
                Pair(enabledList + otherList, varsMap)
            }.getOrNull()

            if (result != null) {
                mainHandler.post {
                    loadedMods = result.first
                    currentVarsByMod = result.second
                    val pref = preferredMod
                    if (pref != null) {
                        val idx = loadedMods.indexOfFirst { it.name == pref }
                        if (idx >= 0) activeModIndex = idx
                    }
                    if (activeModIndex >= loadedMods.size) activeModIndex = 0
                    if (expanded) rebuildView()
                }
            }
        }
    }

    private fun fireOverlayKey(code: String, mods: Int) {
        val m = activeMod() ?: return
        val curModelVars = currentVarsByMod.getOrPut(m.name) { LinkedHashMap() }
        val sessionRaw = sessionRawByMod.getOrPut(m.name) { LinkedHashMap() }
        val cycles = cycleIndicesByMod.getOrPut(m.name) { HashMap() }
        val holds = activeHoldsByMod.getOrPut(m.name) { HashSet() }
        val result = KeyBinds.trigger(
            m.keySet, code, mods, curModelVars, sessionRaw,
            m.variants?.values, m.variants?.defaults, cycles, holds, m.enabled,
        )
        sessionRaw.clear()
        sessionRaw.putAll(result.rawState)
        curModelVars.putAll(result.modelUpdates)
        feedback = result.summary
        if (result.handled()) {
            val targetPkg = pkg
            val modelName = m.name
            val updates = LinkedHashMap(result.modelUpdates)
            val actions = ArrayList(result.logicActions)
            worker.execute {
                runCatching {
                    if (actions.isNotEmpty()) {
                        actions.forEachIndexed { idx, act ->
                            val vWrite = if (idx == actions.lastIndex) updates else emptyMap()
                            Control.keyInputWithVariables(targetPkg, modelName, act.file, act.section, act.back, act.select, act.hold, vWrite)
                        }
                    } else if (updates.isNotEmpty()) {
                        Control.setVariables(targetPkg, modelName, updates)
                    }
                    AppLog.info(targetPkg, "VirtualKeyboard", "overlay $modelName: ${result.summary}")
                }
            }
        }
        rebuildView()
    }

    // ---------------------------------------------------------------- Window & View Building

    private fun attachView() {
        val (sw, sh) = screenSize()
        bubbleX = sw - dp(56f)
        bubbleY = (sh * 0.28f).roundToInt()
        panelX = dp(12f)
        panelY = dp(48f)
        rebuildView()
    }

    private fun detachView() {
        rootView?.let { runCatching { wm.removeView(it) } }
        rootView = null
        layoutParams = null
    }

    private fun clampAndReattach() {
        val (sw, sh) = screenSize()
        bubbleX = bubbleX.coerceIn(0, (sw - dp(48f)).coerceAtLeast(0))
        bubbleY = bubbleY.coerceIn(dp(24f), (sh - dp(64f)).coerceAtLeast(dp(24f)))
        panelX = panelX.coerceIn(0, (sw - dp(120f)).coerceAtLeast(0))
        panelY = panelY.coerceIn(dp(12f), (sh - dp(160f)).coerceAtLeast(dp(12f)))
        if (rootView != null) rebuildView()
    }

    private fun makeLayoutParams(x: Int, y: Int, w: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }

    private fun rebuildView() {
        val (sw, _) = screenSize()
        val newView = if (expanded) buildPanelView(sw) else buildBubbleView()
        val width = if (expanded) min(dp(470f), (sw * 0.94f).roundToInt()) else dp(46f)
        val lp = makeLayoutParams(if (expanded) panelX else bubbleX, if (expanded) panelY else bubbleY, width)
        if (!expanded) lp.height = width
        val previous = layoutParams
        val surface = rootView
        if (surface != null && previous != null) {
            surface.replace(newView, expanded, opacity)
            surface.resize(wm, previous, lp)
            return
        }
        val next = KeyboardSurface(this)
        next.replace(newView, expanded, opacity)
        runCatching { wm.addView(next, lp) }.onSuccess {
            rootView = next
            layoutParams = lp
        }.onFailure { android.util.Log.e("GIBox", "keyboard overlay mount failed", it) }
    }

    private fun roundedBg(fill: Int, stroke: Int = Color.TRANSPARENT, radiusDp: Float = 10f, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != Color.TRANSPARENT) setStroke(dp(strokeDp), stroke)
        }

    private fun buildBubbleView(): View {
        val size = dp(46f)
        val tv = TextView(this).apply {
            text = "⌨"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            background = roundedBg(Color.argb(215, 24, 28, 38), Color.argb(200, 99, 179, 237), radiusDp = 23f, strokeDp = 1.5f)
            layoutParams = ViewGroup.LayoutParams(size, size)
        }
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        tv.setOnTouchListener { _, ev ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX; downRawY = ev.rawY
                    startX = lp.x; startY = lp.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (abs(dx) > dp(5f) || abs(dy) > dp(5f)) moved = true
                    if (moved) {
                        val (sw, sh) = screenSize()
                        lp.x = (startX + dx).coerceIn(0, (sw - size).coerceAtLeast(0))
                        lp.y = (startY + dy).coerceIn(dp(16f), (sh - size - dp(16f)).coerceAtLeast(dp(16f)))
                        bubbleX = lp.x; bubbleY = lp.y
                        runCatching { wm.updateViewLayout(rootView, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expanded = true
                        reloadModsAsync()
                        rebuildView()
                    } else {
                        val (sw, _) = screenSize()
                        lp.x = if (lp.x + size / 2 < sw / 2) dp(8f) else (sw - size - dp(8f)).coerceAtLeast(0)
                        bubbleX = lp.x
                        runCatching { wm.updateViewLayout(rootView, lp) }
                    }
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun buildPanelView(screenW: Int): View {
        val accent = Color.rgb(96, 178, 255)
        val accentFill = Color.argb(72, 96, 178, 255)
        val cardBg = Color.argb(232, 18, 22, 30)
        val keyBg = Color.argb(215, 36, 42, 56)
        val borderMuted = Color.argb(120, 148, 163, 184)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(cardBg, Color.argb(160, 96, 178, 255), radiusDp = 14f, strokeDp = 1f)
            setPadding(dp(8f), dp(6f), dp(8f), dp(8f))
        }

        // 1) Draggable header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
        }
        val titleTv = TextView(this).apply {
            text = "⋮ 虚拟键盘"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(4f), dp(2f), dp(6f), dp(2f))
        }
        header.addView(titleTv)
        attachDrag(header)

        // Mode switcher pills
        listOf(0 to "智能", 1 to "键盘", 2 to "小键盘").forEach { (m, label) ->
            val on = mode == m
            header.addView(pillButton(label, on, accent, accentFill, keyBg, borderMuted) {
                mode = m
                rebuildView()
            })
        }

        // Spacer
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        header.addView(pillButton("刷", false, accent, accentFill, keyBg, borderMuted) {
            feedback = "已刷新启用 MOD 列表"
            reloadModsAsync()
        })
        header.addView(pillButton("—", false, accent, accentFill, keyBg, borderMuted) {
            expanded = false
            rebuildView()
        })
        root.addView(header)
        opacity.addSlider(root, this)

        // 2) Active MOD selector strip
        if (loadedMods.isNotEmpty()) {
            val hsv = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val modRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            loadedMods.forEachIndexed { idx, lm ->
                val sel = idx == activeModIndex
                val txt = if (lm.enabled) lm.label else "${lm.label}(未启)"
                modRow.addView(pillButton(txt, sel, accent, accentFill, keyBg, borderMuted, maxChars = 14) {
                    activeModIndex = idx
                    preferredMod = lm.name
                    heldMods = 0
                    feedback = "已切换目标：${lm.label}"
                    rebuildView()
                })
            }
            hsv.addView(modRow)
            root.addView(hsv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4f)
            })
        }

        // 3) Status feedback line
        val active = activeMod()
        val statusTv = TextView(this).apply {
            text = if (active == null) "当前没有带 PC 按键的 MOD（请先导入或启用 MOD）" else feedback
            setTextColor(Color.rgb(186, 230, 253))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = roundedBg(Color.argb(60, 56, 189, 248), Color.TRANSPARENT, radiusDp = 6f)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        }
        root.addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6f)
        })

        if (active == null) return root

        val keySet = active.keySet
        val boundForMods = keySet.boundKeysForMods(heldMods)
        val usedMods = keySet.usedModifierMask()

        when (mode) {
            0 -> {
                // Smart keycaps grid inside bounded ScrollView
                val buttons = keySet.smartButtons()
                val rawState = KeyBinds.buildRawState(
                    keySet, currentVarsByMod[active.name], sessionRawByMod[active.name],
                )
                val cycles = cycleIndicesByMod[active.name]
                val holds = activeHoldsByMod[active.name]
                val cols = if (screenW >= dp(600f)) 4 else 3
                val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                var rowLayout: LinearLayout? = null
                buttons.forEachIndexed { i, btn ->
                    if (i % cols == 0) {
                        rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        grid.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(4f)
                        })
                    }
                    val step = if (btn.primary.type == "cycle" && btn.primary.presets.isNotEmpty()) {
                        val idx = KeyBinds.currentCycleIndex(btn.primary, rawState, keySet.defaults, cycles?.get(btn.primary.stateKey()))
                        if (idx >= 0) " ${idx + 1}/${btn.primary.presets.size}" else ""
                    } else if (btn.primary.type == "hold") {
                        if (holds?.contains(btn.primary.stateKey()) == true) " [按住]" else ""
                    } else ""

                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedBg(keyBg, Color.argb(150, 96, 178, 255), radiusDp = 8f)
                        setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
                        setOnClickListener { fireOverlayKey(btn.chord.key, btn.chord.reqMods) }
                    }
                    cell.addView(TextView(this).apply {
                        text = btn.chord.label() + step
                        setTextColor(accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setTypeface(null, Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    cell.addView(TextView(this).apply {
                        text = btn.label
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    rowLayout?.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = if (i % cols == cols - 1) 0 else dp(4f)
                    })
                }
                // Fill trailing empty slots on last row for alignment
                val rem = buttons.size % cols
                if (rem != 0) {
                    repeat(cols - rem) {
                        rowLayout?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    }
                }
                val maxScrollH = dp(185f)
                val scroll = ScrollView(this).apply {
                    isVerticalScrollBarEnabled = true
                    addView(grid)
                }
                root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (buttons.size > cols * 3) height = maxScrollH
                })
            }

            1 -> {
                // Full compact PC keyboard
                root.addView(buildOverlayModRow(usedMods, showFnToggle = true, accent, accentFill, keyBg, borderMuted))
                if (showFnRow) root.addView(buildOverlayKeyRow(PC_FN_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
                root.addView(buildOverlayKeyRow(PC_NUM_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
                root.addView(buildOverlayKeyRow(PC_TOP_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
                root.addView(buildOverlayKeyRow(PC_MID_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
                root.addView(buildOverlayKeyRow(PC_BOT_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
                root.addView(buildOverlayKeyRow(PC_NAV_ROW, boundForMods, accent, accentFill, keyBg, borderMuted))
            }

            else -> {
                // Numpad + arrows
                root.addView(buildOverlayModRow(usedMods, showFnToggle = false, accent, accentFill, keyBg, borderMuted))
                for (r in PC_NUMPAD_ROWS) {
                    root.addView(buildOverlayKeyRow(r, boundForMods, accent, accentFill, keyBg, borderMuted, tall = true))
                }
            }
        }
        return root
    }

    private fun buildOverlayModRow(
        usedMods: Int,
        showFnToggle: Boolean,
        accent: Int,
        accentFill: Int,
        keyBg: Int,
        borderMuted: Int,
    ): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(KeyBinds.MOD_CTRL to "CTRL", KeyBinds.MOD_ALT to "ALT", KeyBinds.MOD_SHIFT to "SHIFT").forEach { (bit, label) ->
            val latched = (heldMods and bit) != 0
            val used = (usedMods and bit) != 0
            val tv = TextView(this).apply {
                text = if (used && !latched) "$label •" else label
                gravity = Gravity.CENTER
                setTextColor(if (latched) Color.BLACK else if (used) accent else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                background = roundedBg(
                    if (latched) accent else if (used) accentFill else keyBg,
                    if (latched || used) accent else borderMuted,
                    radiusDp = 6f,
                )
                setPadding(dp(4f), dp(5f), dp(4f), dp(5f))
                setOnClickListener {
                    heldMods = heldMods xor bit
                    rebuildView()
                }
            }
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4f)
            })
        }
        if (showFnToggle) {
            val fnTv = TextView(this).apply {
                text = "F1-12"
                gravity = Gravity.CENTER
                setTextColor(if (showFnRow) accent else Color.LTGRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                background = roundedBg(if (showFnRow) accentFill else keyBg, if (showFnRow) accent else borderMuted, radiusDp = 6f)
                setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
                setOnClickListener {
                    showFnRow = !showFnRow
                    rebuildView()
                }
            }
            row.addView(fnTv)
        }
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4f)
        }
        return row
    }

    private fun buildOverlayKeyRow(
        keys: List<String>,
        bound: Set<String>,
        accent: Int,
        accentFill: Int,
        keyBg: Int,
        borderMuted: Int,
        tall: Boolean = false,
    ): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keys.forEachIndexed { idx, code ->
            val hit = bound.contains(code)
            val tv = TextView(this).apply {
                text = KeyBinds.KeyChord.prettyKey(code).replace("NUM ", "N")
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(if (hit) accent else Color.argb(200, 226, 232, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (code.length > 3 && !tall) 9f else 11f)
                setTypeface(null, if (hit) Typeface.BOLD else Typeface.NORMAL)
                background = roundedBg(if (hit) accentFill else keyBg, if (hit) accent else borderMuted, radiusDp = 6f)
                setPadding(dp(1f), dp(if (tall) 8f else 6f), dp(1f), dp(if (tall) 8f else 6f))
                setOnClickListener { fireOverlayKey(code, heldMods) }
            }
            val w = if (code == "SPACE") 1.8f else if (code.length > 3 && !tall) 1.25f else 1f
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                if (idx < keys.lastIndex) marginEnd = dp(3f)
            })
        }
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(3f)
        }
        return row
    }

    private fun pillButton(
        text: String,
        active: Boolean,
        accent: Int,
        accentFill: Int,
        idleBg: Int,
        border: Int,
        maxChars: Int = 0,
        onClick: () -> Unit,
    ): TextView {
        val shown = if (maxChars > 0 && text.length > maxChars) text.take(maxChars - 1) + "…" else text
        return TextView(this).apply {
            this.text = shown
            gravity = Gravity.CENTER
            setTextColor(if (active) accent else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            background = roundedBg(if (active) accentFill else idleBg, if (active) accent else border, radiusDp = 7f)
            setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4f)
            }
        }
    }

    private fun attachDrag(handle: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, ev ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX; downRawY = ev.rawY
                    startX = lp.x; startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (sw, sh) = screenSize()
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    lp.x = (startX + dx).coerceIn(0, (sw - dp(80f)).coerceAtLeast(0))
                    lp.y = (startY + dy).coerceIn(dp(8f), (sh - dp(80f)).coerceAtLeast(dp(8f)))
                    panelX = lp.x; panelY = lp.y
                    runCatching { wm.updateViewLayout(rootView, lp) }
                    true
                }
                else -> false
            }
        }
    }
}
