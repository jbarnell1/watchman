package app.watchman.android.capture

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.BatteryManager
import android.os.Handler
import android.os.Build
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import app.watchman.android.core.AppState
import app.watchman.android.core.Coverage
import app.watchman.android.core.Decision
import app.watchman.android.core.Finding
import app.watchman.android.core.Iso
import app.watchman.android.core.JudgeTally
import app.watchman.android.core.LookPlan
import app.watchman.android.core.SecureApps
import app.watchman.android.core.RegionTracker
import app.watchman.android.core.WatchLevel
import app.watchman.android.core.Metrics
import app.watchman.android.core.MetricsLog
import app.watchman.android.core.OnnxScorer
import app.watchman.android.core.PassPlan
import app.watchman.android.core.Pipeline
import app.watchman.android.core.Policy
import app.watchman.android.core.Power
import app.watchman.android.core.PowerBudget
import app.watchman.android.core.Region
import app.watchman.android.core.SwitcherMatch
import app.watchman.android.core.WatchmanEvent
import app.watchman.android.access.WatchAccessibilityService
import app.watchman.android.overlay.BlockActivity
import app.watchman.android.overlay.OverlayManager
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Looks at the screen through the accessibility service's own screenshot API (ADR-026): no
 * MediaProjection. Region passes on Android 14 and later screenshot only the app window in front,
 * which does not contain Watchman's overlay, so a covered picture is still seen under its patch
 * and the patch follows it or drops when it leaves (ADR-026 addendum); the whole-screen tick takes
 * the full display so the notification shade and picture-in-picture are judged too. Before that:
 * MediaProjection, so no recording indicator, no collapsed notifications and no consent dialog
 * after every restart. Frames are pulled, never streamed: one screenshot when there is a reason, a
 * region pass from the accessibility tree (coalesced) or the whole-screen tick. Android rate-limits
 * the API, so a frame younger than [MIN_FRAME_AGE_MS] is reused. A power budget stretches the tick
 * and drops the on-device detector as the battery falls; the ask band (ADR-022) sends the doubt to
 * the server instead. On battery a still screen is looked at less often and a video that fills the
 * screen is not judged twice (ADR-063, [LookPlan]). Lives as long as the accessibility service does.
 */
/** A frame and where its top-left sits on the screen; [window] is true when it is one app window. */
class Shot(val bitmap: Bitmap, val dx: Int, val dy: Int, val window: Boolean)

class ScreenWatcher(private val service: WatchAccessibilityService) {
    companion object {
        private const val TAG = "ScreenWatcher"
        const val REGION_COALESCE_MS = 400L
        /** A list counts as still moving until this long after its last scroll event (ADR-045). */
        const val SCROLL_SETTLE_MS = 150L
        const val MIN_FRAME_AGE_MS = 1000L
        /** How long a whole-screen check waits for the system's screenshot before moving on. */
        const val SCREENSHOT_TIMEOUT_MS = 5_000L
        /** Strict mode reads the screen at most this often between passes. */
        const val STRICT_READ_MS = 150L
        /** An empty picture is looked at once more after this long: it was probably still loading. */
        const val LOADING_MS = 1_000L
        /** Empty places smaller than this are spacers, not pictures on their way. */
        const val LOADING_MIN_SIDE = 100
        /** An app not watched may be sliding over the screen this long before or after Android says so. */
        const val PRIVATE_BEFORE_MS = 2_000L
        /** Android refuses two screenshots of one window within a third of a second. */
        const val WINDOW_RETRY_MS = 400L
        const val PRIVATE_AFTER_MS = 1_200L
        const val POWER_AGE_MS = 10_000L
        const val SWITCHER_MS = 15 * 60 * 1000L
        @Volatile var instance: ScreenWatcher? = null
        @Volatile var lastError: String? = null
        @Volatile var avgClassifyMs: Double = 0.0
        @Volatile var provider: String? = null
        /** The power budget in force, for the status page. */
        @Volatile var budget: String = "not started"
        /** Frames taken, screens judged and skipped, crops asked of the server. */
        @Volatile var work: String? = null
        val running: Boolean get() = instance != null
    }

    private val state: AppState = AppState.get(service)
    private val thread = HandlerThread("watchman-screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor: Executor = Executor { handler.post(it) }
    private val asker = Executors.newSingleThreadExecutor()
    private val overlay = OverlayManager(service)
    private var scorer: OnnxScorer? = null
    private var pipeline: Pipeline? = null
    private var loadedModels: String? = null
    private var latest: Bitmap? = null
    private var latestAt = 0L
    private var latestWindow: Shot? = null
    private var latestWindowAt = 0L
    private var latestWindowId = -1
    private var frameSeq = 0L
    private var judgedSeq = -1L
    private var screenOff = false
    private var screensExamined = 0
    private var screensSkipped = 0
    private var framesTaken = 0
    private var asked = 0
    private val looks = LookPlan()
    private var lastLookAt = 0L
    private val tracker = RegionTracker()
    /** Apps with covered pictures recently, by the name the switcher shows, and when (ADR-033). */
    private val coveredApps = HashMap<String, Long>()
    @Volatile private var lastCoveredAt = 0L
    /** The pictures the app last reported; the timed tick re-checks them so patches stay put. */
    private var lastRegions: Triple<String, String?, List<RegionTracker.Region>>? = null
    private var regionPassScheduled = false
    private val recentHashes = HashMap<String, Long>()
    private var stopped = false
    // ADR-025: every step is timed into the shared tallies; a minute goes to the log and Logcat.
    private val metrics = Metrics.shared
    private val log = MetricsLog(java.io.File(service.filesDir, "metrics.jsonl"))
    private val flush = object : Runnable {
        override fun run() {
            if (stopped) return
            countCpu()
            val m = metrics.takeMinute()
            if (!m.isEmpty) log.append(mapOf("t" to Iso.now(), "kind" to "minute") + m.toMap())
            handler.postDelayed(this, 60_000)
        }
    }

    private var cpuSeen = android.os.Process.getElapsedCpuTime()

    /** All CPU time the app used, so the Devices page shows what the timings above do not cover (ADR-063). */
    private fun countCpu() {
        val now = android.os.Process.getElapsedCpuTime()
        metrics.count("cpu_ms", now - cpuSeen)
        if (!power().plugged) metrics.count("cpu_on_battery_ms", now - cpuSeen)
        cpuSeen = now
    }

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> handler.post { screenOff = true; overlay.clear(); SecureApps.shared.clear() }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> handler.post { screenOff = false; looks.restart(); scheduleTick(0) }
            }
        }
    }

    init {
        instance = this
        service.registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        // Posted, not called: `tick` is declared further down, so during construction it is still
        // null and a direct call would post an empty message. Until 2026-11-02 the first check only
        // ran once something else (screen on, an app switch) scheduled it, so a service rebind with
        // the screen on and one app in front left the phone unwatched (ADR-039).
        handler.post { scheduleTick(0) }
        handler.postDelayed(flush, 60_000)
    }

    private fun ensureModels(): Boolean {
        // Another model than the loaded one means loading again.
        val wanted = "${state.classifier?.sha256} ${state.detector?.sha256}"
        if (pipeline != null && wanted == loadedModels) return true
        scorer?.close()
        scorer = null
        pipeline = null
        loadedModels = wanted
        val classifier = state.classifier ?: return false
        if (!state.classifierFile(service).exists()) return false
        return try {
            val s = OnnxScorer(classifier, state.classifierFile(service).absolutePath, state.detector, state.detectorFile(service)?.absolutePath, metrics)
            scorer = s
            pipeline = Pipeline(s, metrics = metrics)
            provider = s.provider
            lastError = null
            Log.i(TAG, "models loaded on ${s.provider}")
            true
        } catch (e: Exception) {
            lastError = e.message
            Log.w(TAG, "models", e)
            false
        }
    }

    private var lastPower: Power? = null
    private var lastPowerAt = 0L

    /** The battery state, asked of the system at most every [POWER_AGE_MS]. */
    private fun power(): Power {
        val now = android.os.SystemClock.elapsedRealtime()
        lastPower?.let { if (now - lastPowerAt < POWER_AGE_MS) return it }
        return readPower().also { lastPower = it; lastPowerAt = now }
    }

    private fun readPower(): Power {
        val i = service.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Power(plugged = true, batteryPct = 100)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return Power(plugged, if (scale > 0) level * 100 / scale else 100)
    }

    /**
     * One screenshot, then [then] with the frame on the watcher thread. A frame younger than
     * [MIN_FRAME_AGE_MS] is reused (Android refuses screenshots taken too close together); a
     * secure window (banking, DRM) yields no frame and nothing runs.
     */
    private fun takeDisplay(then: (Bitmap?) -> Unit) {
        val now = System.currentTimeMillis()
        val have = latest
        if (have != null && now - latestAt < MIN_FRAME_AGE_MS) { metrics.count("frames_reused"); then(have); return }
        // Never a picture of an app that is not watched, also when it is only beside or behind another
        // app (ADR-064). Before Android 14 one app's window cannot be captured alone, so a split
        // screen is captured there and the excluded app painted out of it.
        val sight = service.sight()
        if (sight.launcher || (sight.excluded.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            metrics.count("captures_not_taken"); then(null); return
        }
        val asked = System.nanoTime()
        service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                metrics.time("screenshot_ms", (System.nanoTime() - asked) / 1_000_000.0)
                val copyStart = System.nanoTime()
                val copy = softwareCopy(result, sight.excluded)
                if (copy == null) { then(latest); return }
                metrics.time("copy_ms", (System.nanoTime() - copyStart) / 1_000_000.0)
                metrics.count("frames")
                SecureApps.shared.clear()
                val keep = {
                    latest?.recycle()
                    latest = copy
                    latestAt = System.currentTimeMillis()
                    frameSeq++
                    framesTaken++
                    then(copy)
                }
                hold(copy) { ok -> if (ok) keep() else then(null) }
            }

            override fun onFailure(errorCode: Int) {
                when (errorCode) {
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> { metrics.count("frames_too_soon"); then(latest) }
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> { secureWindow(); then(null) }
                    else -> { metrics.count("screenshot_errors"); lastError = "screenshot error $errorCode"; then(null) }
                }
            }
        })
    }

    /**
     * Run [then] with whether [copy] may be used. An opening or closing app is drawn by the system at a
     * size no window reports, and a screenshot may already be on its way when an app opens. So with
     * apps the household does not watch, hold the picture a moment, unread, and throw it away if one of
     * them was moving around it (ADR-064).
     */
    private fun hold(copy: Bitmap, then: (Boolean) -> Unit) {
        if (!service.hasExempt()) { then(true); return }
        val takenAt = android.os.SystemClock.uptimeMillis()
        val before = service.sight().excluded
        // Several looks, so a switcher opened and closed again within the hold is seen too.
        fun check() {
            if (stopped) { copy.recycle(); return }
            val now = service.sight()
            if (service.privateMovedAt > takenAt - PRIVATE_BEFORE_MS || now.launcher || now.excluded != before) {
                metrics.count("captures_thrown_away")
                copy.recycle()
                then(false)
                scheduleTick(PRIVATE_BEFORE_MS)
            } else if (android.os.SystemClock.uptimeMillis() - takenAt >= PRIVATE_AFTER_MS) then(true)
            else handler.postDelayed({ check() }, PRIVATE_AFTER_MS / 5)
        }
        check()
    }

    /** The screenshot as a bitmap the models can read, with [paintOut] (screen places) painted grey. */
    private fun softwareCopy(result: AccessibilityService.ScreenshotResult, paintOut: List<Rect> = emptyList()): Bitmap? {
        val hw = result.hardwareBuffer
        val areas = if (paintOut.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) paintOut else paintOut + service.sight().excluded
        val wrapped = Bitmap.wrapHardwareBuffer(hw, result.colorSpace)
        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, areas.isNotEmpty())
        wrapped?.recycle()
        hw.close()
        if (copy != null && areas.isNotEmpty()) {
            val canvas = android.graphics.Canvas(copy)
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.GRAY }
            for (a in areas) canvas.drawRect(a, paint)
        }
        return copy
    }

    /**
     * A screenshot-blocking (FLAG_SECURE) window is in front. Not covered or blocked: banking and
     * similar apps need it. Its time goes to the heartbeat's `secure_apps` instead.
     */
    private fun secureWindow() {
        metrics.count("secure_windows")
        SecureApps.shared.seen(app.watchman.android.access.WatchAccessibilityService.foregroundPackage)
    }

    /** The active application window, or null (Android before 14, or nothing suitable in front). */
    private fun activeAppWindow(): AccessibilityWindowInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val apps = try { service.windows } catch (_: Exception) { emptyList() }
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        return apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused } ?: apps.maxByOrNull {
            val r = Rect(); it.getBoundsInScreen(r); r.width() * r.height()
        }
    }

    /**
     * A screenshot of the app window in front, without Watchman's overlay in it (API 34+). Falls back
     * to the display when there is no window API or no suitable window, or when the window refused.
     */
    private fun takeAppWindow(then: (Shot?) -> Unit) {
        val win = activeAppWindow()
        if (win == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            takeDisplay { b -> then(b?.let { Shot(it, 0, 0, window = false) }) }
            return
        }
        takeWindow(win, then = then)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun takeWindow(win: AccessibilityWindowInfo, again: Boolean = true, then: (Shot?) -> Unit) {
        val bounds = Rect().also { win.getBoundsInScreen(it) }
        val have = latestWindow
        if (have != null && latestWindowId == win.id && have.dx == bounds.left && have.dy == bounds.top && System.currentTimeMillis() - latestWindowAt < MIN_FRAME_AGE_MS) {
            metrics.count("window_frames_reused"); then(have); return
        }
        // The launcher's own window can hold an excluded app's thumbnail or widget; every other window
        // holds one app only, and an excluded app's window is never asked for (ADR-064).
        val pkg = win.root?.packageName?.toString()
        val launcher = service.hasExempt() && pkg == service.launcherPackage()
        if (service.isExempt(pkg) || (launcher && service.sight().launcher)) { metrics.count("captures_not_taken"); then(null); return }
        val asked = System.nanoTime()
        service.takeScreenshotOfWindow(win.id, executor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                metrics.time("window_screenshot_ms", (System.nanoTime() - asked) / 1_000_000.0)
                val copyStart = System.nanoTime()
                val copy = softwareCopy(result)
                metrics.time("window_copy_ms", (System.nanoTime() - copyStart) / 1_000_000.0)
                if (copy == null) { takeDisplay { b -> then(b?.let { Shot(it, 0, 0, window = false) }) }; return }
                val keep = {
                    metrics.count("window_frames")
                    SecureApps.shared.clear()
                    latestWindow?.bitmap?.recycle()
                    val shot = Shot(copy, bounds.left, bounds.top, window = true)
                    latestWindow = shot
                    latestWindowId = win.id
                    latestWindowAt = System.currentTimeMillis()
                    framesTaken++
                    then(shot)
                }
                if (launcher) hold(copy) { ok -> if (ok) keep() else then(null) } else keep()
            }

            override fun onFailure(errorCode: Int) {
                when (errorCode) {
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> { secureWindow(); then(null) }
                    // A display shot would be held before it is read (see [hold]), and by then our own
                    // patches in it are not the ones on screen: a blur was taken for the picture under it.
                    else -> if (again && service.hasExempt()) {
                        metrics.count("window_screenshot_retries")
                        handler.postDelayed({ if (stopped) then(null) else takeWindow(win, again = false, then) }, WINDOW_RETRY_MS)
                    } else {
                        metrics.count("window_screenshot_fallbacks")
                        takeDisplay { b -> then(b?.let { Shot(it, 0, 0, window = false) }) }
                    }
                }
            }
        })
    }

    private val tick = Runnable { wholeScreenTick() }

    private fun scheduleTick(delayMs: Long) {
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    /** The whole-screen pass, at the policy's interval stretched by the power budget, only when the screen changed. */
    private fun wholeScreenTick() {
        if (stopped) return
        // No policy fetched yet means the built-in defaults, never no protection.
        val policy = state.effectivePolicy
        // Screen time nothing is meant to judge, so the server does not take it for a stalled watcher.
        JudgeTally.shared.unwatched(JudgeTally.PAUSED, policy.isPaused())
        // Beside an app that is not watched, the other apps on screen still are: each by its own window.
        val sight = service.sight()
        val beside = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sight.excluded.isNotEmpty()) sight.others else emptyList()
        JudgeTally.shared.unwatched(JudgeTally.EXEMPT, beside.isEmpty() &&
            (sight.launcher || policy.exemptApps?.contains(app.watchman.android.access.WatchAccessibilityService.foregroundPackage) == true))
        if (!ensureModels()) { scheduleTick(30_000); return }
        val p = power()
        budget = PowerBudget.describe(p)
        val front = app.watchman.android.access.WatchAccessibilityService.foregroundPackage
        val level = policy.levelOf(front)
        // A checked app gets one whole-screen look per checked interval and no per-picture passes (ADR-037).
        val baseS = if (level == WatchLevel.CHECKED) (policy.checkedIntervalS ?: 60) else policy.wholeScreenIntervalS
        val interval = baseS * 1000L * PowerBudget.intervalMultiplier(p)
        if (level == WatchLevel.CHECKED) metrics.count("checked_ticks")
        when {
            policy.isPaused() -> { overlay.clear(); scheduleTick(interval) }
            screenOff -> scheduleTick(interval)
            beside.isNotEmpty() -> {
                scheduleTick(interval)
                lookAtWindows(beside, p, policy)
            }
            policy.exemptApps?.contains(app.watchman.android.access.WatchAccessibilityService.foregroundPackage) == true -> {
                metrics.count("exempt_ticks")
                overlay.clear()
                scheduleTick(interval)
            }
            else -> {
                // Book the next check before asking for a screenshot: if the system never calls back,
                // the chain still continues instead of stopping for good (ADR-039).
                scheduleTick(interval + SCREENSHOT_TIMEOUT_MS)
                lastLookAt = android.os.SystemClock.uptimeMillis()
                val known = lastRegions?.takeIf { level == WatchLevel.REALTIME && it.first == front }
                val moving = known != null && tracker.moving(known.third)
                // The video is judged by the re-check below, at its own size; the rest of the screen every few ticks.
                val videoShare = known?.third?.filter { it.video }?.maxOfOrNull { it.area }?.let { it / screenArea() } ?: 0.0
                if (!looks.wholeDue(p.plugged, videoShare)) {
                    metrics.count("whole_skipped_video")
                    known?.let { (lp, lu, lr) -> regionPass(lp, lu, lr, recheck = true) }
                    scheduleTick(interval)
                    return
                }
                looks.starting()
                val clear = !overlay.covering()
                takeDisplay { frame ->
                    if (frame != null && frameSeq != judgedSeq) {
                        judgedSeq = frameSeq
                        screensExamined++
                        metrics.count("screens_judged")
                        judge(Shot(frame, 0, 0, window = false), listOf(Rect(0, 0, frame.width, frame.height)),
                            app.watchman.android.access.WatchAccessibilityService.foregroundPackage,
                            app.watchman.android.access.WatchAccessibilityService.lastUrl, p, policy) { _, hash -> looks.looked(hash) }
                    } else {
                        screensSkipped++
                        metrics.count("screens_unchanged")
                    }
                    // A still screen sends no accessibility events, so nothing else would keep its patches
                    // fresh: re-check the pictures the app last reported (cache hits, a hash each). With
                    // nothing covered and nothing changed for two looks there is nothing to keep fresh.
                    if (known != null) {
                        if (!p.plugged && looks.still && !moving && !overlay.covering()) metrics.count("rechecks_skipped")
                        else regionPass(known.first, known.second, known.third, recheck = true,
                            // With nothing covered, the frame just taken shows every picture: no second screenshot.
                            taken = frame?.takeIf { clear }?.let { Shot(it, 0, 0, window = false) })
                    }
                    updateWork()
                    val stretch = looks.stretch(p.plugged, moving)
                    if (stretch > 1) metrics.count("looks_stretched")
                    scheduleTick(interval * stretch)
                }
            }
        }
    }

    /** Judge each of these app windows as a whole, one after the other. */
    private fun lookAtWindows(windows: List<Pair<AccessibilityWindowInfo, String>>, p: Power, policy: Policy) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val (win, pkg) = windows.firstOrNull() ?: return
        takeWindow(win) { shot ->
            if (shot != null && shot.window) {
                screensExamined++
                metrics.count("windows_judged")
                judge(shot, listOf(Rect(shot.dx, shot.dy, shot.dx + shot.bitmap.width, shot.dy + shot.bitmap.height)), pkg, null, p, policy)
                updateWork()
            }
            lookAtWindows(windows.drop(1), p, policy)
        }
    }

    private fun screenArea(): Double = service.resources.displayMetrics.let { it.widthPixels.toDouble() * it.heightPixels }

    /** Something on screen may have changed, in the app or over it: a look that was put off is due again. */
    fun screenChanged() {
        if (!looks.changed()) return
        handler.post {
            val policy = state.effectivePolicy
            val baseS = if (policy.levelOf(WatchAccessibilityService.foregroundPackage) == WatchLevel.CHECKED) (policy.checkedIntervalS ?: 60) else policy.wholeScreenIntervalS
            val due = lastLookAt + baseS * 1000L * PowerBudget.intervalMultiplier(power())
            scheduleTick(maxOf(0L, due - android.os.SystemClock.uptimeMillis()))
        }
    }

    @Volatile private var changeNoted = false

    /**
     * The accessibility service saw [pkg] change. The pictures are read when the pass runs, once per
     * [REGION_COALESCE_MS], however many changes came in (ADR-063).
     */
    fun changed(pkg: String) {
        screenChanged()
        if (changeNoted) return
        changeNoted = true
        handler.post {
            changeNoted = false
            if (state.effectivePolicy.levelOf(pkg) == WatchLevel.CHECKED) { metrics.count("checked_skips"); return@post }
            coverNew()
            schedulePass(REGION_COALESCE_MS)
        }
    }

    private var strictReadAt = 0L
    private var strictScheduled = false

    /**
     * Strict mode in risky apps: new pictures are covered now, from their position alone, and the
     * region pass that follows lifts the ones judged safe (ADR-040). Not while a list is moving: the
     * next scroll event would lift the cover again (ADR-045).
     */
    private fun coverNew() {
        val policy = state.effectivePolicy
        if (scrolling() || !policy.strictMode || policy.coverOnDevice == false ||
            WatchAccessibilityService.foregroundPackage !in policy.riskyApps) return
        val wait = strictReadAt + STRICT_READ_MS - android.os.SystemClock.uptimeMillis()
        if (wait > 0) {
            if (!strictScheduled) {
                strictScheduled = true
                handler.postDelayed({ strictScheduled = false; if (!stopped) coverNew() }, wait)
            }
            return
        }
        strictReadAt = android.os.SystemClock.uptimeMillis()
        val seen = service.readPictures()?.takeIf { it.pkg in policy.riskyApps } ?: return
        val fresh = tracker.fresh(seen.regions)
        if (fresh.isNotEmpty()) {
            metrics.count("strict_covers", fresh.size.toLong())
            overlay.coverPending(fresh.map { rectOf(it) })
        }
    }

    private fun schedulePass(delayMs: Long) {
        if (regionPassScheduled) return
        regionPassScheduled = true
        handler.postDelayed(object : Runnable {
            override fun run() {
                // A pass while the list moves would cover where pictures were: wait until it settles.
                val wait = scrollSettlesAt - android.os.SystemClock.uptimeMillis()
                if (wait > 0) { handler.postDelayed(this, wait); return }
                regionPassScheduled = false
                if (stopped || screenOff || state.effectivePolicy.isPaused()) return
                val seen = service.readPictures() ?: return
                if (seen.regions.isEmpty() || state.effectivePolicy.levelOf(seen.pkg) == WatchLevel.CHECKED) return
                lastRegions = Triple(seen.pkg, seen.url, seen.regions)
                // A screenshot older than the change cannot show it, so wait for the next one instead of
                // judging the last one again. A change meanwhile schedules its own pass, which reads the
                // pictures again and goes sooner if one is new (ADR-063).
                handler.removeCallbacks(latePass)
                val gap = passes.gapMs(power().plugged, seen.pkg in state.effectivePolicy.riskyApps,
                    newPicture = tracker.fresh(seen.regions).isNotEmpty())
                val early = (maxOf(latestWindowAt, passShotAt) + gap - System.currentTimeMillis()).coerceAtMost(gap)
                if (early > 0) { metrics.count("passes_put_off"); handler.postDelayed(latePass, early); return }
                regionPass(seen.pkg, seen.url, seen.regions)
            }
        }, delayMs)
    }

    private val passes = PassPlan()
    private var passShotAt = 0L
    private val latePass = Runnable { schedulePass(0) }

    /** Places that were empty when last looked at and have had their second look. */
    private val loading = HashSet<Rect>()

    /**
     * A picture that is still loading is an empty place, and an app does not always say when it
     * arrives. Look once more at places that were not empty before.
     */
    private fun lookAgainAtEmpty(blanks: List<Rect>) {
        if (loading.size > 500) loading.clear()
        if (blanks.count { minOf(it.width(), it.height()) >= LOADING_MIN_SIDE && loading.add(it) } > 0) { metrics.count("loading_passes"); schedulePass(LOADING_MS) }
    }

    /**
     * The person says something on screen should have been covered (ADR-043). Score the whole
     * screen and every reported picture now and send the numbers as a `miss_reported` event: no
     * image. Returns at once; [done] runs on this watcher's thread with how many regions were scored.
     */
    fun reportMiss(done: (Int) -> Unit) {
        handler.post {
            val policy = state.effectivePolicy
            if (!ensureModels()) { done(-1); return@post }
            val pipe = pipeline ?: run { done(-1); return@post }
            val front = app.watchman.android.access.WatchAccessibilityService.foregroundPackage
            takeDisplay { frame ->
                if (frame == null) { done(-1); return@takeDisplay }
                val whole = Rect(0, 0, frame.width, frame.height)
                val pictures = lastRegions?.takeIf { it.first == front }?.third.orEmpty()
                    .map { rectOf(it) }.filter { Rect(it).intersect(whole) }
                val scored = pipe.scoreAll(frame, listOf(whole) + pictures, PowerBudget.detectorAllowed(power()), policy.explicitLabels)
                metrics.count("misses_reported")
                state.record(WatchmanEvent(
                    type = "miss_reported", occurredAt = Iso.now(), app = front,
                    url = app.watchman.android.access.WatchAccessibilityService.lastUrl,
                    detail = mapOf("regions" to scored, "level" to policy.levelOf(front).name.lowercase(),
                        "thresholds" to policy.thresholds),
                ), null)
                done(scored.size)
            }
        }
    }

    /** A new app came to the front: look at it now instead of at the next tick, whatever its level. */
    fun foregroundChanged() {
        SecureApps.shared.clear()
        looks.restart()
        handler.post { loading.clear(); passes.restart(); scheduleTick(0) }
    }

    @Volatile private var scrollSettlesAt = 0L

    private fun scrolling() = android.os.SystemClock.uptimeMillis() < scrollSettlesAt

    /**
     * The page scrolled by (dx, dy) inside [area]; [known] is false when the app did not say how
     * far. Blurs move with it when the household chose follow_scroll (ADR-042); otherwise they lift
     * and the region pass waits for the list to settle before covering again (ADR-045).
     */
    fun scrolled(dx: Int, dy: Int, known: Boolean, area: Rect?) {
        val follow = state.policy?.followScroll == true
        if (!overlay.scrolled(dx, dy, known, area, follow)) scrollSettlesAt = android.os.SystemClock.uptimeMillis() + SCROLL_SETTLE_MS
        if (!known) return
        // The pictures the timed tick re-checks moved too.
        lastRegions = lastRegions?.let { (p, u, r) ->
            Triple(p, u, r.map { g ->
                if (area == null || Rect.intersects(area, rectOf(g))) g.copy(left = g.left - dx, top = g.top - dy, right = g.right - dx, bottom = g.bottom - dy) else g
            })
        }
    }

    /** Judge the pictures the app reports. Cached pictures cost a hash, so re-checking is cheap. */
    private fun rectOf(g: RegionTracker.Region) = Rect(g.left, g.top, g.right, g.bottom)

    private fun regionPass(p: String, u: String?, tracked: List<RegionTracker.Region>, recheck: Boolean = false, taken: Shot? = null) {
        val policy = state.effectivePolicy
        if (stopped || screenOff || policy.isPaused() || !ensureModels()) return
        // Videos and live pictures are judged at the video cadence; pictures inside a video are
        // judged as part of it (ADR-038). Held ones keep their patches until their turn.
        val cadence = policy.wholeScreenIntervalS * 1000L * PowerBudget.intervalMultiplier(power())
        val plan = tracker.plan(tracked, cadence)
        if (plan.insideVideo > 0) metrics.count("regions_inside_video", plan.insideVideo.toLong())
        if (plan.held.isNotEmpty()) metrics.count("regions_held_live", plan.held.size.toLong())
        val videos = tracked.count { it.video }
        if (videos > 0) metrics.count("video_regions", videos.toLong())
        val keep = plan.held.map { rectOf(it) }
        if (keep.isNotEmpty()) overlay.refreshIfCovered(keep)
        if (plan.judge.isEmpty()) { metrics.count("region_passes_skipped"); return }
        val r = plan.judge.map { rectOf(it) }
        val keys = plan.judge.associate { rectOf(it) to it.key }
        if (taken == null && p == service.launcherPackage() && service.hasExempt() &&
            android.os.SystemClock.uptimeMillis() - service.privateMovedAt < PRIVATE_BEFORE_MS) { schedulePass(PRIVATE_BEFORE_MS); return }
        val take: ((Shot?) -> Unit) -> Unit = if (taken != null) { then -> then(taken) } else ::takeAppWindow
        take { shot ->
            if (shot == null) return@take
            metrics.count(if (recheck) "region_rechecks" else "region_passes")
            if (taken == null) passShotAt = System.currentTimeMillis()
            var changed = false
            // A display shot contains our own patches: a picture under a patch cannot be seen,
            // so its patch is kept while the picture's rectangle is still on screen.
            val todo = if (shot.window) r else {
                val held = overlay.refreshIfCovered(r)
                metrics.count("patches_held_blind", held.size.toLong())
                r.filter { it !in held }
            }
            judge(shot, todo, p, u, power(), policy, replace = shot.window, keep = keep) { screenRect, hash ->
                keys[screenRect]?.let { if (tracker.judged(it, hash)) changed = true }
            }
            if (!recheck || changed) passes.passed(changed)
            if (!recheck) pipeline?.blanks?.map { b -> Rect(b).apply { offset(shot.dx, shot.dy) } }?.let { lookAgainAtEmpty(it) }
            updateWork()
        }
    }

    private fun judge(shot: Shot, screenRegions: List<Rect>, pkg: String, url: String?, p: Power, policy: Policy,
                      replace: Boolean = false, keep: Collection<Rect> = emptyList(),
                      hashed: ((Rect, String) -> Unit)? = null) {
        val pipe = pipeline ?: return
        val frame = shot.bitmap
        val whole = Rect(0, 0, frame.width, frame.height)
        // Screen rectangles into the shot's own coordinates; ones outside the window are not ours to judge.
        val regions = screenRegions.mapNotNull { s ->
            val r = Rect(s).apply { offset(-shot.dx, -shot.dy) }
            if (r.intersect(whole)) r else null
        }
        if (regions.isEmpty()) return
        // A model runs on this frame: the heartbeat's `judge` counts it.
        JudgeTally.shared.judged()
        if (!p.plugged) metrics.count("judged_on_battery")
        val coverOnDevice = policy.coverOnDevice != false
        val started = System.nanoTime()
        var first = true
        // Each cover goes up the moment it is decided instead of after the whole frame (ADR-034).
        val early: ((Finding) -> Unit)? = if (!coverOnDevice) null else { f ->
            if (f.decision == Decision.COVER) {
                if (first) { metrics.time("first_cover_ms", (System.nanoTime() - started) / 1_000_000.0); first = false }
                overlay.cover(listOf(Rect(f.region).apply { offset(shot.dx, shot.dy) } to f), frame, shot.dx, shot.dy)
            }
        }
        val findings = metrics.timed("judge_ms") {
            pipe.judge(frame, regions, policy.thresholds, policy.knownBadHashes, policy.explicitLabels,
                coverOnDevice = coverOnDevice, askServer = policy.askServer != false,
                useDetector = PowerBudget.detectorAllowed(p), onFinding = early,
                onHashed = hashed?.let { h -> { r: Rect, hash: String -> h(Rect(r).apply { offset(shot.dx, shot.dy) }, hash) } })
        }
        metrics.count("findings", findings.size.toLong())
        // Findings back to screen coordinates for the overlay and the events.
        val onScreen = findings.map { it.copy(region = Rect(it.region).apply { offset(shot.dx, shot.dy) }) }
        apply(onScreen, pkg, url, shot, replace, keep)
    }

    /** Did anything get covered recently enough for the app switcher to show it? */
    fun coveredLately(): Boolean = System.currentTimeMillis() - lastCoveredAt < SWITCHER_MS

    /** In the app switcher: blank the thumbnail of every app that had covered pictures in the last 15 minutes. */
    fun coverSwitcher(tiles: List<Pair<Rect, String>>) {
        if (tiles.isEmpty()) return
        handler.post {
            val now = System.currentTimeMillis()
            coveredApps.entries.removeIf { now - it.value > SWITCHER_MS }
            val hits = tiles.filter { (_, label) -> SwitcherMatch.matches(label, coveredApps.keys) }.map { it.first }
            if (hits.isNotEmpty()) metrics.count("switcher_tiles_covered", hits.size.toLong())
            overlay.coverSolid(hits)
        }
    }

    private fun appLabel(pkg: String): String = try {
        service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun apply(findings: List<Finding>, pkg: String, url: String?, shot: Shot, replace: Boolean = false,
                      keep: Collection<Rect> = emptyList()) {
        val frame = shot.bitmap
        val screen = service.resources.displayMetrics
        pipeline?.let { avgClassifyMs = it.avgClassifyMs }
        val coverOnDevice = state.effectivePolicy.coverOnDevice != false
        val covered = findings.filter { it.decision == Decision.COVER }
        if (covered.isNotEmpty()) {
            lastCoveredAt = System.currentTimeMillis()
            coveredApps[appLabel(pkg)] = lastCoveredAt
        }
        // Only sure covers can take over the screen: an unsure one is a patch while the server is
        // asked, and a safe answer lifts it. Three whole-screen blocks on 2026-11-02 were unsure
        // detector hits (0.56 to 0.75) that the server then scored 0.01 to 0.11 (ADR-036).
        val sure = covered.filter { !it.ask }
        val area = Coverage.shareOfRects(sure.map { it.region }, frame.width, frame.height)
        // Only when the household turned the whole-screen block on, and not for an app the person
        // continued past in the last 10 minutes (ADR-047).
        val blocked = coverOnDevice && state.effectivePolicy.blockWholeScreen == true && area > Coverage.BLOCK_SHARE &&
            !BlockActivity.passed(pkg)
        // An empty package makes the block screen say what happened (most of the screen was
        // explicit), not that the app is on the household's blocklist.
        if (blocked) BlockActivity.show(service, "", front = pkg)
        else if (coverOnDevice) overlay.cover(covered.map { it.region to it }, frame, shot.dx, shot.dy, replace = replace, keep = keep)
        for (f in findings) {
            if (f.ask) ask(f, pkg, url, screen.widthPixels, screen.heightPixels)
            else record(f, pkg, url, screen.widthPixels, screen.heightPixels, blocked)
        }
        val now = System.currentTimeMillis()
        if (recentHashes.size > 2000) recentHashes.entries.removeIf { now - it.value > 10 * 60 * 1000 }
    }

    /** ADR-022: covered first; the server's bigger model decides; a safe answer lifts the patch and nothing is reported. */
    private fun ask(f: Finding, pkg: String, url: String?, screenW: Int, screenH: Int) {
        val api = state.api() ?: return
        val jpeg = f.jpeg ?: return
        asked++
        asker.execute {
            val t0 = System.nanoTime()
            val verdict = try { api.judge(jpeg).verdict } catch (e: Exception) { Log.w(TAG, "ask", e); null }
            metrics.time("ask_ms", (System.nanoTime() - t0) / 1_000_000.0)
            metrics.count(when (verdict) { "safe" -> "ask_safe"; "explicit" -> "ask_explicit"; else -> "ask_failed" })
            handler.post {
                when (verdict) {
                    "safe" -> { pipeline?.resolve(f.hash, Decision.SAFE, f.score); overlay.uncover(f.region) }
                    "explicit" -> { pipeline?.resolve(f.hash, Decision.COVER, f.score); record(f, pkg, url, screenW, screenH, blocked = false) }
                    else -> { } // unreachable server: stays covered this pass and is asked again when seen next
                }
            }
        }
    }

    private fun record(f: Finding, pkg: String, url: String?, screenW: Int, screenH: Int, blocked: Boolean) {
        val now = System.currentTimeMillis()
        val seen = recentHashes[f.hash]
        if (seen != null && now - seen < 10 * 60 * 1000) return
        recentHashes[f.hash] = now
        val type = if (blocked) "screen_blocked" else if (f.decision == Decision.COVER) "image_covered" else "image_flagged"
        state.record(WatchmanEvent(
            type = type, occurredAt = Iso.now(), app = pkg, url = url,
            action = if (blocked) "blocked" else if (f.decision == Decision.COVER) "covered" else "flagged",
            scores = mapOf("classifier" to Math.round(f.score * 1000) / 1000.0, "labels" to f.labels),
            region = Region(f.region.width(), f.region.height(), screenW, screenH),
            hash = f.hash, hasImage = f.jpeg != null,
        ), f.jpeg)
    }

    private fun updateWork() {
        work = "$framesTaken frames, $screensExamined screens judged, $screensSkipped unchanged, $asked asked"
    }

    fun stop() {
        stopped = true
        // With no watcher nothing is held off on purpose: screen time from here on counts as watched.
        JudgeTally.shared.unwatched(JudgeTally.PAUSED, false)
        JudgeTally.shared.unwatched(JudgeTally.EXEMPT, false)
        SecureApps.shared.clear()
        handler.removeCallbacks(flush)
        instance = null
        handler.removeCallbacks(tick)
        runCatching { service.unregisterReceiver(screenReceiver) }
        overlay.clear()
        asker.shutdown()
        handler.post {
            scorer?.close()
            latest?.recycle()
            latestWindow?.bitmap?.recycle()
            thread.quitSafely()
        }
    }
}
