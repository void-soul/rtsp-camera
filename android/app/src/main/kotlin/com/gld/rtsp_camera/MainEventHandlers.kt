package com.gld.rtsp_camera

import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainEventHandlers(
    private val activity: AppCompatActivity,
    private val cameraManager: CameraManager,
    private val streamManager: StreamManager,
    private val uiController: UiController,
    private val settingsManager: SettingsManager,
    private val videoProvider: H264FrameProvider
) {
    fun setupCallbacks() {
        cameraManager.callback = object : CameraManager.Callback {
            override fun onCameraBindingChanged() {
                uiController.deactivateDial()
                uiController.applyCapabilityUI()
                uiController.updatePreviewState()
            }

            override fun onLensChanged() {
                uiController.updateLensLabel()
                uiController.updateCameraControls()
            }

            override fun onCameraControlFailed() {
                uiController.deactivateDial()
                uiController.updateCameraControls()
            }

            override fun onCameraError(message: String) {
                streamManager.onCameraFailure(message)
            }
        }

        streamManager.callback = object : StreamManager.Callback {
            override fun onStarting() {
                uiController.updateFab(true)
                uiController.updateRtspAddress()
                uiController.updateCenterStatus()
            }

            override fun onClientIpChanged(ip: String?) {
                uiController.tvClientIp.text = if (ip != null) "● $ip" else ""
                uiController.tvClientIp.visibility = if (ip == null) View.GONE else View.VISIBLE
                if (ip == null) uiController.updateTransportLabel(null)
                // Flash red border when client disconnects while streaming is active
                if (ip == null && streamManager.isStreaming()) {
                    uiController.startAlertBorder()
                } else if (ip != null) {
                    uiController.stopAlertBorder()
                }
            }

            override fun onStreamingChanged(streaming: Boolean) {
                if (streaming) {
                    uiController.startStatusUpdater()
                } else {
                    uiController.stopStatusUpdater()
                    uiController.tvClientIp.text = ""
                    uiController.tvClientIp.visibility = View.GONE
                    uiController.stopAlertBorder()
                }
                (activity as? MainActivity)?.updateSyncService()
                uiController.updateTransportLabel(null)
                uiController.updateRtspAddress()
                uiController.updateFab(streaming)
                uiController.updatePreviewState()
                uiController.updateCenterStatus()
            }

            override fun onTransportNegotiated(transport: String) {
                uiController.updateTransportLabel(transport)
            }

            override fun onStreamError(message: String) {
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }

            override fun onWarning(message: String?) { uiController.updateWarning(message) }
        }

        uiController.callback = object : UiController.Callback {
            override fun onStartStreaming() {
                if (settingsManager.recordToDisk) (activity as? MainActivity)?.confirmRecording()
                else streamManager.startAll()
            }
            override fun onStopStreaming() { streamManager.stopAll() }
            override fun onToggleFlash() {
                cameraManager.setTorch(!cameraManager.isTorchOn)
                uiController.updateTogglesUI()
            }
            override fun onToggleAudio() {
                settingsManager.audioEnabled = !settingsManager.audioEnabled
                uiController.updateTogglesUI()
                val mic = android.Manifest.permission.RECORD_AUDIO
                if (settingsManager.audioEnabled && activity.checkSelfPermission(mic) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(arrayOf(mic), 102)
                }
            }
            override fun onTogglePreview() {
                settingsManager.previewEnabled = !settingsManager.previewEnabled
                uiController.updatePreviewState()
                uiController.updateTogglesUI()
                cameraManager.bindCameraUseCases()
                (activity as? MainActivity)?.let {
                    if (settingsManager.previewEnabled) it.wakeUpScreen() else it.resetDimTimer()
                }
            }
            override fun onCopyRtspUrl() { uiController.copyRtspAddress() }
            override fun onNetworkSettingsChanged() { uiController.updateRtspAddress() }
            override fun onResolutionChanged() {
                if (streamManager.isStreaming()) {
                    // The RES control is disabled while streaming; ignore any stray event
                    Log.w("MainEventHandlers", "Resolution change ignored while streaming")
                } else {
                    // 未推流：直接重新绑定摄像头即可
                    cameraManager.bindCameraUseCases()
                }
            }
            override fun onFpsChanged(fps: Int) { streamManager.setFramerate(fps); cameraManager.applyCamera2Options() }
            override fun onStabilizationChanged() { cameraManager.applyCamera2Options() }
            override fun onCodecChanged(codec: String) {
                Log.d("MainEventHandlers", "Codec changed to: $codec")
            }
            override fun getActiveCodec(): String = streamManager.getActiveCodecName()
            override fun onWbOrFilterChanged() { cameraManager.applyCamera2Options(); uiController.updateCameraControls() }
            override fun onFocusDialChanged(distance: Float) { cameraManager.setFocus(distance) }
            override fun onResetAutoFocus() { cameraManager.setFocus(null); uiController.updateCameraControls() }
            override fun isStreaming(): Boolean = streamManager.isStreaming()
            override fun isStarting(): Boolean = streamManager.isStarting()
            override fun updateEncoderBitrate() { streamManager.updateBitrate() }
            override fun onGopChanged() { streamManager.updateGop() }
            override fun onQueueCapacityChanged(capacity: Int) {
                videoProvider.setQueueCapacity(capacity)
            }
        }
    }

    fun setupListeners() {
        uiController.apply {
            fabAction.setOnClickListener { if (!streamManager.isStreaming()) callback?.onStartStreaming() else callback?.onStopStreaming() }
            btnFlip.setOnClickListener { showLensMenu() }
        }
        activity.findViewById<View>(android.R.id.content).setOnClickListener { uiController.toggleUI() }
        uiController.surfaceView.setOnClickListener { uiController.toggleUI() }
        uiController.btnFlash.setOnClickListener { uiController.callback?.onToggleFlash() }
        uiController.btnAudio.setOnClickListener { uiController.callback?.onToggleAudio() }
        uiController.btnPreview.setOnClickListener { uiController.callback?.onTogglePreview() }
        uiController.btnSettings.setOnClickListener { uiController.showSettings(it) }
        uiController.btnPerfToggle.setOnClickListener { uiController.togglePerfMonitor() }
        uiController.btnHelp.setOnClickListener { uiController.showHelpDialog() }

        activity.findViewById<View>(R.id.btnParamZoomLayout).setOnClickListener { uiController.activateDial("zoom") }
        activity.findViewById<View>(R.id.btnParamExpLayout).setOnClickListener { uiController.activateDial("ev") }
        activity.findViewById<View>(R.id.btnParamFocusLayout).setOnClickListener { uiController.activateDial("focus") }

        uiController.tvBitrate.setOnClickListener { uiController.showBitratePopup(it as View) }
        uiController.tvFps.setOnClickListener { uiController.showFpsPopup(it as View) }
        uiController.tvGop.setOnClickListener { uiController.showGopPopup(it as View) }
        uiController.tvQueue.setOnClickListener { uiController.showQueuePopup(it as View) }
        uiController.tvCodec.setOnClickListener { uiController.showCodecPopup(it as View) }

        activity.findViewById<View>(R.id.btnStabLayout).setOnClickListener { uiController.toggleStabilization() }
        activity.findViewById<View>(R.id.btnWbLayout).setOnClickListener { uiController.showWbPopup(it as View) }
        activity.findViewById<View>(R.id.btnFilterLayout).setOnClickListener { uiController.showFilterPopup(it as View) }
        uiController.tvLanguage.setOnClickListener { uiController.showLanguagePopup(it as View) }
        uiController.tvResolution.setOnClickListener { uiController.showResolutionPopup(it as View) }

        activity.findViewById<View>(R.id.btnParamFocusLayout).setOnLongClickListener { uiController.deactivateDial(); uiController.callback?.onResetAutoFocus(); true }
    }
}
