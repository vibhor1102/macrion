package io.github.vibhor1102.macrion.core.display.recorder.experimental

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GpuRoiCaptureTests {

    @Test
    fun configIsDisabledByDefaultAndFallsBackToBaseline() {
        val defaultConfig = GpuRoiCaptureConfig()
        assertFalse(defaultConfig.enabled)

        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = 1080,
            frameHeight = 2400,
            requests = GpuRoiCaptureBenchmarkEntry.standardHudLumaRois(),
            needs = CaptureConsumerNeeds(config = defaultConfig, gpuCapable = true),
        )
        assertEquals(CaptureMode.FULL_BASELINE_RGBA, plan.mode)
        assertEquals(FallbackReason.DISABLED_BY_DEFAULT, plan.fallbackReason)
        assertFalse(plan.usesGpuRoiPath)
        assertFalse(plan.bytes.isMeasuredLatency)
    }

    @Test
    fun safetyGatesAlwaysRouteToFullBaseline() {
        val enabled = GpuRoiCaptureConfig(enabled = true)
        val rois = GpuRoiCaptureBenchmarkEntry.standardHudLumaRois()

        val screenshotPlan = GpuRoiCapturePlanner.plan(
            1080, 2400, rois,
            CaptureConsumerNeeds(config = enabled, gpuCapable = true, requiresScreenshot = true),
        )
        assertEquals(FallbackReason.SCREENSHOT_REQUIRES_FULL_FRAME, screenshotPlan.fallbackReason)

        val metadataPlan = GpuRoiCapturePlanner.plan(
            1080, 2400, rois,
            CaptureConsumerNeeds(config = enabled, gpuCapable = true, requiresFullFrameMetadata = true),
        )
        assertEquals(FallbackReason.METADATA_REQUIRES_FULL_FRAME, metadataPlan.fallbackReason)

        val ocrPlan = GpuRoiCapturePlanner.plan(
            1080, 2400, rois,
            CaptureConsumerNeeds(config = enabled, gpuCapable = true, requiresOcr = true),
        )
        assertEquals(FallbackReason.OCR_REQUIRES_FULL_FRAME, ocrPlan.fallbackReason)
    }

    @Test
    fun alphaOrColorRequirementUpgradesLumaToRgba() {
        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = 1080,
            frameHeight = 2400,
            requests = listOf(
                RoiRequest(1, 40, 80, 200, 100, RoiPixelFormat.LUMA_8, requiresOriginalAlpha = true),
                RoiRequest(2, 300, 80, 200, 100, RoiPixelFormat.LUMA_8, requiresColorOrHsv = true),
                RoiRequest(3, 600, 80, 200, 100, RoiPixelFormat.LUMA_8),
            ),
            needs = CaptureConsumerNeeds(config = GpuRoiCaptureConfig(enabled = true), gpuCapable = true),
        )
        assertEquals(CaptureMode.GPU_ROI_ATLAS_MIXED, plan.mode)
        assertEquals(2, plan.rgbaSlots.size)
        assertEquals(1, plan.lumaSlots.size)
        assertEquals(3, plan.lumaSlots.single().id)
    }

    @Test
    fun coordinateRoundTripAndAlignmentAreExact() {
        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = 1080,
            frameHeight = 2400,
            requests = listOf(
                RoiRequest(1, -4, 10, 21, 15, RoiPixelFormat.LUMA_8), // clamped to w=17
                RoiRequest(2, 50, 100, 13, 7, RoiPixelFormat.RGBA_8888),
            ),
            needs = CaptureConsumerNeeds(
                config = GpuRoiCaptureConfig(enabled = true, rowAlignment = 4),
                gpuCapable = true,
            ),
        )
        assertEquals(CaptureMode.GPU_ROI_ATLAS_MIXED, plan.mode)
        assertEquals(17, plan.lumaAtlasWidth)
        assertEquals(20, plan.lumaRowStrideBytes) // 17 aligned up to 4
        assertEquals(13, plan.rgbaAtlasWidth)
        assertEquals(52, plan.rgbaRowStrideBytes) // 13 * 4

        val slot = plan.lumaSlots.single()
        val screenPt = slot.mapLocalToScreen(3, 4)
        assertEquals(3 to 14, screenPt)
        val back = slot.mapScreenToAtlas(screenPt.first, screenPt.second)
        assertNotNull(back)
        assertEquals(slot.dstX + 3 to slot.dstY + 4, back)
        assertNull(slot.mapScreenToAtlas(slot.srcX + slot.width, slot.srcY))
    }

    @Test
    fun hudLumaByteModelReportsExpectedReductionWithoutClaimingLatency() {
        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = 1080,
            frameHeight = 2400,
            requests = GpuRoiCaptureBenchmarkEntry.standardHudLumaRois(),
            needs = CaptureConsumerNeeds(config = GpuRoiCaptureConfig(enabled = true), gpuCapable = true),
        )
        assertEquals(CaptureMode.GPU_ROI_ATLAS_LUMA, plan.mode)
        assertEquals(1080L * 2400L * 4L, plan.bytes.baselineFullFrameBytes)
        assertTrue(plan.bytes.reductionFactor > 80.0)
        assertFalse(plan.bytes.isMeasuredLatency)
    }

    @Test
    fun lumaFormulaMatchesGrayscaleIdentityAndBt601() {
        for (v in 0..255) {
            assertEquals(v, GpuRoiCapturePlanner.rgbaToLumaExactOpenCv(v, v, v))
        }
        val ref = 0.299 * 200 + 0.587 * 100 + 0.114 * 50
        assertTrue(abs(GpuRoiCapturePlanner.rgbaToLumaExactOpenCv(200, 100, 50) - ref) <= 0.6)
    }
}
