package com.gld.rtsp_camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PerformanceMonitorTest {
    @Test fun batteryReadingIsInTenthsOfADegree() {
        assertEquals(29.8, PerformanceMonitor.batteryCelsius(298, true))
        assertEquals(-1.2, PerformanceMonitor.batteryCelsius(-12, true))
        assertEquals(0.0, PerformanceMonitor.batteryCelsius(0, true))
    }

    @Test fun absentBatteryOrMissingTemperatureShowsNoReading() {
        assertNull(PerformanceMonitor.batteryCelsius(298, false))
        assertNull(PerformanceMonitor.batteryCelsius(Int.MIN_VALUE, true))
    }
}
