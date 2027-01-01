package com.gld.rtsp_camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.camera.camera2.interop.Camera2Interop
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutorService

internal fun <T : Any> cameraOutputOptions(
    encoder: T?, screen: T?, remote: T?, preferRemote: Boolean = true
): List<List<T>> {
    val full = listOfNotNull(screen, encoder, remote)
    if (full.size <= 1) return listOfNotNull(full.takeIf { it.isNotEmpty() })
    return buildList {
        add(full)
        if (encoder != null && screen != null && remote != null)
            add(if (preferRemote) listOf(encoder, remote) else listOf(screen, encoder))
        add(listOfNotNull(encoder ?: screen))
    }
}

/** Decide only when building a camera session. Never change an active encoder's
 * surfaces just because a console starts or stops polling. */
internal fun reserveFinderSurface(
    encoderBound: Boolean, screen: Boolean, recording: Boolean, uhd60: Boolean,
    wanted: Boolean, width: Int, directRecordingPreview: Boolean = false
): Boolean {
    if (directRecordingPreview && recording && encoderBound) return true
    if (!useAnalysisForFinder(encoderBound, recording, uhd60)) return false
    // A spare surface supports late viewers without a decoder at up to 1080p.
    // Leave higher-resolution recordings alone unless a viewer is already active.
    return wanted || if (encoderBound) width <= 1920 else screen
}

/** A superseded CameraX request can fail after a newer request or even after a rebind. */
internal class LensRequest<T>(initial: T) {
    var value = initial
        private set
    private var revision = 0L

    fun replace(requested: T): Long {
        value = requested
        return ++revision
    }

    fun isCurrent(id: Long): Boolean = revision == id

    // CameraX resets its reported zoom and EV while going inactive. Keep the requested
    // value for the next bind, even when cancellation arrives before onStop.
    fun reject(id: Long, error: Exception, readBack: () -> T): Boolean {
        if (!isCurrent(id)) return false
        val cause = if (error is java.util.concurrent.ExecutionException) error.cause else error
        if (cause is CameraControl.OperationCanceledException || cause is java.util.concurrent.CancellationException)
            return false
        replace(readBack())
        return true
    }
}

internal class LensControls(initial: LensSettings = LensSettings()) {
    val zoom = LensRequest(initial.zoom)
    val exposure = LensRequest(initial.ev)
    val torch = LensRequest(false)
    var focus = initial.focus
    var wb = initial.wb
    var effect = initial.effect

    fun snapshot() = LensSettings(zoom.value, exposure.value, focus, wb, effect)
}

class CameraManager(
    private val activity: MainActivity,
    private val settingsManager: SettingsManager,
    private val surfaceView: PreviewView,
    private val cameraExecutor: ExecutorService
) {
    internal val orientation = CaptureOrientation(settingsManager)

    init {
        surfaceView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        surfaceView.scaleType = PreviewView.ScaleType.FIT_CENTER
    }

    private var cameraProvider: ProcessCameraProvider? = null
    // ProcessCameraProvider is shared even when two MainActivity instances overlap.
    private var ownedCases = emptyArray<UseCase>()
    private var camera: Camera? = null
    private var camCaps: CameraCapabilities? = null

    var streamManager: StreamManager? = null
    var actualVideoWidth = 0
        private set
    var actualVideoHeight = 0
        private set
    // CameraX resolution and lens capabilities describe the sensor buffer. RTP,
    // MP4 and the console report the dimensions of the physically rotated pixels.
    private val outputSize get() = (if (isStreaming && actualVideoWidth > 0)
        VideoSize(actualVideoWidth, actualVideoHeight)
    else VideoSize(settingsManager.getWidth(), settingsManager.getHeight())).oriented(orientation.portrait)
    internal val outputWidth get() = outputSize.width
    internal val outputHeight get() = outputSize.height

    internal var lensOptions = emptyList<CameraLens>()
        private set
    internal var catalog: CapabilityCatalog? = null
        private set
    internal var selectedLens: CameraLens? = null
        private set
    internal var activePhysical: CameraLens? = null
        private set
    private val cameraSelector get() = selectedLens?.selector ?: CameraSelector.DEFAULT_BACK_CAMERA
    private val lenses = mutableMapOf<String, LensControls>()
    private var controls = LensControls()
    private val debug = activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val main = Handler(Looper.getMainLooper())
    private var previousLens: CameraLens? = null
    val changingLens get() = previousLens != null
    private val switchTimeout = Runnable {
        if (changingLens && !activity.isDestroyed && !activity.isFinishing) restoreLens()
    }
    val zoomRatio get() = controls.zoom.value
    val exposureIndex get() = controls.exposure.value
    val isTorchOn get() = camera != null && controls.torch.value
    val isManualFocus get() = controls.focus != null
    val currentFocusDistance get() = controls.focus ?: 0f
    val currentWbMode get() = controls.wb
    val currentEffectMode get() = controls.effect
    val aeLockSupported get() = lockAvailable(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)
    val awbLockSupported get() = lockAvailable(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)
    var aeLocked = false
    var awbLocked = false

    @OptIn(ExperimentalCamera2Interop::class)
    private fun lockAvailable(key: CameraCharacteristics.Key<Boolean>): Boolean {
        val info = camera?.cameraInfo ?: return false
        return runCatching { Camera2CameraInfo.from(info).getCameraCharacteristic(key) == true }.getOrDefault(false)
    }

    private var dirty = false
    private val saveDial = Runnable { flushControls() }

    private fun saveControls(dial: Boolean = false) {
        if (selectedLens == null) return
        dirty = true
        main.removeCallbacks(saveDial)
        if (dial) main.postDelayed(saveDial, 150) else flushControls()
    }

    fun flushControls() {
        if (!dirty) return
        main.removeCallbacks(saveDial)
        selectedLens?.let { settingsManager.saveControls(it.key, controls.snapshot()) }
        dirty = false
    }

    fun setFocus(distance: Float?) {
        if (changingLens || camCaps?.supportsManualFocus != true) return
        controls.focus = distance
        saveControls(dial = distance != null)
        applyCamera2Options()
    }

    fun setWhiteBalance(mode: Int) {
        if (changingLens || camCaps?.supportedWb?.contains(mode) != true) return
        controls.wb = mode
        saveControls()
    }

    fun setFilter(mode: Int) {
        if (changingLens || camCaps?.supportedEffects?.contains(mode) != true) return
        controls.effect = mode
        saveControls()
    }

    @Volatile var isStreaming = false
    var encoderInputEnabled = false
    @Volatile private var binding = 0L
    private var optionsRevision = 0L
    private var boostActive = false
    var previewAvailable = true
        private set

    val usesSportsScene get() = settingsManager.streamMode == StreamMode.SPORTS &&
        settingsManager.shutter == 0 && camCaps?.sportsScene == true && !settingsManager.lowLight &&
        currentWbMode == CaptureRequest.CONTROL_AWB_MODE_AUTO && !isManualFocus

    fun rates(size: String = settingsManager.resolution, allowAlternate: Boolean = true): List<Int> {
        val caps = camCaps ?: return emptyList()
        val hevc = if (isStreaming) streamManager?.getActiveCodecName() == "H.265"
            else settingsManager.videoCodec == "h265"
        val hdr = settingsManager.hdr
        if (hdr && orientation.rotation != Surface.ROTATION_90) return emptyList()
        val alternate = allowAlternate && !isStreaming && settingsManager.autoProfile && !hdr
        // The catalog is built off the UI thread. Reuse it for repeated stream polls
        // and menus, but preserve the fallback for incomplete Camera2 metadata.
        catalog?.format(selectedLens?.key.orEmpty(), size, orientation.portrait)?.let {
            return it.available(if (hevc) "h265" else "h264", hdr, alternate)
        }
        val encoded = settingsManager.encodedSize(size)
        return caps.rates(size).filter { fps ->
            caps.encoderSupports(encoded, fps, hevc, hdr) || (alternate && caps.encoderSupports(encoded, fps, !hevc))
        }
    }

    // A surface can span several preview/encoder rebinds. Release only after the last use.
    private val users = mutableMapOf<Surface, Int>()
    private val retired = mutableSetOf<Surface>()
    internal fun ownsInput(surface: Surface) = surface in users

    private var relay: VideoRelay? = null
    private var remote: VideoRelay.Output? = null
    @Volatile private var recordingPreview: H264Encoder? = null
    private fun vendorRelay(width: Int) = !settingsManager.hdr && Build.DEVICE == "miro" && width <= 1920

    fun retire(surface: Surface) {
        if (relay?.primary === surface) {
            relay?.close()
            relay = null
        }
        if (surface in users) retired.add(surface) else surface.release()
    }

    private fun attachEncoder(request: SurfaceRequest, generation: Long, targetRotation: Int) {
        if (generation != binding || !isStreaming || !encoderInputEnabled) {
            request.willNotProvideSurface()
            return
        }
        val size = request.resolution
        if (changingLens && actualVideoWidth > 0 &&
            (size.width != actualVideoWidth || size.height != actualVideoHeight)) {
            request.willNotProvideSurface()
            restoreLens()
            return
        }
        val source = VideoSize(size.width, size.height)
        val output = source.oriented(orientation.portrait)
        val degrees = camera?.cameraInfo?.getSensorRotationDegrees(targetRotation)
        // A direct codec surface receives raw pixels. The SDR relay can rotate
        // them, but it must never silently convert 10-bit HLG through RGBA8.
        if (degrees == null || source.rotated(degrees) != output ||
            (settingsManager.hdr && degrees != 0)) {
            request.willNotProvideSurface()
            bindingError(activity.getString(R.string.orientation_unsupported))
            return
        }
        val surface = streamManager?.surfaceFor(output.width, output.height)
        if (surface == null) {
            request.willNotProvideSurface()
            if (generation == binding) bindingError(activity.getString(
                if (source != output) R.string.orientation_unsupported else R.string.encoder_failed))
            return
        }
        actualVideoWidth = size.width
        actualVideoHeight = size.height
        // Direct SDR camera buffers at 720p / 1080p repeatedly stall the vendor
        // codec on REDMI K80 Pro (miro). Keep direct single-output UHD when aligned.
        val needsRelay = relay != null || degrees != 0 ||
            (settingsManager.previewStreamEnabled && streamManager?.recording != true) ||
            vendorRelay(size.width)
        if (!needsRelay) {
            provideInput(request, generation, surface, surface)
            return
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val active = relay ?: VideoRelay(surface, source, output, { streamManager?.needsMainInput == true }) {
            executor.execute {
                if (isStreaming && relay?.primary === surface)
                    bindingError(activity.getString(R.string.encoder_failed))
            }
        }.also {
            relay = it
            it.setPreview(remote)
        }
        active.attach(targetRotation, degrees) { input ->
            executor.execute {
                if (generation != binding || !isStreaming || !encoderInputEnabled || relay !== active) {
                    request.willNotProvideSurface()
                } else if (input == null) {
                    request.willNotProvideSurface()
                    bindingError(activity.getString(R.string.encoder_failed))
                } else provideInput(request, generation, surface, input)
            }
        }
    }

    private fun provideInput(request: SurfaceRequest, generation: Long, surface: Surface, input: Surface) {
        users[surface] = (users[surface] ?: 0) + 1
        request.provideSurface(input, ContextCompat.getMainExecutor(activity)) { result ->
            val remaining = users.getValue(surface) - 1
            if (remaining > 0) users[surface] = remaining
            else {
                users.remove(surface)
                if (retired.remove(surface)) surface.release()
                else streamManager?.onInputDetached(surface)
            }
            if (generation == binding && isStreaming && encoderInputEnabled &&
                result.resultCode == SurfaceRequest.Result.RESULT_INVALID_SURFACE) {
                bindingError(activity.getString(R.string.encoder_failed))
            }
        }
    }

    var callback: Callback? = null

    interface Callback {
        fun onCameraBindingChanged()
        fun onLensChanged()
        fun onCameraControlFailed()
        /** Camera could not be opened/bound; shown to the user. Called on the main thread. */
        fun onCameraError(message: String)
    }

    fun startCameraX() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (activity.isFinishing || activity.isDestroyed) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                lensOptions = CameraLens.discover(activity, provider.availableCameraInfos)
                val discovered = lensOptions
                catalog = null
                val catalogSizes = activity.resources.getStringArray(R.array.resolution_values).toList()
                cameraExecutor.execute {
                    val result = runCatching { CapabilityCatalog(activity.applicationContext, discovered, catalogSizes) }
                        .onFailure { Log.w("CameraLens", "Capability discovery failed", it) }.getOrNull()
                    main.post {
                        if (!activity.isDestroyed && lensOptions === discovered) catalog = result
                    }
                }
                val saved = settingsManager.selectedLens
                val lens = lensOptions.firstOrNull { it.key == saved }
                    ?: lensOptions.firstOrNull() ?: error("No available camera")
                useLens(lens)
                if (debug) {
                    val sizes = activity.resources.getStringArray(R.array.resolution_values)
                    for (option in lensOptions) {
                        Log.d("CameraLens", "${option.key} ${option.kind} mm=${option.mm} " +
                            sizes.joinToString { "$it=${option.caps.rates(it)}" })
                    }
                }
                bindCameraUseCases()
            } catch (e: Exception) {
                Log.e("CameraManager", "Cannot open camera", e)
                callback?.onCameraError(activity.getString(R.string.camera_unavailable))
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private data class Reading(val iso: Int, val exposureNs: Long)
    @Volatile private var reading: Reading? = null
    @Volatile private var metering = false
    @Volatile private var needSample = false
    @Volatile private var luma: Int? = null
    private var requestedIso = 0
    private val tinyPreview by lazy { android.graphics.Bitmap.createBitmap(32, 18, android.graphics.Bitmap.Config.ARGB_8888) }
    internal val currentIso: Int get() = if (settingsManager.sportsAutoIso)
        reading?.iso ?: requestedIso.takeIf { it > 0 } ?: settingsManager.sensorIso else settingsManager.sensorIso

    internal val measuredExposureNs get() = if (camera != null) reading?.exposureNs else null

    private fun stopMeter() {
        main.removeCallbacks(meter)
        metering = false
        needSample = false
        luma = null
    }

    private fun updateMeter(enabled: Boolean) {
        if (enabled == metering) return
        if (enabled) {
            val range = camCaps?.iso ?: return
            val last = reading
            requestedIso = SportsMeter.initial(last?.iso ?: 0, last?.exposureNs ?: 0L, range)
            metering = true
            main.postDelayed(meter, 250)
        } else stopMeter()
        updateFinderAnalysis(finderWanted)
    }

    private val meter = object : Runnable {
        override fun run() {
            if (!metering || camera == null || activity.isDestroyed) return
            main.postDelayed(this, 200)
            val range = camCaps?.iso ?: return
            if (aeLocked || changingLens) return
            // Ignore samples still in flight from auto exposure or the previous gain.
            val actual = reading ?: return
            if (actual.exposureNs !in 1_800_000L..2_200_000L) return
            val value = if (activeAnalysis != null) {
                val sample = luma
                luma = null
                needSample = sample == null
                sample
            } else if (previewAvailable && surfaceView.isShown) {
                runCatching { SportsMeter.preview(surfaceView, tinyPreview) }.getOrNull()
            } else null
            if (value == null || kotlin.math.abs(actual.iso - requestedIso) > requestedIso / 8) return
            val next = SportsMeter.next(requestedIso, value, range)
            if (next != requestedIso) {
                requestedIso = next
                applyCamera2Options()
            } else if (activeAnalysis != null) {
                needSample = true
            }
        }
    }

    internal val finder = DirectorFinder()
    @Volatile private var activeAnalysis: ImageAnalysis? = null
    internal val finderAnalysisActive get() = activeAnalysis != null
    internal val canDecodeFinder get() = Build.VERSION.SDK_INT >= 29 && !settingsManager.hdr
    private val finderWanted get() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        finder.wanted(ConsoleClock.now())

    /** CameraX can update both transforms in place. Rebinding here would replace
     * the TextureView and leave a black preview until the next camera session. */
    internal fun updatePreviewRotation() {
        if (isStreaming) return
        val rotation = orientation.rotation
        for (useCase in ownedCases) {
            when (useCase) {
                is Preview -> useCase.targetRotation = rotation
                is ImageAnalysis -> useCase.targetRotation = rotation
            }
        }
        finder.clear(keepDemand = true)
    }

    // Called on the main thread after a viewfinder read and by the foreground
    // timer. With no local screen, release the entire standby session on expiry.
    internal fun refreshFinder() {
        if (cameraProvider == null || camCaps == null || activity.isFinishing || activity.isDestroyed) return
        val wanted = finderWanted
        if (!encoderInputEnabled && !settingsManager.previewEnabled && !changingLens) {
            if (wanted && ownedCases.isEmpty()) {
                bindCameraUseCases()
                return
            }
            if (!wanted && ownedCases.singleOrNull() is ImageAnalysis) {
                unbind()
                callback?.onCameraBindingChanged()
                return
            }
        }
        updateFinderAnalysis(wanted)
    }

    // Keep the local preview and MP4 session intact. A lens switch needs
    // capture results even if the only output is the standby viewfinder.
    private fun updateFinderAnalysis(wanted: Boolean) {
        val analysis = ownedCases.firstOrNull { it is ImageAnalysis } as? ImageAnalysis ?: return
        val needed = metering || wanted || recordingPreview != null || (changingLens && ownedCases.size == 1)
        if (needed && activeAnalysis == null) {
            activeAnalysis = analysis
            analysis.setAnalyzer(cameraExecutor) { image ->
                if (activeAnalysis === analysis) {
                    if (needSample) {
                        needSample = false
                        val sample = runCatching { SportsMeter.read(image) }.getOrNull()
                        if (activeAnalysis === analysis && metering) luma = sample
                    }
                    recordingPreview?.offerPreview(image)
                    finder.analyzer.analyze(image) // closes the shared ImageProxy
                } else image.close()
            }
        } else if (!needed && activeAnalysis != null) {
            analysis.clearAnalyzer()
            activeAnalysis = null
        }
    }

    fun bindCameraUseCases() {
        // CameraX binding must happen on the main thread
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            activity.runOnUiThread { bindCameraUseCases() }
            return
        }
        stopMeter()
        val generation = ++binding
        camera = null
        val provider = cameraProvider
        if (provider == null) {
            if (isStreaming) callback?.onCameraError(activity.getString(R.string.camera_unavailable))
            return
        }
        // A destroyed activity can no longer own the camera
        if (activity.isDestroyed || activity.isFinishing) {
            main.removeCallbacks(switchTimeout)
            previousLens = null
            unbind()
            return
        }
        boostActive = false
        previewAvailable = true
        // Metadata is available even with the display preview disabled.
        if (!isStreaming && camCaps != null) callback?.onCameraBindingChanged()
        val rotation = orientation.rotation
        val targetSize = android.util.Size(settingsManager.getWidth(), settingsManager.getHeight())

        if (!isStreaming) resetActualVideoDimensions()
        val aspect = if (targetSize.width * 3 == targetSize.height * 4)
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val resSel = ResolutionSelector.Builder().setAspectRatioStrategy(aspect).setResolutionStrategy(
            ResolutionStrategy(targetSize, ResolutionStrategy.FALLBACK_RULE_NONE)
        ).build()

        // K80 Pro: sending the second output to the display SurfaceView stalls UHD
        // capture. Use a lower-resolution TextureView for the recording monitor.
        val monitor = settingsManager.previewEnabled && isUhd60Recording()
        var screenPreview: Preview? = null
        if (settingsManager.previewEnabled) {
            // Calculate a lower preview size with the same aspect ratio to save camera ISP/GPU resources
            val aspectRatio = targetSize.width.toFloat() / targetSize.height.toFloat()
            val previewTargetSize = if (monitor) {
                android.util.Size(640, 360)
            } else if (Math.abs(aspectRatio - 1.777f) < 0.1f) {
                android.util.Size(1280, 720) // 16:9
            } else if (Math.abs(aspectRatio - 1.333f) < 0.1f) {
                android.util.Size(960, 720)  // 4:3
            } else {
                android.util.Size((720 * aspectRatio).toInt(), 720)
            }
            Log.d("CameraManager", "Screen preview target size: $previewTargetSize (aspectRatio: $aspectRatio)")

            val previewResSel = ResolutionSelector.Builder().setAspectRatioStrategy(aspect).setResolutionStrategy(
                ResolutionStrategy(previewTargetSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()

            val preview = Preview.Builder().setResolutionSelector(previewResSel).setTargetRotation(rotation)
                .forLens(generation, observe = !isStreaming || !encoderInputEnabled)
                .apply { if (settingsManager.hdr && isStreaming) setDynamicRange(DynamicRange.HLG_10_BIT) }
                .build()
            // HLG needs a display SurfaceView. For SDR a TextureView also works
            // during display rotation and avoids stalling the UHD monitor.
            surfaceView.implementationMode = if (settingsManager.hdr && isStreaming)
                PreviewView.ImplementationMode.PERFORMANCE else PreviewView.ImplementationMode.COMPATIBLE
            preview.setSurfaceProvider(surfaceView.surfaceProvider)
            screenPreview = preview
        }

        var encoderPreview: Preview? = null
        if (isStreaming && encoderInputEnabled) {
            val encPreview = Preview.Builder().setResolutionSelector(resSel).setTargetRotation(rotation)
                .forLens(generation, observe = true)
                .apply { if (settingsManager.hdr) setDynamicRange(DynamicRange.HLG_10_BIT) }
                .build()
            encPreview.setSurfaceProvider(ContextCompat.getMainExecutor(activity)) { request ->
                attachEncoder(request, generation, rotation)
            }
            encoderPreview = encPreview
        }

        val wanted = finderWanted
        val reserve = reserveFinderSurface(
            encoderBound = encoderPreview != null, screen = screenPreview != null,
            recording = streamManager?.recording == true, uhd60 = isUhd60Recording(),
            wanted = wanted || (changingLens && encoderPreview == null), width = targetSize.width,
            directRecordingPreview = settingsManager.previewStreamEnabled && relay == null &&
                rotation == Surface.ROTATION_90 && !vendorRelay(targetSize.width))
        // With the display off, keep a metering surface only while the encoder needs frames.
        val meterOutput = encoderPreview != null && settingsManager.meterIso &&
            (screenPreview == null || settingsManager.hdr)
        val remote = if (reserve || meterOutput) {
            // With local preview off this may be the only bound use case.
            // Its capture results must still confirm a remote lens switch.
            finder.analysis(rotation, outputSize.scaled(640)) {
                configureLens(Camera2Interop.Extender(it), generation, screenPreview == null && encoderPreview == null)
            }
        } else null
        releaseUseCases(provider)
        if (encoderPreview == null && screenPreview == null && remote == null) {
            finishLens()
            callback?.onCameraBindingChanged()
            return
        }

        // An optional recording preview must not displace the local monitor.
        val preferRemote = wanted && !(streamManager?.recording == true && settingsManager.previewStreamEnabled)
        for (candidate in cameraOutputOptions(encoderPreview, screenPreview, remote, preferRemote = preferRemote)) {
            try {
                ownedCases = candidate.toTypedArray()
                updateFinderAnalysis(wanted)
                val bound = provider.bindToLifecycle(activity, cameraSelector, *ownedCases)
                previewAvailable = screenPreview != null && screenPreview in candidate
                if (monitor && previewAvailable) Log.i("CameraManager", "UHD recording monitor bound")
                onBound(bound)
                if (remote != null) Log.i("CameraManager",
                    "Console camera bound: encoder=${encoderPreview != null} screen=$previewAvailable remote=${remote in candidate}")
                return
            } catch (e: Exception) {
                camera = null
                releaseUseCases(provider)
                if (candidate.size == 1) {
                    callback?.onCameraBindingChanged()
                    if (candidate.single() === remote && !changingLens) {
                        // The optional viewfinder must not take down a listening RTSP server.
                        finder.suspendPreview()
                        Log.w("CameraManager", "Standby viewfinder unavailable", e)
                        return
                    }
                    Log.e("CameraManager", "Camera binding failed", e)
                    bindingError("Camera: ${e.message ?: e.javaClass.simpleName}")
                    return
                }
                Log.w("CameraManager", "Camera rejected ${candidate.size} outputs, retrying with fewer: ${e.message}")
            }
        }
    }

    private fun releaseUseCases(provider: ProcessCameraProvider) {
        if (ownedCases.isEmpty()) return
        activeAnalysis?.clearAnalyzer()
        activeAnalysis = null
        provider.unbind(*ownedCases)
        ownedCases = emptyArray()
    }

    /** Detach the camera so the encoder surface can be replaced. */
    fun unbind() {
        stopMeter()
        ++binding
        camera = null
        try { cameraProvider?.let { releaseUseCases(it) } } catch (e: Exception) { Log.w("CameraManager", "unbind failed", e) }
    }

    internal val previewSize get() = outputSize.scaled(640)
    internal val previewNeedsYuv get() = streamManager?.recording == true && relay == null
    internal val previewSupported get() = !previewNeedsYuv || ownedCases.any { it is ImageAnalysis }

    internal fun addRemotePreview(encoder: H264Encoder, failed: () -> Unit) {
        if (encoder.imageInput) {
            if (!previewSupported) return failed()
            recordingPreview = encoder
            updateFinderAnalysis(finderWanted)
            return
        }
        val (width, height) = previewSize
        val surface = encoder.getInputSurface() ?: return failed()
        val output = VideoRelay.Output(surface, width, height) {
            activity.runOnUiThread { if (remote?.surface === surface) failed() }
        }
        remote = output
        relay?.setPreview(output)
        if (!encoderInputEnabled && streamManager?.recording != true) {
            encoderInputEnabled = true
            bindCameraUseCases()
        }
    }

    fun removeRemotePreview() {
        if (recordingPreview != null) {
            recordingPreview = null
            updateFinderAnalysis(finderWanted)
            return
        }
        remote = null
        relay?.setPreview(null)
    }

    private fun useLens(lens: CameraLens) {
        flushControls()
        if (selectedLens != lens) {
            stopMeter()
            reading = null
            requestedIso = 0
            aeLocked = false
            awbLocked = false
        }
        selectedLens = lens
        settingsManager.useImageLens(lens)
        controls = lenses.getOrPut(lens.key) { LensControls(settingsManager.loadControls(lens)) }
        activePhysical = null
        camCaps = lens.caps
    }

    internal fun canSelect(lens: CameraLens): Boolean {
        if (lens == selectedLens || !isStreaming) return true
        val s = settingsManager
        val size = if (actualVideoWidth > 0) "${actualVideoWidth}x$actualVideoHeight" else s.resolution
        val hevc = streamManager?.getActiveCodecName() == "H.265"
        return s.fps in lens.caps.rates(size) &&
            lens.caps.encoderSupports("${outputWidth}x$outputHeight", s.fps, hevc, s.hdr)
    }

    internal fun selectLens(lens: CameraLens) {
        if (changingLens || lens !in lensOptions || !canSelect(lens)) return
        if (selectedLens == lens) {
            if (lens.logicalZoom != null && activePhysical != lens) {
                setZoom(lens.logicalZoom)
                saveControls()
                callback?.onCameraBindingChanged()
            }
            return
        }
        val old = selectedLens ?: return
        val bound = camera
        previousLens = old
        main.postDelayed(switchTimeout, 2800)
        if (isStreaming) streamManager?.prepareLensChange()
        val sameSession = bound != null && old.logicalId == lens.logicalId &&
            !old.pinned && !lens.pinned && settingsManager.fps in lens.caps.rates(settingsManager.resolution)
        val active = activePhysical
        useLens(lens)
        if (sameSession) {
            activePhysical = active
            updateFinderAnalysis(finderWanted)
            applyLensControls()
            // A preset may already be active, in which case the HAL sends no ID change.
            if (lens.logicalZoom == null || lens == active) finishLens()
        } else {
            callback?.onLensChanged()
            bindCameraUseCases()
        }
    }

    private fun applyLensControls() {
        setZoom(zoomRatio)
        setExposure(exposureIndex)
        callback?.onCameraBindingChanged()
        applyCamera2Options()
    }

    private fun finishLens() {
        if (!changingLens) return
        main.removeCallbacks(switchTimeout)
        previousLens = null
        settingsManager.selectedLens = selectedLens?.key.orEmpty()
        callback?.onLensChanged()
    }

    private fun restoreLens() {
        val old = previousLens ?: return
        main.removeCallbacks(switchTimeout)
        previousLens = null
        Log.w("CameraLens", "Restoring ${old.key} after failed switch to ${selectedLens?.key}")
        val failed = selectedLens
        useLens(old)
        Toast.makeText(activity, R.string.lens_restore, Toast.LENGTH_LONG).show()
        if (isStreaming) streamManager?.prepareLensChange()
        if (camera != null && failed?.logicalId == old.logicalId && !failed.pinned && !old.pinned)
            applyLensControls()
        else bindCameraUseCases()
    }

    private fun bindingError(message: String) {
        if (changingLens) restoreLens() else callback?.onCameraError(message)
    }

    private fun isUhd60Recording() = isStreaming && encoderInputEnabled &&
        streamManager?.recording == true && usesUhd60Mode()

    internal fun usesUhd60Mode() = selectedLens?.caps?.verifiedUhd60 == true &&
        settingsManager.resolution == "3840x2160" && settingsManager.fps == 60

    @OptIn(ExperimentalCamera2Interop::class)
    private fun Preview.Builder.forLens(generation: Long, observe: Boolean): Preview.Builder = apply {
        configureLens(Camera2Interop.Extender(this), generation, observe)
    }

    private fun configureLens(ext: Camera2Interop.Extender<*>, generation: Long, observe: Boolean) {
        val lens = selectedLens ?: return
        if (Build.VERSION.SDK_INT >= 28 && lens.pinned) lens.physicalId?.let { ext.setPhysicalCameraId(it) }
        if (isUhd60Recording()) ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
        if (!observe) return
        // Read exposure metadata at low frequency without posting every frame to the UI.
        ext.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            private var first = true
            private var lastId: String? = null
            private var lastReading = 0L
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val now = System.nanoTime()
                if (generation == binding && (lastReading == 0L || now - lastReading >= 80_000_000L)) {
                    lastReading = now
                    val iso = result[CaptureResult.SENSOR_SENSITIVITY]
                    val ns = result[CaptureResult.SENSOR_EXPOSURE_TIME]
                    if (iso != null && ns != null) reading = Reading(iso, ns)
                }
                val active = if (Build.VERSION.SDK_INT >= 29 && (lens.kind == LensKind.AUTO || lens.logicalZoom != null))
                    result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID] else null
                if (!first && lastId == active) return
                first = false
                lastId = active
                main.post {
                    if (generation != binding || activity.isDestroyed) return@post
                    if (debug) {
                        val zoom = if (Build.VERSION.SDK_INT >= 30) result[CaptureResult.CONTROL_ZOOM_RATIO] else null
                        val ev = result[CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION]
                        Log.d("CameraLens", "Capture ${selectedLens?.key} active=$active zoom=$zoom ev=$ev " +
                            "focal=${result[CaptureResult.LENS_FOCAL_LENGTH]} fps=${result[CaptureResult.CONTROL_AE_TARGET_FPS_RANGE]}")
                    }
                    activePhysical = if (active == null) null else lensOptions.firstOrNull {
                        it.logicalId == lens.logicalId && it.physicalId == active
                    }
                    if (isStreaming) streamManager?.lensFrameReady()
                    if (changingLens && (selectedLens?.logicalZoom == null || selectedLens == activePhysical)) {
                        val count = streamManager?.encodedFrames
                        if (isStreaming && encoderInputEnabled && count != null && streamManager?.mainPlaying == true)
                            awaitEncodedFrame(generation, count)
                        else finishLens()
                    } else callback?.onLensChanged()
                }
            }
        })
    }

    // A capture result alone does not prove the negotiated encoder resumed.
    // Stop polling on rollback, superseding bind, stream stop or activity teardown.
    private fun awaitEncodedFrame(generation: Long, before: Long) {
        main.postDelayed({
            if (generation != binding || !changingLens || activity.isDestroyed) return@postDelayed
            if (!isStreaming || streamManager?.mainPlaying != true || streamManager?.encodedFrames != before)
                finishLens()
            else awaitEncodedFrame(generation, before)
        }, 80)
    }

    private fun onBound(bound: Camera) {
        camera = bound
        val caps = selectedLens?.caps ?: CameraCapabilities.fromCameraInfo(bound.cameraInfo)
        camCaps = caps
        // CameraX resets these controls when the last use case is unbound.
        if (zoomRatio != 1f) setZoom(zoomRatio)
        if (exposureIndex != 0) setExposure(exposureIndex)
        if (!caps.hasFlash) controls.torch.replace(false)
        callback?.onCameraBindingChanged()
        applyCamera2Options()
    }

    // Keep each logical preset through digital zoom. Crossing into another optical range selects Auto.
    fun dialZoom(ratio: Float) {
        if (changingLens) return
        val lens = selectedLens ?: return
        if (lens.logicalZoom != null && !lens.ownsZoom(ratio, lensOptions)) {
            val auto = lensOptions.firstOrNull { it.logicalId == lens.logicalId && it.physicalId == null } ?: return
            val active = activePhysical
            useLens(auto)
            activePhysical = active
            settingsManager.selectedLens = auto.key
            setExposure(exposureIndex)
            applyCamera2Options()
            callback?.onLensChanged()
        }
        setZoom(ratio)
        saveControls(dial = true)
    }

    private fun setZoom(ratio: Float) {
        val caps = camCaps ?: return
        val value = ratio.coerceIn(caps.minZoom, caps.maxZoom)
        if (camera == null) {
            controls.zoom.replace(value)
            return
        }
        submit(controls.zoom, value, { it.setZoomRatio(value) }, { it.zoomState.value?.zoomRatio ?: 1f })
    }

    fun dialExposure(index: Int) {
        if (changingLens) return
        setExposure(index)
        saveControls(dial = true)
    }

    private fun setExposure(index: Int) {
        val caps = camCaps ?: return
        val value = index.coerceIn(caps.minEv, caps.maxEv)
        if (camera == null) {
            controls.exposure.replace(value)
            return
        }
        submit(controls.exposure, value, { it.setExposureCompensationIndex(value) },
            { it.exposureState.exposureCompensationIndex })
    }

    fun setTorch(on: Boolean) {
        if (camCaps?.hasFlash != true || camera == null) return
        controls.torch.replace(on)
        applyCamera2Options()
    }

    private fun <T> submit(setting: LensRequest<T>, value: T,
                           send: (CameraControl) -> ListenableFuture<*>, read: (CameraInfo) -> T) {
        val current = camera ?: return
        val generation = binding
        val owner = controls
        val id = setting.replace(value)
        fun failed(error: Exception) {
            if (owner !== controls || generation != binding || current !== camera || !setting.isCurrent(id)) return
            // Lifecycle stop can cancel pending controls and reset the reported values.
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            if (!setting.reject(id, error) { read(current.cameraInfo) }) return
            Log.w("CameraManager", "Camera control failed", error)
            callback?.onCameraControlFailed()
        }
        try {
            val pending = send(current.cameraControl)
            pending.addListener({
                if (generation == binding && current === camera && setting.isCurrent(id)) {
                    try { pending.get() } catch (e: Exception) { failed(e) }
                }
            }, ContextCompat.getMainExecutor(activity))
        } catch (e: Exception) {
            failed(e)
        }
    }

    fun getCamera(): Camera? = camera

    fun getCameraExecutor(): ExecutorService = cameraExecutor

    fun getCameraCaps(): CameraCapabilities? = camCaps


    fun resetActualVideoDimensions() { actualVideoWidth = 0; actualVideoHeight = 0 }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyCamera2Options() {
        val cam = camera ?: return
        try {
            val ctrl = Camera2CameraControl.from(cam.cameraControl)
            val b = CaptureRequestOptions.Builder()
            val caps = camCaps ?: return
            val sm = settingsManager
            val speed = sm.shutter
            updateMeter(sm.meterIso)
            // CameraX enableTorch() can force AE back on even after the torch is turned off.
            // Keep flash and exposure in one repeating request, including across rebinds.
            if (caps.hasFlash) {
                b.setCaptureRequestOption(CaptureRequest.FLASH_MODE,
                    if (controls.torch.value) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            }
            if (aeLockSupported) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            if (awbLockSupported) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
            if (sm.antiBanding in caps.antiBanding) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, sm.antiBanding)
            }
            val boost = !controls.torch.value && sm.lowLight && caps.boost && sm.fps <= 30 && !sm.hdr && speed == 0
            if (boostActive != boost) {
                boostActive = boost
                val owner = controls
                val pending = cam.cameraControl.enableLowLightBoostAsync(boost)
                pending.addListener({
                    if (owner === controls && cam === camera && boostActive == boost) try { pending.get() } catch (e: Exception) {
                        Log.w("CameraManager", "Low-light mode unavailable", e)
                        boostActive = false
                        sm.lowLight = false
                        callback?.onCameraControlFailed()
                    }
                }, ContextCompat.getMainExecutor(activity))
            }
            if (caps.shutterAllowed(speed, sm.fps)) {
                b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, 1_000_000_000L / speed)
                if (Build.VERSION.SDK_INT >= 36 && caps.autoExposure(speed, sm.manualIso && !sm.autoProfile)) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_PRIORITY_MODE,
                        CaptureRequest.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY)
                } else if (caps.iso != null) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, if (metering) requestedIso else sm.sensorIso.coerceIn(caps.iso))
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / sm.fps)
                }
            } else if (usesSportsScene) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                b.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_SPORTS)
            }
            if (isManualFocus) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance)
            } else b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, currentWbMode)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_EFFECT_MODE, currentEffectMode)

            val optical = settingsManager.stabilization && settingsManager.useOIS && caps.ois
            val oisMode = if (optical) {
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            }
            if (caps.ois) b.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, oisMode)

            val eisMode = if (!optical && settingsManager.stabilization && settingsManager.useEIS) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            if (caps.eis) b.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisMode)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val dcMode = if (settingsManager.useDistortionCorrection) {
                    CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                } else {
                    CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                }
                b.setCaptureRequestOption(CaptureRequest.DISTORTION_CORRECTION_MODE, dcMode)
            }

            b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, settingsManager.edgeEnhancement)

            // Request target FPS from camera hardware
            val fps = settingsManager.fps
            val cam2Info = Camera2CameraInfo.from(cam.cameraInfo)
            val fpsRanges = try {
                cam2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            } catch (e: Exception) { null }
            
            val range = fpsRanges?.filter { it.upper == fps }?.maxByOrNull { it.lower }
            if (range != null) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            val revision = ++optionsRevision
            val generation = binding
            val pending = ctrl.setCaptureRequestOptions(b.build())
            pending.addListener({
                if (generation == binding && revision == optionsRevision && cam === camera) {
                    try { pending.get() } catch (e: Exception) {
                        Log.w("CameraManager", "Camera2 options rejected", e)
                        callback?.onCameraControlFailed()
                    }
                }
            }, ContextCompat.getMainExecutor(activity))
        } catch (e: Exception) { Log.e("CameraManager", "Failed to apply Camera2 options", e) }
    }

}
