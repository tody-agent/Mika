package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.cap.phone.display.FrameMath
import com.wangzan101.mika.cap.phone.shell.SystemIntents
import com.wangzan101.mika.core.cap.phone.GesturePacing
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.device.access.AppAccessState
import com.wangzan101.mika.core.model.takeWhole
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.BackAffordance
import com.wangzan101.mika.core.screen.uistate.DEFAULT_SWIPE_MS
import com.wangzan101.mika.core.screen.uistate.Relocation
import com.wangzan101.mika.core.screen.uistate.ScreenCheck
import com.wangzan101.mika.core.screen.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.screen.uistate.ScreenEvent
import com.wangzan101.mika.core.screen.uistate.ScreenFacts
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.SystemAction
import com.wangzan101.mika.core.screen.uistate.SystemActionResult
import com.wangzan101.mika.core.screen.uistate.TextField
import com.wangzan101.mika.core.screen.uistate.UiTreeNode
import com.wangzan101.mika.core.screen.uistate.UnseenField
import com.wangzan101.mika.core.screen.uistate.Verification
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.uistate.WheelOutcome
import com.wangzan101.mika.core.screen.uistate.normalize
import com.wangzan101.mika.core.screen.uistate.nudged
import com.wangzan101.mika.core.screen.uistate.relocate
import com.wangzan101.mika.core.screen.uistate.typeAndVerify
import com.wangzan101.mika.core.screen.visual.FrameGrid
import com.wangzan101.mika.core.screen.words.UiText
import com.wangzan101.mika.core.screen.words.UiWords
import com.wangzan101.mika.core.tool.StepTimer
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.media.ShareableFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure on-device [ScreenPort] operating directly on [Display.DEFAULT_DISPLAY] via [ScreenAccessibility].
 * Does not require IMikaShell, ADB, Shizuku, wireless debugging, or a virtual display (Android 11+ / API 30+).
 */
class DirectAccessibilityScreen(
    internal val a11y: ScreenAccessibility,
    private val defaultWidth: Int,
    private val defaultHeight: Int,
    internal val clipLock: Lock = ReentrantLock(),
    internal val handedOver: () -> Boolean = { false },
    internal val pacing: GesturePacing = GesturePacing.human(),
    override val appAccess: AppAccessPolicy = AppAccessPolicy.ALLOW,
    private val shareAudioFile: (suspend (path: String) -> ShareableFile?)? = null,
    private val shareImageFile: (suspend (path: String) -> ShareableFile?)? = null,
    private val shareVideoFile: (suspend (path: String) -> ShareableFile?)? = null,
) : ScreenPort {
    private val displayId = Display.DEFAULT_DISPLAY
    private val ids = NodeIds()
    private val shotMutex = Mutex()

    @Volatile internal var active = false
    @Volatile internal var targetPackage: String? = null
    @Volatile private var lastProtected = false
    @Volatile private var cachedShot: CachedShot? = null

    private class CachedShot(
        val revision: Long?,
        val takenAtMs: Long,
        val png: ByteArray?,
        val grid: FrameGrid?,
        val luma: IntArray?,
        val isBlack: Boolean,
        val isProtected: Boolean,
    )

    private val systemPickers: Set<String> by lazy { SystemPickers.resolve(a11y.packageManager) }
    private val settingsPackage: String? by lazy { SystemPickers.settingsPackage(a11y.packageManager) }

    private val splash = SplashScan(
        windows = { if (active) windows() else null },
        size = { dimensions() },
        clickNode = { node -> click(node) },
    )

    private fun liveA11y(): ScreenAccessibility? = ScreenAccessibility.instance.value

    private fun dimensions(): Pair<Int, Int> {
        val service = liveA11y()
        val area = service?.let { runCatching { it.overlays().area() }.getOrNull() }
        val w = area?.width?.takeIf { it > 0 } ?: defaultWidth.coerceAtLeast(1)
        val h = area?.height?.takeIf { it > 0 } ?: defaultHeight.coerceAtLeast(1)
        return w to h
    }

    internal val screenWidth: Int get() = dimensions().first
    internal val screenHeight: Int get() = dimensions().second

    private fun windows(): List<AccessibilityWindowInfo> =
        liveA11y()?.windowsOn(displayId).orEmpty()

    private fun read(): ScreenRead {
        val (w, h) = dimensions()
        return ScreenReader.read(windows(), w, h)
    }

    private fun treeHash(): Long = ScreenReader.hash(windows())

    private fun eventClock(): EventClock = ScreenAccessibility.eventClock(displayId)

    private fun markEventClock() {
        if (active) eventClock().mark()
    }

    suspend fun accessPackages(): List<String?> = withContext(Dispatchers.IO) {
        if (!active) return@withContext emptyList()
        windows()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString() }
    }

    override suspend fun ensureDisplay(): ActionResult {
        if (liveA11y() == null) return ActionResult.Failed(A11Y_UNAVAILABLE)
        active = true
        return ActionResult.Ok()
    }

    // ---------- Read / Capture / Events ----------

    override suspend fun snapshot(): ScreenSnapshot = StepTimer.measure(StepTimer.Part.Read) {
        capture(register = true)
    }

    override suspend fun peek(): ScreenSnapshot = StepTimer.measure(StepTimer.Part.Read) {
        capture(register = false)
    }

    private suspend fun capture(register: Boolean): ScreenSnapshot = withContext(Dispatchers.IO) {
        val (w, h) = dimensions()
        if (!active) {
            return@withContext ScreenSnapshot(snapshotId(), null, emptyList(), w, h, hasWindow = false)
        }
        val service = liveA11y()
        val r = read()
        val after = treeHash()
        val snap = NodeSnapshot(snapshotId(), r.entries)
        if (register) ids.put(snap)
        val pendingReadback = service?.editorState?.hasPendingReadback == true
        val shot = cachedShot?.takeIf { isShotFresh(it) }
        ScreenSnapshot(
            snapshotId = snap.id,
            packageName = r.topPackage,
            elements = r.entries.map { entry ->
                val field = entry.element
                if (!pendingReadback || !field.focused || field.secret || service == null) return@map field
                val actual = inputEditor(service, entry.node)?.readAfterCommit() ?: return@map field
                applyCommitReadback(field, actual)
            },
            width = w,
            height = h,
            changedDuringRead = after != r.hash,
            protected = shot?.isProtected ?: lastProtected,
            hasWindow = r.anyAppWindow,
            windows = r.windows,
            captureError = if (r.anyAppWindow && shot?.isBlack == true && shot.isProtected.not()) {
                ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE
            } else {
                null
            },
        )
    }

    override suspend fun screenshotPng(): ByteArray? = StepTimer.measure(StepTimer.Part.Shot) {
        withContext(Dispatchers.IO) {
            if (!active) return@withContext null
            val shot = takeCachedShot() ?: return@withContext null
            if (shot.isProtected || shot.isBlack) null else shot.png
        }
    }

    override suspend fun readVisibleText(): List<VisibleTextLine>? = StepTimer.measure(StepTimer.Part.Ocr) {
        withContext(Dispatchers.IO) {
            if (!active) return@withContext null
            val shot = takeCachedShot() ?: return@withContext null
            val bytes = shot.png ?: return@withContext null
            if (shot.isProtected || shot.isBlack) return@withContext null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            try {
                PhoneOcr.read(bmp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MikaLog.w(TAG, "direct OCR failed", e)
                null
            } finally {
                bmp.recycle()
            }
        }
    }

    override suspend fun frameGrid(): FrameGrid? = withContext(Dispatchers.IO) {
        if (!active) return@withContext null
        val shot = takeCachedShot() ?: return@withContext null
        if (shot.isProtected || shot.isBlack) null else shot.grid
    }

    override suspend fun isProtected(): Boolean = lastProtected

    private fun isShotFresh(shot: CachedShot): Boolean =
        isFreshCachedShot(shot.revision, ScreenAccessibility.uiRevision(), shot.takenAtMs, SystemClock.uptimeMillis())

    private suspend fun takeCachedShot(allowCached: Boolean = true): CachedShot? = shotMutex.withLock {
        if (allowCached) {
            cachedShot?.takeIf(::isShotFresh)?.let { return@withLock it }
        }
        val service = liveA11y() ?: return@withLock null
        val revision = ScreenAccessibility.uiRevision()
        val shot = captureMainConcealed(service)
        val built = when (shot) {
            ScreenAccessibility.MainShot.Secure -> {
                lastProtected = true
                CachedShot(revision, SystemClock.uptimeMillis(), null, null, null, isBlack = true, isProtected = true)
            }
            is ScreenAccessibility.MainShot.Failed -> {
                MikaLog.w(TAG, "main screenshot failed: ${shot.code}")
                return@withLock cachedShot?.takeIf { SystemClock.uptimeMillis() - it.takenAtMs < SHOT_CACHE_MS }
            }
            is ScreenAccessibility.MainShot.Ok -> {
                val bmp = shot.bitmap
                try {
                    val isBlack = runCatching { FrameMath.isBlack(bmp.width, bmp.height, bmp::getPixel) }.getOrDefault(false)
                    val treatSecure = isBlack && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        windows().any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    if (treatSecure) {
                        lastProtected = true
                        CachedShot(revision, SystemClock.uptimeMillis(), null, null, null, isBlack = true, isProtected = true)
                    } else {
                        lastProtected = false
                        val png = if (isBlack) null else ByteArrayOutputStream().also {
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }.toByteArray()
                        val grid = if (isBlack) null else runCatching {
                            FrameGrid.sample(bmp.width, bmp.height, bmp::getPixel)
                        }.getOrNull()
                        val luma = if (isBlack) null else runCatching {
                            FrameMath.lumaGrid(bmp.width, bmp.height, bmp::getPixel)
                        }.getOrNull()
                        CachedShot(revision, SystemClock.uptimeMillis(), png, grid, luma, isBlack = isBlack, isProtected = false)
                    }
                } finally {
                    bmp.recycle()
                }
            }
        }
        cachedShot = built
        built
    }

    private suspend fun captureMainConcealed(service: ScreenAccessibility): ScreenAccessibility.MainShot {
        val conceal = withContext(Dispatchers.Main) {
            val overlays = service.overlays()
            overlays.conceal().also { overlays.awaitFrames() }
        }
        return try {
            service.takeMainScreenshot()
        } finally {
            withContext(Dispatchers.Main + NonCancellable) {
                conceal.restore()
            }
        }
    }

    private fun frameSignature(): IntArray? {
        val shot = cachedShot ?: return null
        return if (SystemClock.uptimeMillis() - shot.takenAtMs < SHOT_CACHE_MS) shot.luma else null
    }

    override suspend fun skipScan(thorough: Boolean, ids: List<String>) = splash.scan(thorough, ids)
    override val splashMemory: com.wangzan101.mika.core.screen.uistate.SplashMemory get() = SplashButtons.of(liveA11y() ?: a11y)
    override suspend fun clickSkip(key: Int): Boolean = splash.click(key).also { if (it) markEventClock() }
    override suspend fun pageContent(cap: Int): Int? = splash.content(cap)
    override suspend fun tapSkip(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        active && tapAt(x, y).sent.also { if (it) markEventClock() }
    }

    override fun uiChanges(): Flow<Unit> = flow {
        val service = liveA11y() ?: return@flow
        if (!active) return@flow
        emitAll(service.eventsFor(displayId).filter { it.eventType and AndroidScreen.IGNORED_EVENTS == 0 }.map { })
    }

    override suspend fun checkScreen(): ScreenCheck = withContext(Dispatchers.IO) {
        if (!active) {
            return@withContext ScreenDiagnosis.classify(
                ScreenFacts(
                    currentApp = null,
                    hasWindow = false,
                    readableElements = 0,
                    changing = false,
                    blackFrames = emptyList(),
                    texts = emptyList(),
                    passwordField = false,
                ),
            )
        }
        val clock = eventClock()
        val quiet = clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.CHECK_CAP_MS)
        val shot = cachedShot?.takeIf(::isShotFresh)
        val black = listOfNotNull(shot?.isBlack)
        val r = read()
        ScreenDiagnosis.classify(
            ScreenFacts(
                currentApp = r.topPackage,
                hasWindow = r.hasAppWindow,
                anyWindow = r.anyAppWindow,
                readableElements = r.entries.count { it.element.meaningful },
                changing = !quiet,
                blackFrames = black,
                texts = r.texts,
                passwordField = r.passwordField,
            ),
        )
    }

    override suspend fun uiRevision(): Long? = if (active) ScreenAccessibility.uiRevision() else null

    override suspend fun waitStable(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!active) return@withContext true
        eventClock().awaitQuiet(AndroidScreen.QUIET_MS, timeoutMs)
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        val service = liveA11y()
        if (!active || service == null) {
            delay(timeoutMs.coerceAtLeast(0))
            return@withContext false
        }
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
            service.eventsFor(displayId).first { it.eventType and AndroidScreen.IGNORED_EVENTS == 0 }
        } != null
    }

    override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext false
        if (!active) return@withContext false
        if (condition == "stable") return@withContext waitStable(timeoutMs)
        if (condition !in setOf("appear", "disappear", "activity") || value.isNullOrBlank()) return@withContext false
        coroutineScope {
            val changed = Channel<Boolean>(Channel.CONFLATED)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                service.eventsFor(displayId).collect { event ->
                    if (condition == "activity" && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        event.className?.toString()?.contains(value, true) == true
                    ) {
                        changed.trySend(true)
                    } else if (condition != "activity") {
                        changed.trySend(false)
                    }
                }
            }
            try {
                fun matched(): Boolean = when (condition) {
                    "activity" -> false
                    else -> {
                        val r = read()
                        val exists = r.windows.any { w ->
                            w.title?.contains(value, true) == true || w.nodes.any { n -> containsText(n, value) }
                        } || r.texts.any { it.contains(value, true) }
                        exists == (condition == "appear")
                    }
                }
                if (condition != "activity" && matched()) return@coroutineScope true
                withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
                    while (true) {
                        val activityEvent = changed.receive()
                        if (condition == "activity") {
                            if (activityEvent) return@withTimeoutOrNull true
                        } else if (matched()) {
                            return@withTimeoutOrNull true
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") false
                } ?: false
            } finally {
                job.cancel()
                changed.close()
            }
        }
    }

    private fun containsText(node: UiTreeNode, text: String): Boolean =
        (!node.secret && (node.text?.contains(text, true) == true || node.description?.contains(text, true) == true)) ||
            node.children.any { containsText(it, text) }

    override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext null
        if (kind == "notification") {
            return@withContext withTimeoutOrNull(timeoutMs) {
                service.notificationEvents().first { packageName == null || it.packageName == packageName }
            }
        }
        if (!active) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            val event = service.eventsFor(displayId).first { e ->
                (packageName == null || e.packageName?.toString() == packageName) && matchesEventKind(kind, e.eventType)
            }
            ScreenEvent(
                AccessibilityEvent.eventTypeToString(event.eventType),
                event.packageName?.toString(),
                event.text.joinToString(" ").takeWhole(2_000),
            )
        }
    }

    override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext emptyList()
        if (kind != "notification" && !active) return@withContext emptyList()
        val collected = mutableListOf<ScreenEvent>()
        val stream = if (kind == "notification") {
            service.notificationEvents().filter { packageName == null || it.packageName == packageName }
        } else {
            service.eventsFor(displayId)
                .filter { e -> (packageName == null || e.packageName?.toString() == packageName) && matchesEventKind(kind, e.eventType) }
                .map { event ->
                    ScreenEvent(
                        AccessibilityEvent.eventTypeToString(event.eventType),
                        event.packageName?.toString(),
                        event.text.joinToString(" ").ifBlank { event.className?.toString().orEmpty() }.takeWhole(2_000),
                    )
                }
        }
        withTimeoutOrNull(durationMs) {
            stream.take(maxEvents).collect { collected += it }
        }
        collected
    }

    private fun matchesEventKind(kind: String, eventType: Int): Boolean = when (kind) {
        "window" -> eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        "content" -> eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        else -> true
    }

    // ---------- Touch / Gesture Actions ----------

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val (node, relocatedTo) = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val target = ancestorOrSelf(node) { isClickableTarget(it) }
        val rect = Rect().also(node::getBoundsInScreen)
        val clear = clearOfKeyboard(rect)
        val touchFallback: suspend (EventClock) -> GestureDelivery = { clock ->
            clearOfKeyboard(rect)?.let { clock.mark(); touchIn(it) } ?: GestureDelivery.BLOCKED
        }
        if (target == null) {
            if (clear == null) return@withContext COVERED
            return@withContext verified(relocatedTo = relocatedTo) { touchIn(clear) }
        }
        val outward = ClickFallback.mayBeOutward(ScreenReader.labelOf(node), node.viewIdResourceName) ||
            ClickFallback.mayBeOutward(ScreenReader.labelOf(target), target.viewIdResourceName)
        verified(relocatedTo = relocatedTo, fallback = touchFallback, retryWhenUnchanged = !outward) {
            target.injectClick(displayId).delivery()
        }
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (underKeyboard(x, y)) return@withContext COVERED
        verified(fallback = { clock -> clickNodeAt(x, y, clock).delivery() }) { tapAt(x, y) }
    }

    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val target = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val rect = clearOfKeyboard(Rect().also(target.first::getBoundsInScreen)) ?: return@withContext COVERED
        verified(relocatedTo = target.second) { doubleTapAt(pacing.within(rect.left, rect.top, rect.right, rect.bottom)) }
    }

    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (underKeyboard(x, y)) return@withContext COVERED
        verified { doubleTapAt(pacing.near(x, y)) }
    }

    override suspend fun longPressRef(ref: String, snapshotId: String, holdMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val (node, relocatedTo) = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val rect = Rect().also(node::getBoundsInScreen)
        val clear = clearOfKeyboard(rect)
        val at = clear?.let { pacing.within(it.left, it.top, it.right, it.bottom) }
        val target = ancestorOrSelf(node) { isLongClickableTarget(it) }
        if (target == null) {
            if (at == null) return@withContext COVERED
            return@withContext verified(relocatedTo = relocatedTo) { holdAt(at, holdMs) }
        }
        verified(
            relocatedTo = relocatedTo,
            fallback = { clock ->
                if (at == null || underKeyboard(at.first, at.second)) GestureDelivery.BLOCKED
                else {
                    clock.mark()
                    holdAt(at, holdMs)
                }
            },
        ) { target.injectClick(displayId, AccessibilityNodeInfo.ACTION_LONG_CLICK).delivery() }
    }

    override suspend fun longPressXY(x: Int, y: Int, holdMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (underKeyboard(x, y)) return@withContext COVERED
        verified { holdAt(pacing.near(x, y), holdMs) }
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        verified { drag(listOf(x1 to y1, x2 to y2), durationMs, bow = true) }
    }

    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (paths.isEmpty() || paths.size > 2 || paths.any { it.size < 2 || it.size > 32 }) {
            return@withContext ActionResult.Failed("invalid_gesture")
        }
        verified {
            if (paths.size == 1) drag(paths.single(), durationMs, bow = false) else multiFinger(paths, durationMs)
        }
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        var relocatedTo: String? = null
        val start = if (ref != null && snapshotId != null) {
            val target = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
            relocatedTo = target.second
            target.first
        } else {
            read().entries.firstOrNull { it.element.scrollable }?.node
        }
        val node = start?.let { ancestorOrSelf(it) { n -> n.isScrollable } }
        if (node == null) {
            val (w, h) = dimensions()
            val cx = w / 2
            val (from, to) = if (down) h * 3 / 4 to h / 4 else h / 4 to h * 3 / 4
            val r = swipe(cx, from, cx, to, DEFAULT_SWIPE_MS)
            return@withContext if (r is ActionResult.Ok && relocatedTo != null) r.copy(relocated = true, relocatedTo = relocatedTo) else r
        }
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        verified(relocatedTo = relocatedTo) { node.performAction(action).delivery() }
    }

    override suspend fun idleScroll(fraction: Double): Boolean = withContext(Dispatchers.IO) {
        if (!active || imeBox() != null || focusedEditable() != null) return@withContext false
        if (ScreenReader.contentWindows(windows()).count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } > 1) return@withContext false
        val (w, h) = dimensions()
        val area = read().entries.filter { it.element.scrollable }
            .map { e -> Rect().also { e.node.getBoundsInScreen(it) } }
            .maxByOrNull { it.width().toLong() * it.height() } ?: return@withContext false
        if (area.width().toLong() * area.height() < w.toLong() * h * AndroidScreen.IDLE_MIN_AREA) return@withContext false
        val dist = (h * abs(fraction)).roundToInt().coerceAtMost(area.height() / 2)
        if (dist < AndroidScreen.IDLE_MIN_PX) return@withContext false
        val cx = area.centerX()
        val mid = area.centerY()
        val (from, to) = if (fraction > 0) mid + dist / 2 to mid - dist / 2 else mid - dist / 2 to mid + dist / 2
        markEventClock()
        drag(listOf(cx to from, cx to to), AndroidScreen.IDLE_SCROLL_MS, bow = true).sent
    }

    override suspend fun setWheel(ref: String, snapshotId: String, value: String): WheelOutcome = withContext(Dispatchers.IO) {
        if (!active) return@withContext WheelOutcome(false, null, null, 0, "none", error = "no_app_open")
        val (node, _) = resolve(ref, snapshotId) ?: return@withContext WheelOutcome(false, null, null, 0, "none", error = "ref_expired")
        val (w, h) = dimensions()
        val driver = WheelDriver(
            w, h,
            quiet = { q, cap -> eventClock().let { it.mark(); it.awaitQuiet(q, cap) } },
            drag = { points, slow -> drag(points, if (slow) AndroidScreen.WHEEL_DRAG_MS else AndroidScreen.WHEEL_SWIPE_MS, bow = false).sent },
            ocr = { readVisibleText() },
            imeShown = { imeBox() != null },
            back = { performBack() },
        )
        driver.set(node, value)
    }

    // ---------- Text Input ----------

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val found = when (val f = findField(ref, snapshotId)) {
            is AndroidScreen.Field.Found -> f
            is AndroidScreen.Field.Missing -> return@withContext ActionResult.Failed(f.reason)
        }
        typeField(found, text)
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val found = when (val f = findField(ref, snapshotId, tapToFocus = false)) {
            is AndroidScreen.Field.Found -> f
            is AndroidScreen.Field.Missing -> return@withContext ActionResult.Failed(f.reason)
        }
        typeField(found, "")
    }

    override suspend fun typeAt(x: Int, y: Int, text: String): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (underKeyboard(x, y)) return@withContext COVERED
        val before = read()
        val beforeText = if (imeBox() != null) readVisibleText()?.let { UnseenField.outside(it, imeBox()) } else null
        val clock = eventClock()
        clock.mark()
        val tapped = tapAt(x, y)
        if (!tapped.sent) return@withContext ActionResult.Failed("action_failed")
        clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.FOCUS_WAIT_MS)
        val focused = focusedField()
        if (focused is AndroidScreen.Field.Found) return@withContext typeField(focused, text)
        val pasted = pasteWithClipboard(focusedInput(), text)
        if (!pasted) return@withContext ActionResult.Failed(AndroidScreen.PASTE_UNAVAILABLE, AndroidScreen.HINT_PASTE_BLOCKED)
        clock.awaitQuiet(AndroidScreen.READBACK_QUIET_MS, AndroidScreen.READBACK_CAP_MS, fromNow = true)
        val afterText = readVisibleText()?.let { UnseenField.outside(it, imeBox()) }
        val changed = before.hash != treeHash()
        val verification = UnseenField.verify(text, beforeText, afterText, changed)
        ok(changed = changed, verification = verification)
    }

    override suspend fun clearAt(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (underKeyboard(x, y)) return@withContext COVERED
        val clock = eventClock()
        clock.mark()
        if (!tapAt(x, y).sent) return@withContext ActionResult.Failed("action_failed")
        clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.FOCUS_WAIT_MS)
        val focused = focusedField()
        if (focused is AndroidScreen.Field.Found) return@withContext typeField(focused, "")
        ActionResult.Failed(AndroidScreen.NO_FOCUS)
    }

    private suspend fun typeField(found: AndroidScreen.Field.Found, text: String): ActionResult {
        var field = found.node
        var original = AndroidScreen.FieldShape.of(field)
        var focusUncertain = false
        var replaced = false
        val wasFocused = field.isFocused
        if (!wasFocused) {
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            field.refresh()
            if (!field.isFocused) {
                val focusedBefore = focusedEditable()
                val clock = eventClock()
                clock.mark()
                if (click(field)) clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.FOCUS_WAIT_MS)
                val now = focusedEditable()
                when {
                    now == null -> Unit
                    sameField(original, now) -> field = now
                    now != focusedBefore && now.packageName == field.packageName &&
                        !(field.refresh() && visibleInputTarget(field)) -> {
                        field = now
                        original = AndroidScreen.FieldShape.of(now)
                        replaced = true
                    }
                }
            }
            focusUncertain = !field.isFocused
        }
        val service = liveA11y() ?: return ActionResult.Failed(A11Y_UNAVAILABLE)
        val editor = if (field == found.node || replaced) {
            awaitEditor(service, field, waitForStart = !wasFocused || found.tapped)
        } else {
            null
        }
        val secret = field.secretEditor || editor?.secret == true
        var frozen = false
        var pasteUsed = false

        val direct = editor?.let { commitAndVerify(it, text) }
        if (direct == CommitResult.NotSent) {
            return ActionResult.Failed(
                AndroidScreen.INPUT_NOT_SENT,
                "Input focus changed before text could be committed; no text was sent.",
            )
        }
        val verification = if (direct is CommitResult.Done) {
            direct.verification
        } else {
            val placeholder = if (secret) null else ScreenReader.placeholderOf(field)
            val io = object : TextField {
                override fun read(): String? {
                    if (secret) return null
                    editor?.read()?.let { return it }
                    if (field.refresh() && visibleInputTarget(field)) return ScreenReader.fieldText(field, placeholder, text)
                    val now = focusedEditable()?.takeIf { sameField(original, it) } ?: return null
                    field = now
                    return ScreenReader.fieldText(now, placeholder, text)
                }

                override fun write(value: String): Boolean {
                    markEventClock()
                    return setText(field, value)
                }

                override fun retry(value: String): Boolean {
                    markEventClock()
                    if (value.isEmpty()) {
                        val len = field.text?.length ?: 0
                        if (len > 0 && editor != null) {
                            return selectNodeAll(field, len) && editor.deleteSurrounding(len, 0)
                        }
                        return setText(field, "")
                    }
                    if (!secret && pasteWithClipboard(field, value)) {
                        pasteUsed = true
                        return true
                    }
                    return setText(field, value)
                }
            }
            val textsBefore = if (secret) emptySet() else read().texts.toSet()
            typeAndVerify(
                io,
                text,
                AndroidScreen.TYPE_ATTEMPTS,
                settle = { eventClock().awaitQuiet(AndroidScreen.READBACK_QUIET_MS, AndroidScreen.READBACK_CAP_MS, fromNow = true) },
                reacted = {
                    val typed = text.filterNot { it.isWhitespace() }
                    (read().texts.toSet() - textsBefore).any { typed in it.filterNot { c -> c.isWhitespace() } }.also { frozen = it }
                },
                secret = secret,
            )
        }
        val hint = listOfNotNull(
            AndroidScreen.HINT_TAPPED_TO_FOCUS.takeIf { found.tapped },
            AndroidScreen.HINT_FIELD_REPLACED.takeIf { replaced },
            AndroidScreen.HINT_FOCUS_UNCONFIRMED.takeIf { focusUncertain },
            AndroidScreen.HINT_READBACK_FROZEN.takeIf { frozen },
            "Used clipboard paste fallback.".takeIf { pasteUsed },
        ).joinToString(" ").ifEmpty { null }
        return ok(verification = verification, hint = hint, secret = secret, relocatedTo = found.relocatedTo)
    }

    private sealed interface CommitResult {
        class Done(val verification: Verification) : CommitResult
        data object NotSent : CommitResult
        data object Fallback : CommitResult
    }

    private suspend fun commitAndVerify(editor: A11yInputMethodState.Editor, text: String): CommitResult {
        return when (editor.replace(text)) {
            A11yInputMethodState.Delivery.Fallback -> CommitResult.Fallback
            A11yInputMethodState.Delivery.NotSent -> CommitResult.NotSent
            A11yInputMethodState.Delivery.Uncertain -> CommitResult.Done(Verification.UNKNOWN)
            A11yInputMethodState.Delivery.Sent -> {
                if (editor.secret) return CommitResult.Done(Verification.UNKNOWN)
                eventClock().awaitQuiet(AndroidScreen.READBACK_QUIET_MS, AndroidScreen.READBACK_CAP_MS, fromNow = true)
                val actual = editor.read() ?: return CommitResult.Done(Verification.UNKNOWN)
                CommitResult.Done(commitReadback(actual, text))
            }
        }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!node.refresh() || !visibleInputTarget(node)) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun selectNodeAll(node: AccessibilityNodeInfo, length: Int): Boolean {
        if (length <= 0) return true
        val range = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range)
    }

    private fun pasteWithClipboard(node: AccessibilityNodeInfo?, text: String): Boolean {
        val target = node ?: return false
        val service = liveA11y() ?: return false
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipLock.lock()
        var previous: ClipData? = null
        var swapped = false
        try {
            previous = runCatching { cm.primaryClip }.getOrNull()
            cm.setPrimaryClip(ClipData.newPlainText("mika", text))
            swapped = true
            if (!target.refresh() || !visibleInputTarget(target)) return false
            val len = target.text?.length ?: 0
            if (len > 0) selectNodeAll(target, len)
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (ok) Thread.sleep(AndroidScreen.PASTE_WAIT_MS.coerceAtMost(450L))
            return ok
        } catch (e: Exception) {
            MikaLog.w(TAG, "direct clipboard paste failed", e)
            return false
        } finally {
            try {
                if (swapped) {
                    if (previous != null) runCatching { cm.setPrimaryClip(previous) }
                    else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { cm.clearPrimaryClip() }
                }
            } finally {
                clipLock.unlock()
            }
        }
    }

    // ---------- Back & Keys ----------

    override suspend fun back(): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        if (liveA11y() == null) return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        verified(fallback = { clock -> tapBackControl(clock) }) { performBack().delivery() }
    }

    private fun performBack(): Boolean {
        val service = liveA11y() ?: return false
        markEventClock()
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    private suspend fun tapBackControl(clock: EventClock): GestureDelivery {
        val (w, h) = dimensions()
        val rtl = TextUtils.getLayoutDirectionFromLocale(Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL
        val c = BackAffordance.find(peek().elements, w, h, rtl) ?: return GestureDelivery.NOT_SENT
        clock.mark()
        return tapAt(c.centerX, c.centerY)
    }

    override suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!active) return@withContext AndroidScreen.NO_APP_OPEN
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (keyCode == KeyEvent.KEYCODE_BACK) return@withContext back()
        val result = verified { sendDirectKey(service, keyCode).delivery() }
        if (result is ActionResult.Failed) {
            ActionResult.Failed(
                KEY_UNSUPPORTED_DIRECT,
                "This key could not be delivered in direct accessibility mode without the wireless helper.",
            )
        } else {
            result
        }
    }

    private fun sendDirectKey(service: ScreenAccessibility, keyCode: Int): Boolean {
        markEventClock()
        val focused = focusedInput()
        val editor = focused?.let { inputEditor(service, it) }
        return when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused != null &&
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                ) return true
                if (editor?.performEnter() == true) return true
                clickImeActionButton()
            }
            KeyEvent.KEYCODE_DEL -> {
                if (editor?.sendKey(keyCode) == true) return true
                if (editor?.deleteSurrounding(1, 0) == true) return true
                if (focused != null && ScreenReader.canSetText(focused) && !focused.secretEditor) {
                    val cur = focused.text?.toString().orEmpty()
                    if (cur.isNotEmpty()) setText(focused, cur.dropLast(1)) else true
                } else false
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                editor?.sendKey(keyCode) == true || editor?.deleteSurrounding(0, 1) == true
            }
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER -> editor?.sendKey(keyCode) == true
            else -> editor?.sendKey(keyCode) == true
        }
    }

    private fun clickImeActionButton(): Boolean {
        val imeWindow = windows().firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return false
        val root = imeWindow.root ?: return false
        val target = root.breadthFirst(120).firstOrNull { n ->
            if (!n.isVisibleToUser || !n.isEnabled || !n.isClickable) return@firstOrNull false
            val rid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val label = (n.contentDescription ?: n.text)?.toString()?.lowercase(Locale.ROOT).orEmpty()
            "enter" in rid || "action" in rid || "send" in rid || "search" in rid ||
                "enter" in label || "search" in label || "send" in label || "done" in label || "go" == label
        } ?: return false
        return target.injectClick(displayId)
    }

    // ---------- App Launching / Intents ----------

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        appAccess.current().denial(packageName)?.let { throw it }
        if (packageName == service.packageName) return@withContext ActionResult.Failed("own_app")
        val launch = service.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@withContext ActionResult.Failed("app_not_found")
        active = true
        val before = ScreenReader.topPackage(windows())
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val started = runCatching { service.startActivity(launch) }.isSuccess
        if (!started) return@withContext ActionResult.Failed("launch_failed")
        val hint = if (cold) "coldIgnored: direct accessibility mode reuses the running app without force-stop." else null
        awaitOpened(packageName, before, hint)
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        val intent = try {
            Intent(action ?: Intent.ACTION_VIEW).apply {
                uri?.let { data = Uri.parse(it) }
                packageName?.let { setPackage(it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } catch (_: Exception) {
            return@withContext ActionResult.Failed("invalid_link")
        }
        val pm = service.packageManager
        val resolved = runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull()
            ?: return@withContext ActionResult.Failed("link_unresolved")
        val targetPkg = packageName ?: resolved.activityInfo.packageName
        if (targetPkg == service.packageName) return@withContext ActionResult.Failed("own_app")
        appAccess.current().denial(targetPkg)?.let { throw it }
        if (packageName == null && appAccess.current().blocked.isNotEmpty()) {
            val allowed = runCatching {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    .map { it.activityInfo.packageName }
                    .firstOrNull { it != service.packageName && appAccess.current().denial(it) == null }
            }.getOrNull() ?: return@withContext ActionResult.Failed("link_unresolved")
            intent.setPackage(allowed)
        }
        active = true
        val before = ScreenReader.topPackage(windows())
        val beforeTree = treeHash()
        markEventClock()
        if (runCatching { service.startActivity(intent) }.isFailure) {
            return@withContext ActionResult.Failed("launch_failed")
        }
        val deadline = SystemClock.uptimeMillis() + AndroidScreen.LAUNCH_WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val top = ScreenReader.topPackage(windows())
            if (top != null && (top != before || treeHash() != beforeTree)) break
            delay(AndroidScreen.POLL_MS)
        }
        eventClock().awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.SETTLE_CAP_MS, fromNow = true)
        val top = ScreenReader.topPackage(windows())
        val opened = top?.takeIf { it !in systemPickers && it != service.packageName }
        if (opened != null) targetPackage = opened
        ok(changed = top != before || treeHash() != beforeTree)
    }

    override suspend fun shareText(packageName: String, text: String): ActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (packageName == service.packageName) return@withContext ActionResult.Failed("own_app")
        appAccess.current().denial(packageName)?.let { throw it }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (service.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
            return@withContext ActionResult.Failed("cannot_share")
        }
        active = true
        val before = ScreenReader.topPackage(windows())
        markEventClock()
        if (runCatching { service.startActivity(intent) }.isFailure) {
            return@withContext ActionResult.Failed("launch_failed")
        }
        awaitOpened(packageName, before, hint = null)
    }

    override val canShareAudio: Boolean get() = shareAudioFile != null
    override val canShareImage: Boolean get() = shareImageFile != null
    override val canShareVideo: Boolean get() = shareVideoFile != null

    override suspend fun shareAudio(packageName: String, path: String, text: String?): ActionResult =
        shareFile(shareAudioFile, packageName, path, text)

    override suspend fun shareImage(packageName: String, path: String, text: String?): ActionResult =
        shareFile(shareImageFile, packageName, path, text)

    override suspend fun shareVideo(packageName: String, path: String, text: String?): ActionResult =
        shareFile(shareVideoFile, packageName, path, text)

    private suspend fun shareFile(
        resolve: (suspend (path: String) -> ShareableFile?)?,
        packageName: String,
        path: String,
        text: String?,
    ): ActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        if (packageName == service.packageName) return@withContext ActionResult.Failed("own_app")
        appAccess.current().denial(packageName)?.let { throw it }
        val share = resolve?.invoke(path) ?: return@withContext ActionResult.Failed("unsupported")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = share.mime
            putExtra(Intent.EXTRA_STREAM, share.uri)
            if (!text.isNullOrEmpty()) putExtra(Intent.EXTRA_TEXT, text)
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (service.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
            return@withContext ActionResult.Failed("cannot_share")
        }
        active = true
        val before = ScreenReader.topPackage(windows())
        markEventClock()
        if (runCatching { service.startActivity(intent) }.isFailure) {
            return@withContext ActionResult.Failed("launch_failed")
        }
        awaitOpened(packageName, before, hint = null)
    }

    override suspend fun systemAction(action: SystemAction): SystemActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext SystemActionResult(ActionResult.Failed(A11Y_UNAVAILABLE))
        val intent = SystemIntents.toIntent(SystemIntents.spec(action))
        val pm = service.packageManager
        val handlers = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map {
                SystemIntents.Handler(
                    it.activityInfo.packageName,
                    it.activityInfo.name,
                    (it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                )
            }
        }.getOrDefault(emptyList())
        val default = runCatching {
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        }.getOrNull()
        val allowed = permitted(appAccess.current(), handlers) { it.packageName }
        val handler = SystemIntents.choose(allowed, default)
            ?: return@withContext SystemActionResult(ActionResult.Failed(SystemActionResult.NOT_SUPPORTED))
        val pkg = handler.packageName
        intent.component = android.content.ComponentName(pkg, handler.className)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        active = true
        val topBefore = ScreenReader.topPackage(windows())
        markEventClock()
        if (runCatching { service.startActivity(intent) }.isFailure) {
            return@withContext SystemActionResult(ActionResult.Failed("launch_failed"), pkg)
        }
        if (!action.silent) {
            val deadline = SystemClock.uptimeMillis() + AndroidScreen.LAUNCH_WAIT_MS
            while (ScreenReader.topPackage(windows()) != pkg && SystemClock.uptimeMillis() < deadline) {
                delay(AndroidScreen.POLL_MS)
            }
        }
        eventClock().awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.SETTLE_CAP_MS, fromNow = true)
        val landed = ScreenReader.topPackage(windows()) == pkg
        if (landed && !action.silent) targetPackage = pkg
        SystemActionResult(ok(changed = ScreenReader.topPackage(windows()) != topBefore), handledBy = pkg)
    }

    override suspend fun bulkCalendarInsert(events: List<SystemAction.AddCalendarEvent>): SystemActionResult =
        withContext(Dispatchers.IO) { CalendarBulkWriter.insert(liveA11y() ?: a11y, events) }

    override suspend fun takeUserApp(): ActionResult = withContext(Dispatchers.IO) {
        val service = liveA11y() ?: return@withContext ActionResult.Failed(A11Y_UNAVAILABLE)
        active = true
        val top = ScreenReader.topPackage(windows())?.takeIf { it != service.packageName }
        if (top != null) targetPackage = top
        ActionResult.Ok(changed = false, hint = "Direct accessibility mode already operates on the main screen.")
    }

    override suspend fun presentToUser(): ActionResult =
        ActionResult.Ok(changed = false, hint = "Direct accessibility mode already shows the app on the main screen.")

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        launchableApps((liveA11y() ?: a11y).packageManager, (liveA11y() ?: a11y).packageName)
    }

    private suspend fun awaitOpened(packageName: String, before: String?, hint: String?): ActionResult {
        targetPackage = packageName
        markEventClock()
        val deadline = SystemClock.uptimeMillis() + AndroidScreen.LAUNCH_WAIT_MS
        while (ScreenReader.topPackage(windows()) != packageName && SystemClock.uptimeMillis() < deadline) {
            delay(AndroidScreen.POLL_MS)
        }
        eventClock().awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.SETTLE_CAP_MS, fromNow = true)
        val top = ScreenReader.topPackage(windows())
        if (top != packageName) {
            return if (top != null && top != before && top !in systemPickers) {
                ok(changed = true, hint = hint)
            } else {
                ActionResult.Failed("app_not_in_front", hint = top?.let { "In the foreground now: $it." } ?: "Nothing came to the foreground.")
            }
        }
        return ok(changed = true, hint = hint)
    }

    private fun <T> permitted(access: AppAccessState, handlers: List<T>, pkg: (T) -> String): List<T> {
        if (access.blocked.isEmpty()) return handlers
        val allowed = handlers.filter { access.denial(pkg(it)) == null }
        if (handlers.isNotEmpty() && allowed.isEmpty()) access.denial(pkg(handlers.first()))?.let { throw it }
        return allowed
    }

    // ---------- Verification & Node Resolution ----------

    private suspend fun verified(
        relocatedTo: String? = null,
        fallback: (suspend (EventClock) -> GestureDelivery)? = null,
        retryWhenUnchanged: Boolean = true,
        action: suspend () -> GestureDelivery,
    ): ActionResult {
        val beforeTree = treeHash()
        val beforeFrame = frameSignature()
        val backup = fallback?.takeIf { retryWhenUnchanged }
        val beforePkg = backup?.let { ScreenReader.topPackage(windows()) }
        val beforeIme = if (backup != null) imeBounds() else null
        val clock = eventClock()
        clock.mark()
        var delivery = StepTimer.measure(StepTimer.Part.Gesture) { action() }
        if (delivery == GestureDelivery.BLOCKED) {
            return ActionResult.Failed("action_failed", "The window under the target changed before the touch landed, so nothing was touched. Read the screen again.")
        }
        val changed = if (delivery.sent) {
            val retry: (suspend () -> Boolean)? = if (backup != null) {
                {
                    if (!handedOver() && ScreenReader.topPackage(windows()) == beforePkg && imeBounds() == beforeIme) {
                        delivery = backup(clock)
                        delivery.sent
                    } else false
                }
            } else null
            StepTimer.settle {
                ChangeWait.awaitStableChange(
                    now = SystemClock::uptimeMillis,
                    sleep = { delay(it) },
                    frame = ::frameSignature,
                    quietForMs = clock::quietForMs,
                    treeChanged = { treeHash() != beforeTree },
                    beforeFrame = beforeFrame,
                    fallback = retry,
                )
            }
        } else if (fallback != null && delivery == GestureDelivery.NOT_SENT) {
            delivery = fallback(clock)
            if (delivery.sent) {
                StepTimer.settle {
                    ChangeWait.awaitStableChange(
                        now = SystemClock::uptimeMillis,
                        sleep = { delay(it) },
                        frame = ::frameSignature,
                        quietForMs = clock::quietForMs,
                        treeChanged = { treeHash() != beforeTree },
                        beforeFrame = beforeFrame,
                    )
                }
            } else null
        } else null
        changed ?: return ActionResult.Failed("action_failed")
        val unconfirmed = delivery == GestureDelivery.UNCONFIRMED
        return ok(
            changed = changed,
            relocatedTo = relocatedTo,
            verification = if (unconfirmed) Verification.UNKNOWN else null,
            hint = if (unconfirmed) "The gesture may have taken effect. Check the screen before trying again." else null,
        )
    }

    private fun ok(
        changed: Boolean? = null,
        relocatedTo: String? = null,
        verification: Verification? = null,
        hint: String? = null,
        secret: Boolean = false,
    ): ActionResult.Ok {
        val sw = AppSwitch.switchedTo(
            targetPackage,
            ScreenReader.topPackage(windows()),
            sameTask = { false },
            partOfTask = systemPickers,
            settingsPage = { it == settingsPackage },
            otherCopy = { false },
        )
        return ActionResult.Ok(
            changed = changed,
            appSwitched = sw?.packageName,
            switchedByTarget = sw?.byTarget == true,
            relocated = relocatedTo != null,
            relocatedTo = relocatedTo,
            verification = verification,
            hint = hint,
            secret = secret,
        )
    }

    private fun resolve(ref: String, snapshotId: String): Pair<AccessibilityNodeInfo, String?>? {
        val (w, h) = dimensions()
        val (entry, snapshot) = when (val l = ids.lookup(ref, snapshotId)) {
            is NodeIds.Lookup.Unknown -> return null
            is NodeIds.Lookup.Current -> {
                if (unchanged(l.entry, w, h)) return l.entry.node to null
                if (moved(l.entry, w, h)) return l.entry.node to null
                l.entry to l.snapshot
            }
            is NodeIds.Lookup.Old -> l.entry to l.snapshot
        }
        val now = read()
        return when (val r = relocate(entry.locator, snapshot.locators, now.entries.map { it.locator }, min(w, h))) {
            is Relocation.Found -> now.entries[r.index].let { it.node to it.element.name }
            else -> null
        }
    }

    private fun unchanged(entry: NodeEntry, w: Int, h: Int): Boolean {
        val n = entry.node
        if (!n.refresh()) return false
        val now = ScreenReader.locatorOf(n, w, h) ?: return false
        return now == entry.locator.copy(context = null)
    }

    private fun moved(entry: NodeEntry, w: Int, h: Int): Boolean {
        val n = entry.node
        if (!n.refresh()) return false
        val now = ScreenReader.locatorOf(n, w, h) ?: return false
        return nudged(entry.locator, now, min(w, h))
    }

    private suspend fun findField(ref: String?, snapshotId: String?, tapToFocus: Boolean = true): AndroidScreen.Field {
        if (ref != null && snapshotId != null) {
            val (node, relocatedTo) = resolve(ref, snapshotId) ?: return AndroidScreen.Field.Missing("ref_expired")
            val editable = if (ScreenReader.canSetText(node)) node
            else descendant(node) { ScreenReader.canSetText(it) && visibleInputTarget(it) }
            if (editable != null) {
                if (!editable.refresh() || !visibleInputTarget(editable)) {
                    return AndroidScreen.Field.Missing(AndroidScreen.EDITOR_NOT_VISIBLE)
                }
                return AndroidScreen.Field.Found(editable, relocatedTo = relocatedTo)
            }
            if (!tapToFocus || !looksLikeInputEntry(node)) return AndroidScreen.Field.Missing("not_editable")
            val focusedBefore = focusedEditable()
            val clock = eventClock()
            clock.mark()
            val clicked = click(node).also { if (it) clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.FOCUS_WAIT_MS) }
            val now = focusedField()
            return when {
                clicked && now is AndroidScreen.Field.Found && now.node != focusedBefore ->
                    AndroidScreen.Field.Found(now.node, tapped = true, relocatedTo = relocatedTo)
                clicked && now is AndroidScreen.Field.Missing && now.reason == AndroidScreen.EDITOR_NOT_VISIBLE -> now
                else -> AndroidScreen.Field.Missing("not_editable")
            }
        }
        return focusedField()
    }

    private fun focusedField(): AndroidScreen.Field {
        val focus = focusedInput() ?: return AndroidScreen.Field.Missing(AndroidScreen.NO_FOCUS)
        val editor = if (ScreenReader.canSetText(focus)) focus
        else descendant(focus) { it.isFocused && ScreenReader.canSetText(it) }
            ?: return AndroidScreen.Field.Missing(AndroidScreen.NO_FOCUS)
        return if (editor.refresh() && visibleInputTarget(editor)) AndroidScreen.Field.Found(editor)
        else AndroidScreen.Field.Missing(AndroidScreen.EDITOR_NOT_VISIBLE)
    }

    private fun focusedEditable(): AccessibilityNodeInfo? = (focusedField() as? AndroidScreen.Field.Found)?.node

    private fun focusedInput(): AccessibilityNodeInfo? {
        val content = ScreenReader.contentWindows(windows())
        val focusedWindow = content.firstOrNull { it.isFocused }
        if (focusedWindow != null) return focusedWindow.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return content.firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
    }

    private fun visibleInputTarget(node: AccessibilityNodeInfo): Boolean {
        val (w, h) = dimensions()
        return node.isEnabled && ScreenReader.locatorOf(node, w, h) != null
    }

    private fun sameField(a: AndroidScreen.FieldShape, n: AccessibilityNodeInfo): Boolean {
        val b = AndroidScreen.FieldShape.of(n)
        if (a.pkg != b.pkg || a.windowId != b.windowId || a.cls != b.cls || a.rid != b.rid) return false
        val (w, h) = dimensions()
        val short = min(w, h)
        val sizeTol = short * AndroidScreen.SAME_FIELD_SIZE
        val moveTol = short * com.wangzan101.mika.core.screen.uistate.RELOCATE_MAX_SHIFT
        return abs(a.rect.width() - b.rect.width()) <= sizeTol &&
            abs(a.rect.height() - b.rect.height()) <= sizeTol &&
            hypot((a.rect.centerX() - b.rect.centerX()).toDouble(), (a.rect.centerY() - b.rect.centerY()).toDouble()) <= moveTol
    }

    private fun looksLikeInputEntry(n: AccessibilityNodeInfo): Boolean {
        val target = ancestorOrSelf(n) { it.isClickable } ?: return false
        val cls = target.className?.toString().orEmpty()
        if (cls.endsWith("Button")) return false
        if (ScreenReader.placeholderOf(n) != null || !n.hintText.isNullOrBlank()) return true
        val name = ScreenReader.ownLabel(n) ?: ScreenReader.ownLabel(target) ?: return false
        val folded = UiText.fold(name)
        return AndroidScreen.SEARCH_WORDS.any { it in folded } ||
            UiWords.mentioned(folded, AndroidScreen.SEARCH_WORDS_BEYOND) != null
    }

    private fun inputEditor(service: ScreenAccessibility, node: AccessibilityNodeInfo): A11yInputMethodState.Editor? {
        val (w, h) = dimensions()
        return service.editorOnDisplay(node, displayId, w, h, appAccess) { active && !handedOver() }
    }

    private suspend fun awaitEditor(service: ScreenAccessibility, node: AccessibilityNodeInfo, waitForStart: Boolean): A11yInputMethodState.Editor? {
        val (w, h) = dimensions()
        return service.awaitEditorOnDisplay(node, displayId, w, h, appAccess, { active && !handedOver() }, waitForStart)
    }

    private fun ancestorOrSelf(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        node.selfAndAncestors(AndroidScreen.MAX_ANCESTORS).firstOrNull(test)

    private fun descendant(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        node.breadthFirst(AndroidScreen.MAX_DESCENDANTS).firstOrNull(test)

    // ---------- Touch Primitives ----------

    private fun isClickableTarget(node: AccessibilityNodeInfo): Boolean =
        node.isEnabled && (node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })

    private fun isLongClickableTarget(node: AccessibilityNodeInfo): Boolean =
        node.isEnabled && (node.isLongClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })

    private fun clickNodeAt(x: Int, y: Int, clock: EventClock): Boolean {
        if (!active || handedOver() || imeBounds()?.contains(x, y) == true) return false
        val (w, h) = dimensions()
        val window = ScreenReader.contentWindows(windows()).firstOrNull {
            Rect().also(it::getBoundsInScreen).contains(x, y)
        }?.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return false
        val entries = ScreenReader.read(listOf(window), w, h).entries
        val rect = Rect()
        val hitEntries = entries.filter { entry ->
            entry.node.getBoundsInScreen(rect)
            rect.intersect(0, 0, w, h) && rect.contains(x, y)
        }
        if (hitEntries.isEmpty()) return false
        if (hitEntries.any { ClickFallback.mayBeOutward(it.element.name, it.locator.resourceId, clickable = it.element.clickable) }) {
            return false
        }
        val seen = HashSet<AccessibilityNodeInfo>()
        val candidates = mutableListOf<ClickFallback.Candidate<AccessibilityNodeInfo>>()
        for (entry in hitEntries) {
            val target = ancestorOrSelf(entry.node) { isClickableTarget(it) } ?: continue
            if (!seen.add(target) || !target.isVisibleToUser) continue
            target.getBoundsInScreen(rect)
            if (!rect.intersect(0, 0, w, h) || rect.isEmpty) continue
            candidates += ClickFallback.Candidate(
                item = target,
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                label = ScreenReader.labelOf(target).ifBlank { entry.element.name.ifBlank { null } },
                resourceId = target.viewIdResourceName ?: entry.locator.resourceId,
                scrollable = target.isScrollable,
                webView = target.className == AndroidScreen.WEB_VIEW,
            )
        }
        val picked = ClickFallback.pickTarget(x, y, w, h, candidates) ?: return false
        clock.mark()
        return picked.injectClick(displayId)
    }

    private suspend fun click(node: AccessibilityNodeInfo): Boolean {
        val target = ancestorOrSelf(node) { isClickableTarget(it) }
        if (target != null && target.injectClick(displayId)) return true
        val rect = clearOfKeyboard(Rect().also(node::getBoundsInScreen)) ?: return false
        return touch(pacing.within(rect.left, rect.top, rect.right, rect.bottom)).sent
    }

    private fun imeBounds(): Rect? {
        val w = windows().firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        return Rect().also(w::getBoundsInScreen).takeUnless { it.isEmpty }
    }

    private fun imeBox(): List<Int>? {
        val r = imeBounds() ?: return null
        val (w, h) = dimensions()
        return listOf(normalize(r.left, w), normalize(r.top, h), normalize(r.right, w), normalize(r.bottom, h))
    }

    private fun imePixels(): List<Int>? = imeBounds()?.let { listOf(it.left, it.top, it.right, it.bottom) }

    private fun clearOfKeyboard(rect: Rect): Rect? =
        ClickFallback.clearOfKeyboard(imePixels(), listOf(rect.left, rect.top, rect.right, rect.bottom))?.let { (l, t, r, b) -> Rect(l, t, r, b) }

    private fun underKeyboard(x: Int, y: Int): Boolean = ClickFallback.underKeyboard(imePixels(), x, y)

    private fun gestureTarget(vararg points: Pair<Int, Int>): () -> Boolean {
        val service = liveA11y() ?: return { false }
        val current = service.gestureWindow(displayId, points.asList())
        return { active && !handedOver() && current() }
    }

    private suspend fun touchIn(rect: Rect): GestureDelivery =
        touch(pacing.within(rect.left, rect.top, rect.right, rect.bottom))

    private suspend fun tapAt(x: Int, y: Int): GestureDelivery = touch(pacing.near(x, y))

    private suspend fun touch(at: Pair<Int, Int>): GestureDelivery {
        val service = liveA11y() ?: return GestureDelivery.NOT_SENT
        val valid = gestureTarget(at)
        delay(pacing.approach())
        return service.tapsResult(displayId, at.first.toFloat(), at.second.toFloat(), 1, pacing.press(), 0, valid)
    }

    private suspend fun doubleTapAt(at: Pair<Int, Int>): GestureDelivery {
        val service = liveA11y() ?: return GestureDelivery.NOT_SENT
        val valid = gestureTarget(at)
        delay(pacing.approach())
        return service.tapsResult(displayId, at.first.toFloat(), at.second.toFloat(), 2, pacing.doublePress(), pacing.doubleGap(), valid)
    }

    private suspend fun holdAt(at: Pair<Int, Int>, holdMs: Long): GestureDelivery =
        drag(listOf(at, at), holdMs.coerceAtLeast(1), bow = false)

    private suspend fun drag(points: List<Pair<Int, Int>>, durationMs: Long, bow: Boolean): GestureDelivery {
        val service = liveA11y() ?: return GestureDelivery.NOT_SENT
        val valid = gestureTarget(points.first())
        if (!pacing.paced) return service.gestureResult(displayId, listOf(pathOf(points)), durationMs, valid)
        delay(pacing.approach())
        val (w, h) = dimensions()
        val stroke = pacing.stroke(points.map { it.first.toDouble() to it.second.toDouble() }, durationMs, bow, w to h)
        val path = pathOf(stroke.points.map { it.x.roundToInt() to it.y.roundToInt() })
        return service.gestureResult(displayId, listOf(path), stroke.durationMs, valid)
    }

    private suspend fun multiFinger(paths: List<List<Pair<Int, Int>>>, durationMs: Long): GestureDelivery {
        val service = liveA11y() ?: return GestureDelivery.NOT_SENT
        val valid = gestureTarget(*paths.map { it.first() }.toTypedArray())
        delay(pacing.approach())
        return service.gestureResult(displayId, paths.map(::pathOf), pacing.duration(durationMs), valid)
    }

    private fun pathOf(points: List<Pair<Int, Int>>) = Path().apply {
        moveTo(points.first().first.toFloat(), points.first().second.toFloat())
        points.drop(1).forEach { lineTo(it.first.toFloat(), it.second.toFloat()) }
    }

    internal companion object {
        const val TAG = "MikaDirectA11y"
        const val A11Y_UNAVAILABLE = "accessibility_unavailable"
        const val KEY_UNSUPPORTED_DIRECT = "key_unsupported_direct"
        const val SHOT_CACHE_MS = 750L

        internal fun isFreshCachedShot(
            cachedRevision: Long?,
            currentRevision: Long?,
            takenAtMs: Long,
            nowMs: Long,
            ttlMs: Long = SHOT_CACHE_MS,
        ): Boolean = cachedRevision != null && cachedRevision == currentRevision && nowMs - takenAtMs < ttlMs

        private val COVERED = ActionResult.Failed(
            "keyboard_covered",
            "Hide the keyboard (e.g. press Back) and read the screen again before tapping.",
        )
    }
}
