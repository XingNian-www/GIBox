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
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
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
        val manifest: ModelManifest?,
        val variants: Variants?,
        val keySet: KeyBinds.KeySet,
    )

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var pkg: String = Control.GAMES[0]
    private var preferredMod: String? = null
    private var modLabels = KeyboardModLabels()
    private var loadedMods: List<LoadedMod> = emptyList()
    private var activeModIndex: Int = 0
    private var currentVarsByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val sessionRawByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val cycleIndicesByMod: MutableMap<String, MutableMap<String, Int>> = HashMap()
    private val activeHoldsByMod: MutableMap<String, MutableSet<String>> = HashMap()

    private var expanded = false
    private var dragging = false
    private val diagnostics = KeyboardDiagnostics()
    private val panel = KeyboardPanel.State()
    private val opacity = KeyboardSurface.Opacity()
    private var feedback = "点击按键切换款式 · 拖动左上角移动键盘"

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
        panel.dock.bind(target, worker, mainHandler) {
            if (running && expanded && !dragging && pkg == target) rebuildView()
        }
        intent?.getStringExtra(EXTRA_MOD)?.takeIf { it.isNotBlank() }?.let { preferredMod = it }
        if (rootView == null) {
            attachView()
        }
        reloadModsAsync()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        dragging = false
        clampAndReattach()
    }

    override fun onDestroy() {
        running = false
        mainHandler.removeCallbacks(refreshKeys)
        mainHandler.removeCallbacks(checkSelection)
        detachView()
        worker.shutdown()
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

    private fun selectKeyboard(hint: String) {
        if (hint.isNotEmpty() && hint != lastHint) preferredMod = null
        lastHint = hint
        val pick = preferredMod ?: hint.ifEmpty { activeMod()?.name.orEmpty() }
        activeModIndex = loadedMods.indexOfFirst { it.name == pick }.coerceAtLeast(0)
        val name = activeMod()?.name.orEmpty()
        feedback = if (name.isEmpty() || name == hint) modLabels.status(name) else "手动 · " + modLabels.title(name)
    }

    private var lastHint = ""
    private var lastSelection: Set<String>? = null
    private val checkSelection = Runnable { if (expanded) reloadModsAsync(true) }
    private val refreshKeys = Runnable {
        if (running && expanded) {
            val client = pkg
            worker.execute {
                val status = Control.keyboardStatus(client)
                mainHandler.post {
                    if (running && expanded && pkg == client && panel.syncKeys(status.keys) && !panel.settings && !dragging) rebuildView()
                }
            }
        }
    }

    private fun reloadModsAsync(onlyIfChanged: Boolean = false) {
        mainHandler.removeCallbacks(checkSelection)
        val previous = if (onlyIfChanged) lastSelection else null
        val targetPkg = pkg
        worker.execute {
            val ctl = Control.load(targetPkg)
            val selected = Control.activeMods(ctl)
            val status = Control.keyboardStatus(targetPkg)
            if (previous == selected) {
                mainHandler.post {
                    if (running && expanded && pkg == targetPkg) {
                        val hint = modLabels.match(status)
                        val changed = hint != lastHint
                        if (changed) selectKeyboard(hint)
                        if ((panel.syncKeys(status.keys) || changed) && !dragging && !panel.settings) rebuildView()
                        scheduleSelectionCheck()
                    }
                }
                return@execute
            }
            val titles = KeyboardModLabels()
            val result = runCatching {
                val labels = Labels.read(File(filesDir, "labels/library.json"))
                val allMods = Importer.list(Control.mods(filesDir), Control.models(targetPkg))
                val varsObj = ctl.optJSONObject("variables")
                val varsMap = HashMap<String, MutableMap<String, Int>>()
                val enabledList = ArrayList<LoadedMod>()
                for (m in allMods) {
                    if (!m.converted || m.model == null) continue
                    if (m.name !in selected) continue
                    val ks = KeyBinds.load(m.model, m.source)
                    if (!ks.hasKeyboardKeys()) continue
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
                    titles.add(m.name, manifest, labels[m.name])
                    enabledList.add(LoadedMod(m.name, manifest, variants, ks))
                }
                titles.finish()
                Pair(enabledList, varsMap)
            }.getOrNull()
            mainHandler.post {
                if (!running || targetPkg != pkg) return@post
                lastSelection = if (result == null) null else selected
                loadedMods = result?.first.orEmpty()
                currentVarsByMod = result?.second ?: HashMap()
                sessionRawByMod.keys.retainAll(currentVarsByMod.keys)
                cycleIndicesByMod.keys.retainAll(currentVarsByMod.keys)
                activeHoldsByMod.keys.retainAll(currentVarsByMod.keys)
                modLabels = titles
                panel.syncKeys(status.keys)
                selectKeyboard(titles.match(status))
                if (expanded) {
                    if (!dragging && !panel.settings) rebuildView()
                    scheduleSelectionCheck()
                }
            }
        }
    }

    private fun scheduleSelectionCheck() {
        mainHandler.removeCallbacks(checkSelection)
        mainHandler.postDelayed(checkSelection, 1200L)
    }

    private fun fireOverlayKey(code: String, mods: Int) {
        val m = activeMod() ?: return
        val curModelVars = currentVarsByMod.getOrPut(m.name) { LinkedHashMap() }
        val sessionRaw = sessionRawByMod.getOrPut(m.name) { LinkedHashMap() }
        val cycles = cycleIndicesByMod.getOrPut(m.name) { HashMap() }
        val holds = activeHoldsByMod.getOrPut(m.name) { HashSet() }
        val result = KeyBinds.trigger(
            m.keySet, code, mods, curModelVars, sessionRaw,
            m.variants?.values, m.variants?.defaults, cycles, holds, true,
        )
        sessionRaw.clear()
        sessionRaw.putAll(result.rawState)
        curModelVars.putAll(result.modelUpdates)
        feedback = KeyboardPanel.keyTitle(KeyBinds.KeyChord(code, mods, 0, false, ""))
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
                            Control.overlayKey(targetPkg, modelName, act, vWrite)
                        }
                    } else if (updates.isNotEmpty()) {
                        Control.overlayVariables(targetPkg, modelName, updates)
                    }
                    AppLog.info(targetPkg, "VirtualKeyboard", "overlay $modelName: ${result.summary}")
                }
            }
        }
        mainHandler.removeCallbacks(refreshKeys)
        mainHandler.postDelayed(refreshKeys, 180L)
        rebuildView()
    }

    // ---------------------------------------------------------------- Window & View Building

    private fun attachView() {
        val (sw, sh) = screenSize()
        bubbleX = sw - dp(56f)
        bubbleY = (sh * 0.28f).roundToInt()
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
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
        }

    private fun rebuildView() {
        val (sw, sh) = screenSize()
        val width = if (expanded) panel.width(this, sw) else dp(46f)
        val newView = if (expanded) buildPanelView(width) else buildBubbleView()
        if (expanded) {
            panelX = panel.dock.x(sw, width, dp(8f))
            panelY = KeyboardPanel.fit(newView, width, sh, panel.dock.y(sh, dp(36f)), dp(8f))
        }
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

    private fun buildBubbleView(): View {
        val size = dp(46f)
        val tv = KeyboardPanel.bubble(this)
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
                        loadedMods = emptyList()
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

    private fun buildPanelView(width: Int): View {
        val active = activeMod()
        panel.select(active?.name.orEmpty())
        val ui = KeyboardPanel(this, panel, width, opacity, ::rebuildView,
            { feedback = "刷新 MOD 列表"; reloadModsAsync() },
            { expanded = false; rebuildView() })
        attachDrag(ui.header)
        if (panel.settings) {
            val client = pkg
            return ui.settings(diagnostics, client, worker, mainHandler) {
                running && expanded && panel.settings && pkg == client
            }
        }
        loadedMods.forEachIndexed { index, mod ->
            ui.chip(modLabels.title(mod.name), index == activeModIndex) {
                activeModIndex = index
                preferredMod = mod.name
                feedback = modLabels.status(mod.name)
                rebuildView()
            }
        }
        val name = panel.target
        return ui.finish(feedback, active?.keySet, activeHoldsByMod[name], ::fireOverlayKey)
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
                    dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (sw, sh) = screenSize()
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    lp.x = (startX + dx).coerceIn(0, (sw - lp.width).coerceAtLeast(0))
                    lp.y = (startY + dy).coerceIn(dp(8f), (sh - (rootView?.height ?: 0) - dp(8f)).coerceAtLeast(dp(8f)))
                    runCatching { wm.updateViewLayout(rootView, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    if (ev.action == MotionEvent.ACTION_UP && (startX != lp.x || startY != lp.y)) {
                        val (sw, sh) = screenSize()
                        panel.dock.moved(lp.x, lp.y, lp.width, sw, sh)
                    }
                    rebuildView()
                    true
                }
                else -> false
            }
        }
    }
}
