package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.graphics.Point
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android instrumentation test harness ready for later on-device verification.
 * Does NOT drive live UI or request MediaProjection.
 */
@RunWith(AndroidJUnit4::class)
class NativeSemanticInstrumentationTest {

    @Test
    fun deviceReady_semanticMatcherClipsBoundsAndGuardsSensitiveNodes() {
        val snap = SemanticSnapshot(
            windowId = 1,
            packageName = "io.github.vibhor1102.macrion",
            capturedAtElapsedMs = 100L,
            geometryRevision = 1L,
            displayWidth = 1080,
            displayHeight = 2400,
            nodes = listOf(
                SemanticNode(
                    windowId = 1,
                    packageName = "io.github.vibhor1102.macrion",
                    className = "android.widget.EditText",
                    text = "secret",
                    contentDescription = null,
                    left = 10,
                    top = 10,
                    right = 500,
                    bottom = 100,
                    isVisibleToUser = true,
                    isEnabled = true,
                    isClickable = true,
                    isPassword = true,
                ),
                SemanticNode(
                    windowId = 1,
                    packageName = "io.github.vibhor1102.macrion",
                    className = "android.widget.Button",
                    text = "Continue",
                    contentDescription = null,
                    left = 100,
                    top = 1000,
                    right = 500,
                    bottom = 1120,
                    isVisibleToUser = true,
                    isEnabled = true,
                    isClickable = true,
                    isPassword = false,
                ),
            ),
        )
        val condition = ScreenCondition.Text(
            id = Identifier(databaseId = 1L),
            eventId = Identifier(databaseId = 1L),
            name = "Continue",
            threshold = 5,
            shouldBeDetected = true,
            priority = 0,
            text = "Continue",
            detectionArea = Rect(0, 0, 1080, 2400),
            alphabet = OCRAlphabet.LATIN,
        )

        val result = SemanticMatcher.matchText(snap, condition, nowElapsedMs = 120L, expectedGeometryRevision = 1L)
        assertTrue(result.isDetected)
        assertEquals(DetectionSource.NATIVE_SEMANTIC, result.detectionSource)
        assertEquals(Point(300, 1060), result.position)
        assertEquals(1, result.sensitiveSkipped)
        assertFalse(result.toString().contains("secret"))
    }

    @Test
    fun deviceReady_customSurfaceClassDetection() {
        assertTrue(AndroidAccessibilitySemanticTreeProvider.isCustomSurfaceClass("android.view.SurfaceView"))
        assertTrue(AndroidAccessibilitySemanticTreeProvider.isCustomSurfaceClass("com.unity3d.player.UnityPlayer"))
        assertFalse(AndroidAccessibilitySemanticTreeProvider.isCustomSurfaceClass("android.widget.Button"))
    }
}
