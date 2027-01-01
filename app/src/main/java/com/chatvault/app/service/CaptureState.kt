package com.chatvault.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared in-process state bridging [FloatingBubbleService],
 * [ChatCaptureAccessibilityService], and the Compose UI.
 */
object CaptureState {
    private val _isBubbleVisible = MutableStateFlow(false)
    val isBubbleVisible: StateFlow<Boolean> = _isBubbleVisible.asStateFlow()

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    private val _activeSessionId = MutableStateFlow<Long?>(null)
    val activeSessionId: StateFlow<Long?> = _activeSessionId.asStateFlow()

    private val _targetPackageName = MutableStateFlow<String?>(null)
    val targetPackageName: StateFlow<String?> = _targetPackageName.asStateFlow()

    private val _targetAppName = MutableStateFlow<String>("")
    val targetAppName: StateFlow<String> = _targetAppName.asStateFlow()

    private val _messageCount = MutableStateFlow(0)
    val messageCount: StateFlow<Int> = _messageCount.asStateFlow()

    private val _isPausedOtherApp = MutableStateFlow(false)
    val isPausedOtherApp: StateFlow<Boolean> = _isPausedOtherApp.asStateFlow()

    /** Calibrated screen half representing "Me" ("left" or "right"). */
    private val _userSide = MutableStateFlow<String>("right")
    val userSide: StateFlow<String> = _userSide.asStateFlow()

    enum class CaptureMode {
        TEXT,
        SCREENSHOT
    }

    /** Optional per-session toggle for MediaProjection image/sticker capture (Text mode). */
    private val _captureMediaEnabled = MutableStateFlow(false)
    val captureMediaEnabled: StateFlow<Boolean> = _captureMediaEnabled.asStateFlow()

    /** Active capture mode chosen from the floating bubble (Text or Screenshot). */
    private val _captureMode = MutableStateFlow(CaptureMode.TEXT)
    val captureMode: StateFlow<CaptureMode> = _captureMode.asStateFlow()

    fun setBubbleVisible(visible: Boolean) {
        _isBubbleVisible.value = visible
    }

    fun setUserSide(side: String) {
        _userSide.value = side
    }

    fun setCaptureMediaEnabled(enabled: Boolean) {
        _captureMediaEnabled.value = enabled
    }

    fun setCaptureMode(mode: CaptureMode) {
        _captureMode.value = mode
    }

    fun startCapturing(sessionId: Long, packageName: String, appName: String, userSide: String) {
        _activeSessionId.value = sessionId
        _targetPackageName.value = packageName
        _targetAppName.value = appName
        _userSide.value = userSide
        _messageCount.value = 0
        _isPausedOtherApp.value = false
        _isCapturing.value = true
    }

    fun updateMessageCount(count: Int) {
        _messageCount.value = count
    }

    fun setPausedOtherApp(paused: Boolean) {
        _isPausedOtherApp.value = paused
    }

    fun stopCapturing() {
        _isCapturing.value = false
        _activeSessionId.value = null
        _targetPackageName.value = null
        _targetAppName.value = ""
        _messageCount.value = 0
        _isPausedOtherApp.value = false
    }
}
