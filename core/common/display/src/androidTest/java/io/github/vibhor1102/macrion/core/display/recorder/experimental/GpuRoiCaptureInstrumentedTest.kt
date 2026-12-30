package io.github.vibhor1102.macrion.core.display.recorder.experimental

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device instrumentation entry point for the default-off GPU ROI/Luma capture producer.
 * Ready for later hardware/emulator execution without wiring into live UI flows.
 */
@RunWith(AndroidJUnit4::class)
class GpuRoiCaptureInstrumentedTest {

    @Test
    fun defaultOffProducerStaysOnFallback() {
        val producer = GpuRoiCaptureProducer()
        try {
            val report = producer.probeCapabilities()
            assertFalse(report.supported)
            assertTrue(producer.isUsingFallback)
        } finally {
            producer.close()
        }
    }

    @Test
    fun probeAndByteTransferModelEntryExecutesSafely() {
        val benchmark = GpuRoiCaptureBenchmarkEntry.runProbeAndModel()
        assertNotNull(benchmark.capabilityReport.summary)
        assertFalse(benchmark.byteTransferModel.isMeasuredLatency)
        Log.i(
            TAG,
            "scenario=${benchmark.scenarioName} mode=${benchmark.planMode} " +
                "fallback=${benchmark.fallbackReason} " +
                "probeMs=${benchmark.measuredProbeDurationMs} " +
                "byteReduction=${benchmark.byteTransferModel.reductionFactor}x " +
                "cap=${benchmark.capabilityReport.summary}",
        )
    }

    private companion object {
        const val TAG = "GpuRoiCaptureBench"
    }
}
