package com.chatvault.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.FileProvider
import com.chatvault.app.ChatVaultApp
import com.chatvault.app.data.entity.MessageEntity
import com.chatvault.app.util.AppNameResolver
import com.chatvault.app.util.MessageDeduplicator
import com.chatvault.app.util.NodeTextExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

@OptIn(FlowPreview::class)
class ChatCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deduplicator = MessageDeduplicator()
    private val screenshotCapturer = ScreenshotCapturer()
    private val scanMutex = Mutex()
    private var lastDefaultTitle: String = ""
    @Volatile
    private var lastScrollDirection = MessageDeduplicator.ScrollDirection.UNKNOWN
    @Volatile
    private var lastScrollEventTime = 0L
    @Volatile
    private var screenshotDirty = false
    private var screenshotTickerJob: kotlinx.coroutines.Job? = null
    private var lastScreenshotFrameAt = 0L
    private var screenshotStorageWarned = false

    private val eventSignal = MutableSharedFlow<String>(extraBufferCapacity = 64)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        val selfCheckPassed = MessageDeduplicator.runOrderingSelfCheck()
        android.util.Log.i("ChatVault", "LCS ordering self-check passed: $selfCheckPassed")

        serviceScope.launch {
            eventSignal
                .sample(THROTTLE_MS)
                .collect { pkg ->
                    processSnapshotOffMain(pkg)
                }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!CaptureState.isCapturing.value) return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName) return

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            lastScrollEventTime = System.currentTimeMillis()
            val deltaY = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                event.scrollDeltaY
            } else {
                0
            }
            if (deltaY < 0) lastScrollDirection = MessageDeduplicator.ScrollDirection.UP
            else if (deltaY > 0) lastScrollDirection = MessageDeduplicator.ScrollDirection.DOWN

            if (CaptureState.captureMode.value == CaptureState.CaptureMode.SCREENSHOT) {
                scheduleScreenshotCapture(pkg)
                return
            }
        }

        if (CaptureState.captureMode.value == CaptureState.CaptureMode.SCREENSHOT) {
            return
        }

        eventSignal.tryEmit(pkg)
    }

    private fun scheduleScreenshotCapture(pkg: String) {
        val lockedPkg = CaptureState.targetPackageName.value
        if (lockedPkg != null && pkg != lockedPkg) {
            CaptureState.setPausedOtherApp(true)
            return
        }
        CaptureState.setPausedOtherApp(false)

        // Never cancel an in-flight capture on every scroll event — that starved
        // capture during continuous scrolling! Just mark dirty and let the ticker
        // grab overlapping frames at a steady cadence.
        screenshotDirty = true
        ensureScreenshotTicker()
    }

    private fun ensureScreenshotTicker() {
        if (screenshotTickerJob?.isActive == true) return
        screenshotTickerJob = serviceScope.launch {
            while (CaptureState.isCapturing.value &&
                CaptureState.captureMode.value == CaptureState.CaptureMode.SCREENSHOT
            ) {
                if (screenshotDirty) {
                    val now = System.currentTimeMillis()
                    val sinceLastFrame = now - lastScreenshotFrameAt
                    val sinceLastScroll = now - lastScrollEventTime

                    // Capture immediately if enough time elapsed mid-scroll OR if scrolling just settled.
                    if (sinceLastFrame >= SCREENSHOT_INTERVAL_MS || sinceLastScroll >= SCREENSHOT_SETTLE_MS) {
                        screenshotDirty = false
                        lastScreenshotFrameAt = now
                        captureOneScreenshotFrame()
                    }
                }
                kotlinx.coroutines.delay(SCREENSHOT_TICK_MS)
            }
        }
    }

    private suspend fun captureOneScreenshotFrame() {
        if (!CaptureState.isCapturing.value) return
        if (CaptureState.captureMode.value != CaptureState.CaptureMode.SCREENSHOT) return
        if (!MediaCaptureHelper.isActive()) return
        val sessionId = CaptureState.activeSessionId.value ?: return

        // Temporarily hide the floating bubble so it doesn't cover messages in the screenshot.
        FloatingBubbleService.instance?.setBubbleTemporarilyHidden(true)
        kotlinx.coroutines.delay(50L)

        val deferred = kotlinx.coroutines.CompletableDeferred<android.graphics.Bitmap?>()
        MediaCaptureHelper.captureFullFrame { bmp ->
            deferred.complete(bmp)
        }
        val bitmap = deferred.await()
        FloatingBubbleService.instance?.setBubbleTemporarilyHidden(false)
        if (bitmap == null) return

        scanMutex.withLock {
            if (!CaptureState.isCapturing.value) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return
            }
            val result = screenshotCapturer.processAndSave(applicationContext, sessionId, bitmap)
                ?: return
            val repo = (application as ChatVaultApp).repository
            val now = System.currentTimeMillis()
            val entity = MessageEntity(
                sessionId = sessionId,
                text = "[Screenshot #${result.frameNumber}]",
                capturedAt = now,
                orderIndex = result.frameNumber * 10,
                contentHash = "shot_${sessionId}_${result.frameNumber}",
                mediaPlaceholder = "[screenshot]",
                mediaPath = result.filePath,
                sender = MessageEntity.SENDER_UNKNOWN
            )
            repo.saveMessagesBatch(
                sessionId = sessionId,
                newMessages = listOf(entity),
                rebalancedOrders = emptyList(),
                newTotalCount = result.frameNumber
            )
            CaptureState.updateMessageCount(result.frameNumber)

            if (!screenshotStorageWarned && result.totalSessionBytes >= ScreenshotCapturer.STORAGE_WARNING_BYTES) {
                screenshotStorageWarned = true
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        applicationContext,
                        "This screenshot session is over 25 MB. Consider stopping and starting a new part.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private suspend fun processSnapshotOffMain(pkg: String) {
        if (!CaptureState.isCapturing.value) return

        val lockedPkg = CaptureState.targetPackageName.value
        if (lockedPkg != null && pkg != lockedPkg) {
            CaptureState.setPausedOtherApp(true)
            return
        }
        CaptureState.setPausedOtherApp(false)

        val sessionId = CaptureState.activeSessionId.value ?: return
        val root = rootInActiveWindow ?: return
        val dm = resources.displayMetrics
        val userSide = CaptureState.userSide.value

        val extraction = try {
            NodeTextExtractor.extract(root, dm.widthPixels, dm.heightPixels, userSide)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }

        // Only capture media frames when user enabled the toggle AND scrolling has settled (~400ms).
        val canCaptureMediaNow = CaptureState.captureMediaEnabled.value &&
            MediaCaptureHelper.isActive() &&
            (System.currentTimeMillis() - lastScrollEventTime) > MEDIA_SETTLE_MS

        val boundsByHash = if (canCaptureMediaNow) {
            extraction.messages
                .filter { it.mediaPlaceholder != null }
                .associate { msg ->
                    val key = "MEDIA|${MessageDeduplicator.normalize(msg.text)}|${msg.sender}"
                    MessageDeduplicator.sha256Short(key) to Rect(msg.leftX, msg.topY, msg.rightX, msg.bottomY)
                }
        } else {
            emptyMap()
        }

        scanMutex.withLock {
            if (!CaptureState.isCapturing.value) return
            val repo = (application as ChatVaultApp).repository

            if (!extraction.chatTitle.isNullOrBlank() && lastDefaultTitle.isNotEmpty()) {
                repo.updateSessionTitleIfDefault(sessionId, extraction.chatTitle, lastDefaultTitle)
            }

            val merge = deduplicator.merge(extraction.messages, lastScrollDirection)
            if (merge.insertedItems.isEmpty() && merge.rebalancedExisting.isEmpty()) return

            val now = System.currentTimeMillis()
            val entities = merge.insertedItems.map { item ->
                MessageEntity(
                    sessionId = sessionId,
                    text = item.text,
                    capturedAt = now,
                    orderIndex = item.orderIndex,
                    contentHash = item.hash,
                    mediaPlaceholder = item.mediaPlaceholder,
                    sender = item.sender
                )
            }

            val insertedIds = repo.saveMessagesBatch(
                sessionId = sessionId,
                newMessages = entities,
                rebalancedOrders = merge.rebalancedExisting,
                newTotalCount = merge.totalCount
            )
            deduplicator.bindInsertedIds(merge.insertedItems, insertedIds)
            CaptureState.updateMessageCount(merge.totalCount)

            // Fire off single-frame cropped media capture for any newly added media bubbles.
            if (canCaptureMediaNow && boundsByHash.isNotEmpty()) {
                merge.insertedItems.forEachIndexed { idx, item ->
                    val id = insertedIds.getOrNull(idx) ?: return@forEachIndexed
                    val rect = boundsByHash[item.hash] ?: return@forEachIndexed
                    MediaCaptureHelper.captureRegion(applicationContext, sessionId, rect) { path ->
                        if (path != null) {
                            serviceScope.launch {
                                repo.updateMediaPath(id, path)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        MediaCaptureHelper.stopProjection()
        serviceScope.cancel()
    }

    fun beginCaptureSession(userSide: String, onStarted: (Boolean) -> Unit) {
        val root = rootInActiveWindow
        val rawPkg = root?.packageName?.toString()
        val targetPkg = if (rawPkg != null && rawPkg != packageName) rawPkg else null

        if (targetPkg == null) {
            @Suppress("DEPRECATION")
            root?.recycle()
            onStarted(false)
            return
        }

        // Remember user's calibrated side per app for next time.
        val prefs = getSharedPreferences("chatvault_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("side_$targetPkg", userSide).apply()

        val appName = AppNameResolver.resolve(this, targetPkg)
        val dm = resources.displayMetrics
        val initialExtraction = try {
            NodeTextExtractor.extract(root, dm.widthPixels, dm.heightPixels, userSide)
        } finally {
            @Suppress("DEPRECATION")
            root?.recycle()
        }

        val defaultTitle = "$appName Chat"
        lastDefaultTitle = defaultTitle
        val title = initialExtraction.chatTitle?.takeIf { it.isNotBlank() } ?: defaultTitle

        serviceScope.launch {
            val isScreenshotMode = CaptureState.captureMode.value == CaptureState.CaptureMode.SCREENSHOT
            scanMutex.withLock {
                deduplicator.reset()
                screenshotCapturer.reset()
                screenshotStorageWarned = false
                val repo = (application as ChatVaultApp).repository
                val sessionId = repo.startSession(
                    title = title,
                    packageName = targetPkg,
                    appName = appName,
                    userSide = userSide
                )
                CaptureState.startCapturing(sessionId, targetPkg, appName, userSide)

                if (!isScreenshotMode) {
                    val merge = deduplicator.merge(initialExtraction.messages, lastScrollDirection)
                    if (merge.insertedItems.isNotEmpty()) {
                        val now = System.currentTimeMillis()
                        val entities = merge.insertedItems.map { item ->
                            MessageEntity(
                                sessionId = sessionId,
                                text = item.text,
                                capturedAt = now,
                                orderIndex = item.orderIndex,
                                contentHash = item.hash,
                                mediaPlaceholder = item.mediaPlaceholder,
                                sender = item.sender
                            )
                        }
                        val insertedIds = repo.saveMessagesBatch(
                            sessionId = sessionId,
                            newMessages = entities,
                            rebalancedOrders = emptyList(),
                            newTotalCount = merge.totalCount
                        )
                        deduplicator.bindInsertedIds(merge.insertedItems, insertedIds)
                        CaptureState.updateMessageCount(merge.totalCount)
                    }
                }
            }
            onStarted(true)
            if (isScreenshotMode) {
                kotlinx.coroutines.delay(150L)
                lastScreenshotFrameAt = System.currentTimeMillis()
                screenshotDirty = false
                captureOneScreenshotFrame()
                ensureScreenshotTicker()
            }
        }
    }

    fun endCaptureSession() {
        val sessionId = CaptureState.activeSessionId.value
        screenshotTickerJob?.cancel()
        screenshotTickerJob = null
        screenshotDirty = false
        FloatingBubbleService.instance?.setBubbleTemporarilyHidden(false)
        CaptureState.stopCapturing()
        MediaCaptureHelper.stopProjection()
        lastDefaultTitle = ""
        serviceScope.launch {
            scanMutex.withLock {
                deduplicator.reset()
                screenshotCapturer.reset()
                screenshotStorageWarned = false
            }
            if (sessionId != null) {
                val repo = (application as ChatVaultApp).repository
                repo.finishSession(sessionId)
            }
        }
    }

    /**
     * Exports a raw diagnostic accessibility node tree dump for the current active window.
     */
    fun exportDiagnosticTreeDump(context: Context) {
        val root = rootInActiveWindow ?: return
        val dump = try {
            NodeTextExtractor.dumpNodeTree(root)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportsDir, "chatvault_node_dump_${System.currentTimeMillis()}.txt")
        file.writeText(dump, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Share node dump")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    companion object {
        private const val THROTTLE_MS = 180L
        private const val MEDIA_SETTLE_MS = 400L
        private const val SCREENSHOT_TICK_MS = 100L
        private const val SCREENSHOT_SETTLE_MS = 320L
        private const val SCREENSHOT_INTERVAL_MS = 450L

        @Volatile
        var instance: ChatCaptureAccessibilityService? = null
            private set
    }
}
