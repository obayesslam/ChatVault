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
    private val scanMutex = Mutex()
    private var lastDefaultTitle: String = ""
    @Volatile
    private var lastScrollDirection = MessageDeduplicator.ScrollDirection.UNKNOWN
    @Volatile
    private var lastScrollEventTime = 0L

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
        }

        eventSignal.tryEmit(pkg)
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
            scanMutex.withLock {
                deduplicator.reset()
                val repo = (application as ChatVaultApp).repository
                val sessionId = repo.startSession(
                    title = title,
                    packageName = targetPkg,
                    appName = appName,
                    userSide = userSide
                )
                CaptureState.startCapturing(sessionId, targetPkg, appName, userSide)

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
            onStarted(true)
        }
    }

    fun endCaptureSession() {
        val sessionId = CaptureState.activeSessionId.value
        CaptureState.stopCapturing()
        MediaCaptureHelper.stopProjection()
        lastDefaultTitle = ""
        serviceScope.launch {
            scanMutex.withLock {
                deduplicator.reset()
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

        @Volatile
        var instance: ChatCaptureAccessibilityService? = null
            private set
    }
}
