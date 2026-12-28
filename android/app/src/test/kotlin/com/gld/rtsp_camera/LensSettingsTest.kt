package com.gld.rtsp_camera

import androidx.camera.core.CameraControl
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import org.junit.Assert.*
import org.junit.Test

class LensSettingsTest {
    private val caps = CameraCapabilities(minZoom = .6f, maxZoom = 10f, minEv = -3, maxEv = 3,
        supportsManualFocus = true, maxDiopters = 10f, supportedWb = listOf(1, 5), supportedEffects = listOf(0, 2))

    @Test fun cancelledBindDoesNotReplaceUserSettingsWithCameraXDefaults() {
        val saved = LensSettings(1.2f, 2, 1f)
        val controls = LensControls(saved)
        val zoom = controls.zoom.replace(saved.zoom)
        val ev = controls.exposure.replace(saved.ev)
        val inactive = CameraControl.OperationCanceledException("Camera is not active.")
        assertFalse(controls.zoom.reject(zoom, ExecutionException(inactive)) { 1f })
        assertFalse(controls.exposure.reject(ev, inactive) { 0 })
        assertFalse(controls.exposure.reject(ev, CancellationException()) { 0 })
        // A later edit writes a complete snapshot, including zoom and exposure.
        controls.focus = null
        assertEquals(saved.copy(focus = null), controls.snapshot())
    }

    @Test fun onlyCurrentNonCancellationFailuresCanReadBackTheHardwareValue() {
        val zoom = LensRequest(1f)
        val previous = zoom.replace(1.2f)
        val current = zoom.replace(1.5f)
        val unsupported = IllegalArgumentException("out of range")
        assertFalse(zoom.reject(previous, unsupported) { error("stale callback") })
        assertTrue(zoom.reject(current, ExecutionException(unsupported)) { 1.3f })
        assertEquals(1.3f, zoom.value, 0f)
    }

    @Test fun separateKeysSurviveReopeningAndExplicitReset() {
        val prefs = mutableMapOf<String, String>()
        fun reopen(id: String) = LensControls(LensSettings.restore(prefs[LensSettings.key(id, "controls")], caps, 1f))
        fun save(id: String, lens: LensControls) { prefs[LensSettings.key(id, "controls")] = lens.snapshot().encode() }
        val wide = LensSettings(1.4f, -2, 0f, 5, 2)
        val tele = LensSettings(3.5f, 2, 4.2f)
        save("0/2", LensControls(wide).apply { torch.replace(true) })
        save("0/4", LensControls(tele))
        assertEquals(wide, reopen("0/2").snapshot())
        assertFalse(reopen("0/2").torch.value)
        assertEquals(LensSettings(), reopen("0").snapshot())
        save("0/2", reopen("0/2").apply { focus = null; wb = 1; effect = 0 })
        assertEquals(LensSettings(1.4f, -2), reopen("0/2").snapshot())
        assertEquals(tele, reopen("0/4").snapshot())
    }

    @Test fun digitalZoomStaysWithTheChosenPresetUntilCrossingTheNextLens() {
        val wide = CameraLens("0", "2", androidx.camera.core.CameraSelector.DEFAULT_BACK_CAMERA,
            LensKind.WIDE, caps, 24.0, 1f)
        val ultra = wide.copy(physicalId = "3", kind = LensKind.ULTRA, logicalZoom = .6f)
        val tele = wide.copy(physicalId = "4", kind = LensKind.TELE, logicalZoom = 2.5f)
        val options = listOf(ultra, wide, tele)
        assertTrue(ultra.ownsZoom(.95f, options))
        assertFalse(ultra.ownsZoom(.999999f, options))
        assertTrue(wide.ownsZoom(1.55f, options))
        assertFalse(wide.ownsZoom(2.499999f, options))
        assertTrue(tele.ownsZoom(9.6f, options))
        assertFalse(tele.ownsZoom(1.8f, options))
    }

    @Test fun unavailableControlsAndInvalidPreferencesFallBackSafely() {
        val raw = LensSettings(12f, -10, 12f, 5, 2).encode()
        assertEquals(LensSettings(10f, -3, 10f, 5, 2), LensSettings.restore(raw, caps, 1f))
        assertEquals(LensSettings(), LensSettings.restore(raw, CameraCapabilities(), 1f))
        assertEquals(LensSettings(2.5f), LensSettings.restore("{", caps, 2.5f))
        assertEquals(LensSettings(.6f), LensSettings.restore("""{"zoom":"NaN","focus":-1}""", caps, .6f))
    }
}
