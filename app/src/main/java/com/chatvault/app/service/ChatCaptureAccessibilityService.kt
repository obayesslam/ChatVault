package com.chatvault.app.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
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

/**
 * AccessibilityService that captures visible chat messages strictly on demand.
 *
 * v2 Performance Architecture:
 * - [onAccessibilityEvent] does ZERO tree traversal or DB work on the main thread.
 *   It only emits a lightweight package token into a buffered [MutableSharedFlow].
 * - A collector running on [Dispatchers.Default] samples bursts every [THROTTLE_MS]
 *   so fast scrolling is smooth while still catching every screen update quickly.
 * - Tree extraction, SHA-256 hashing, anchor-based ordering, and Room batch
 *   transactions all run off the main thread guarded by a [Mutex] to preserve order.
 */
@OptIn(FlowPreview::class)
class ChatCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deduplicator = MessageDeduplicator()
    private val scanMutex = Mutex()
    private var lastDefaultTitle: String = ""
    @Volatile
    private var lastScrollDirection = MessageDeduplicator.ScrollDirection.UNKNOWN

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
        // Never monitor silently: only capture while the user explicitly pressed Save.
        if (!CaptureState.isCapturing.value) return
        val pkg = event?.packageName?.toString() ?: return

        // Ignore ChatVault's own UI and floating bubble.
        if (pkg == packageName) return

        // Track scroll direction for anchor-less jumps.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val deltaY = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                event.scrollDeltaY
            } else {
                0
            }
            if (deltaY < 0) lastScrollDirection = MessageDeduplicator.ScrollDirection.UP
            else if (deltaY > 0) lastScrollDirection = MessageDeduplicator.ScrollDirection.DOWN
        }

        // Non-blocking enqueue so the main thread returns immediately.
        eventSignal.tryEmit(pkg)
    }

    private suspend fun processSnapshotOffMain(pkg: String) {
        if (!CaptureState.isCapturing.value) return

        // Lock capture to the single app where the session started so two chats never mix.
        val lockedPkg = CaptureState.targetPackageName.value
        if (lockedPkg != null && pkg != lockedPkg) {
            CaptureState.setPausedOtherApp(true)
            return
        }
        CaptureState.setPausedOtherApp(false)

        val sessionId = CaptureState.activeSessionId.value ?: return
        val root = rootInActiveWindow ?: return
        val dm = resources.displayMetrics

        val extraction = try {
            NodeTextExtractor.extract(root, dm.widthPixels, dm.heightPixels)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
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
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        serviceScope.cancel()
    }

    /**
     * Starts a new capture session bound to the currently active foreground app window.
     */
    fun beginCaptureSession(onStarted: (Boolean) -> Unit) {
        val root = rootInActiveWindow
        val rawPkg = root?.packageName?.toString()
        val targetPkg = if (rawPkg != null && rawPkg != packageName) rawPkg else null

        if (targetPkg == null) {
            @Suppress("DEPRECATION")
            root?.recycle()
            onStarted(false)
            return
        }

        val appName = AppNameResolver.resolve(this, targetPkg)
        val dm = resources.displayMetrics
        val initialExtraction = try {
            NodeTextExtractor.extract(root, dm.widthPixels, dm.heightPixels)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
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
                    appName = appName
                )
                CaptureState.startCapturing(sessionId, targetPkg, appName)

                val merge = deduplicator.merge(initialExtraction.messages)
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

    companion object {
        private const val THROTTLE_MS = 180L

        @Volatile
        var instance: ChatCaptureAccessibilityService? = null
            private set
    }
}
