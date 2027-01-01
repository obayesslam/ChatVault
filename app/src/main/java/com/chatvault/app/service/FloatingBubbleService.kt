package com.chatvault.app.service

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
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.chatvault.app.MainActivity
import com.chatvault.app.R
import com.chatvault.app.util.CrashLogger
import com.chatvault.app.util.PermissionUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground service rendering the calm, palette-matched floating capture bubble (v4).
 * - Bubble-side calibration: the half of the screen where you leave the bubble
 *   when tapping Save becomes your calibrated "Me" side for that session/app.
 * - Optional Media toggle (OFF by default): requests one-time MediaProjection consent
 *   at session start when ON.
 * - Includes a quick diagnostic "Dump" chip to export the raw node tree.
 */
class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private var rootContainer: LinearLayout? = null
    private var mainBubbleView: TextView? = null
    private var saveButtonView: TextView? = null
    private var modeToggleView: TextView? = null
    private var mediaToggleView: TextView? = null
    private var dumpButtonView: TextView? = null
    private var closeButtonView: TextView? = null

    private var isExpanded = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            createNotificationChannel()
            val notif = buildNotification(isCapturing = false, count = 0, appName = "")
            startForegroundWithType(notif, includeMediaProjection = false)
            setupBubbleView()
            CaptureState.setBubbleVisible(true)
            observeCaptureState()
        } catch (t: Throwable) {
            CrashLogger.log(this, "FloatingBubbleService", "Failed to start bubble service", t)
            CaptureState.setBubbleVisible(false)
            Toast.makeText(
                this,
                "Could not show bubble: ${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
            stopSelf()
        }
    }

    /**
     * On Android 14+ (API 34+), calling the 2-arg `startForeground(id, notif)` attempts
     * to activate ALL declared `foregroundServiceType` flags — including `mediaProjection`,
     * which throws SecurityException until the user grants screen-capture consent.
     * Always start with `SPECIAL_USE` only, and add `MEDIA_PROJECTION` only after consent.
     */
    private fun startForegroundWithType(notification: Notification, includeMediaProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && includeMediaProjection) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun setMediaProjectionForeground(enabled: Boolean): Boolean {
        return try {
            val notif = buildNotification(
                isCapturing = CaptureState.isCapturing.value,
                count = CaptureState.messageCount.value,
                appName = CaptureState.targetAppName.value
            )
            startForegroundWithType(notif, includeMediaProjection = enabled)
            true
        } catch (t: Throwable) {
            CrashLogger.log(this, "FloatingBubbleService", "Failed to update FGS mediaProjection=$enabled", t)
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAPTURE -> ChatCaptureAccessibilityService.instance?.endCaptureSession()
            ACTION_HIDE_BUBBLE -> {
                ChatCaptureAccessibilityService.instance?.endCaptureSession()
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        snapToNearestEdge()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        CaptureState.setBubbleVisible(false)
        MediaCaptureHelper.stopProjection()
        rootContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        rootContainer = null
        serviceScope.cancel()
    }

    private fun observeCaptureState() {
        serviceScope.launch {
            combine(
                CaptureState.isCapturing,
                CaptureState.messageCount,
                CaptureState.targetAppName
            ) { capturing, count, appName ->
                Triple(capturing, count, appName)
            }
                .distinctUntilChanged()
                .collect { (capturing, count, appName) ->
                    updateBubbleAppearance(capturing, count)
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(capturing, count, appName))
                }
        }
    }

    private fun setupBubbleView() {
        val density = resources.displayMetrics.density
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).toInt()
            y = (220 * density).toInt()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val sizePx = (52 * density).toInt()
        val bubble = TextView(this).apply {
            text = "CV"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            background = circleDrawable(COLOR_PRIMARY_GREEN)
            elevation = 6f * density
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }

        val saveBtn = createActionChip(
            label = "▶ ${getString(R.string.bubble_save)}",
            bgColor = COLOR_RECORD_RED
        ).apply {
            visibility = View.GONE
            alpha = 0f
            setOnClickListener { onSaveClicked() }
        }

        val modeBtn = createActionChip(
            label = modeChipLabel(CaptureState.captureMode.value),
            bgColor = COLOR_PRIMARY_GREEN
        ).apply {
            visibility = View.GONE
            alpha = 0f
            setOnClickListener {
                val next = if (CaptureState.captureMode.value == CaptureState.CaptureMode.TEXT) {
                    CaptureState.CaptureMode.SCREENSHOT
                } else {
                    CaptureState.CaptureMode.TEXT
                }
                CaptureState.setCaptureMode(next)
                text = modeChipLabel(next)
                // Media toggle only applies to Text mode
                mediaToggleView?.visibility = if (isExpanded && next == CaptureState.CaptureMode.TEXT) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            }
        }

        val mediaBtn = createActionChip(
            label = mediaChipLabel(CaptureState.captureMediaEnabled.value),
            bgColor = COLOR_CLAY_ACCENT
        ).apply {
            visibility = View.GONE
            alpha = 0f
            setOnClickListener {
                val next = !CaptureState.captureMediaEnabled.value
                CaptureState.setCaptureMediaEnabled(next)
                text = mediaChipLabel(next)
            }
        }

        val dumpBtn = createActionChip(
            label = "Dump",
            bgColor = COLOR_CLOSE_INK
        ).apply {
            visibility = View.GONE
            alpha = 0f
            setOnClickListener {
                setExpanded(false)
                ChatCaptureAccessibilityService.instance?.exportDiagnosticTreeDump(this@FloatingBubbleService)
                    ?: Toast.makeText(
                        this@FloatingBubbleService,
                        getString(R.string.perm_accessibility_title),
                        Toast.LENGTH_SHORT
                    ).show()
            }
        }

        val closeBtn = createActionChip(
            label = "✕",
            bgColor = COLOR_CLOSE_INK
        ).apply {
            visibility = View.GONE
            alpha = 0f
            setOnClickListener {
                setExpanded(false)
                stopSelf()
            }
        }

        container.addView(bubble)
        container.addView(saveBtn)
        container.addView(modeBtn)
        container.addView(mediaBtn)
        container.addView(dumpBtn)
        container.addView(closeBtn)

        attachDragAndTapListener(bubble)

        rootContainer = container
        mainBubbleView = bubble
        saveButtonView = saveBtn
        modeToggleView = modeBtn
        mediaToggleView = mediaBtn
        dumpButtonView = dumpBtn
        closeButtonView = closeBtn

        windowManager.addView(container, layoutParams)
    }

    private fun modeChipLabel(mode: CaptureState.CaptureMode): String =
        if (mode == CaptureState.CaptureMode.SCREENSHOT) "Mode: Shot" else "Mode: Text"

    /**
     * Temporarily hides/shows the floating bubble overlay so Screenshot mode
     * frames do not include the bubble itself.
     */
    fun setBubbleTemporarilyHidden(hidden: Boolean) {
        serviceScope.launch {
            rootContainer?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    private fun mediaChipLabel(enabled: Boolean): String =
        if (enabled) "Media: ON" else "Media: OFF"

    private fun createActionChip(label: String, bgColor: Int): TextView {
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (8 * density).toInt()
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f * density
                setColor(bgColor)
            }
            elevation = 4f * density
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (6 * density).toInt()
            }
        }
    }

    private fun circleDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun attachDragAndTapListener(view: View) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    layoutParams.x = initialX + dx
                    layoutParams.y = initialY + dy
                    rootContainer?.let { windowManager.updateViewLayout(it, layoutParams) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onBubbleTapped()
                    } else {
                        snapToNearestEdge()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToNearestEdge() {
        val container = rootContainer ?: return
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val density = resources.displayMetrics.density
        val margin = (12 * density).toInt()

        layoutParams.x = if (layoutParams.x < screenWidth / 2) {
            margin
        } else {
            (screenWidth - container.width - margin).coerceAtLeast(margin)
        }
        layoutParams.y = layoutParams.y.coerceIn(
            margin,
            (screenHeight - container.height - margin).coerceAtLeast(margin)
        )
        try {
            windowManager.updateViewLayout(container, layoutParams)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun currentCalibratedSide(): String {
        val screenWidth = resources.displayMetrics.widthPixels
        val bubbleCenterX = layoutParams.x + (mainBubbleView?.width ?: 0) / 2
        return if (bubbleCenterX < screenWidth / 2) "left" else "right"
    }

    private fun onBubbleTapped() {
        if (CaptureState.isCapturing.value) {
            ChatCaptureAccessibilityService.instance?.endCaptureSession()
            setExpanded(false)
        } else {
            val expanding = !isExpanded
            setExpanded(expanding)
        }
    }

    private fun onSaveClicked() {
        setExpanded(false)
        if (!PermissionUtils.isAccessibilityEnabled(this)) {
            Toast.makeText(this, getString(R.string.perm_accessibility_title), Toast.LENGTH_LONG).show()
            PermissionUtils.openAccessibilitySettings(this)
            return
        }
        val service = ChatCaptureAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, getString(R.string.perm_accessibility_desc), Toast.LENGTH_LONG).show()
            PermissionUtils.openAccessibilitySettings(this)
            return
        }

        // Bubble position no longer calibrates sender side: explicit message
        // container ids (AI chats) and standard alignment (WhatsApp etc.)
        // decide Me/Them, so parking the bubble on the "wrong" side is safe.
        val userSide = "right"
        val isScreenshotMode = CaptureState.captureMode.value == CaptureState.CaptureMode.SCREENSHOT
        val wantsMedia = isScreenshotMode || CaptureState.captureMediaEnabled.value

        fun launchSession() {
            service.beginCaptureSession(userSide) { started ->
                if (!started) {
                    serviceScope.launch {
                        Toast.makeText(
                            this@FloatingBubbleService,
                            "Open a chat app first, then tap Save.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else if (isScreenshotMode) {
                    serviceScope.launch {
                        Toast.makeText(
                            this@FloatingBubbleService,
                            "Screenshot mode active — scroll slowly. Long chats use more storage.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        if (wantsMedia && !MediaCaptureHelper.isActive()) {
            MediaCaptureConsentActivity.request(this) { granted ->
                if (!granted) {
                    if (isScreenshotMode) {
                        serviceScope.launch {
                            Toast.makeText(
                                this@FloatingBubbleService,
                                "Screen capture permission is required for Screenshot mode.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@request
                    }
                    CaptureState.setCaptureMediaEnabled(false)
                    serviceScope.launch {
                        mediaToggleView?.text = mediaChipLabel(false)
                    }
                }
                launchSession()
            }
        } else {
            launchSession()
        }
    }

    private fun setExpanded(expand: Boolean) {
        isExpanded = expand
        val showMediaChip = CaptureState.captureMode.value == CaptureState.CaptureMode.TEXT
        val chips = listOfNotNull(
            saveButtonView,
            modeToggleView,
            if (showMediaChip) mediaToggleView else null,
            dumpButtonView,
            closeButtonView
        )
        if (expand) {
            if (!showMediaChip) mediaToggleView?.visibility = View.GONE
            chips.forEach { chip ->
                chip.visibility = View.VISIBLE
                chip.animate().alpha(1f).setDuration(150).start()
            }
        } else {
            listOfNotNull(saveButtonView, modeToggleView, mediaToggleView, dumpButtonView, closeButtonView)
                .forEach { chip ->
                    chip.animate().alpha(0f).setDuration(120).withEndAction {
                        if (!isExpanded) chip.visibility = View.GONE
                    }.start()
                }
        }
    }

    private fun updateBubbleAppearance(isCapturing: Boolean, count: Int) {
        val bubble = mainBubbleView ?: return
        if (isCapturing) {
            setExpanded(false)
            bubble.background = circleDrawable(COLOR_RECORD_RED)
            bubble.text = count.toString()
        } else {
            bubble.background = circleDrawable(COLOR_PRIMARY_GREEN)
            bubble.text = "CV"
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_bubble_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_bubble_desc)
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isCapturing: Boolean, count: Int, appName: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (isCapturing) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, FloatingBubbleService::class.java).apply { action = ACTION_STOP_CAPTURE },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder
                .setContentTitle(getString(R.string.notif_capturing_title, count))
                .setContentText(getString(R.string.notif_capturing_text, appName.ifBlank { "chat" }))
                .addAction(0, getString(R.string.notif_action_stop), stopIntent)
        } else {
            val hideIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, FloatingBubbleService::class.java).apply { action = ACTION_HIDE_BUBBLE },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder
                .setContentTitle(getString(R.string.notif_bubble_active_title))
                .setContentText(getString(R.string.notif_bubble_active_text))
                .addAction(0, getString(R.string.notif_action_hide), hideIntent)
        }

        return builder.build()
    }

    companion object {
        @Volatile
        var instance: FloatingBubbleService? = null
            private set

        private const val CHANNEL_ID = "chatvault_bubble_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP_CAPTURE = "com.chatvault.app.ACTION_STOP_CAPTURE"
        private const val ACTION_HIDE_BUBBLE = "com.chatvault.app.ACTION_HIDE_BUBBLE"

        private val COLOR_PRIMARY_GREEN = Color.parseColor("#2F5D50")
        private val COLOR_RECORD_RED = Color.parseColor("#B5443C")
        private val COLOR_CLAY_ACCENT = Color.parseColor("#C08552")
        private val COLOR_CLOSE_INK = Color.parseColor("#3D3931")

        fun start(context: Context) {
            try {
                val intent = Intent(context, FloatingBubbleService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                CrashLogger.log(context, "FloatingBubbleService", "start() failed", t)
                Toast.makeText(
                    context,
                    "Could not start bubble service: ${t.message ?: t.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, FloatingBubbleService::class.java))
            } catch (t: Throwable) {
                CrashLogger.log(context, "FloatingBubbleService", "stop() failed", t)
            }
        }
    }
}
