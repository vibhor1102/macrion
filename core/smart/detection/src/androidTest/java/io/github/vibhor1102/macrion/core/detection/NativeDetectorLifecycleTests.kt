package io.github.vibhor1102.macrion.core.detection

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import android.graphics.Rect
import org.junit.Test
import org.junit.runner.RunWith

@SmallTest
@RunWith(AndroidJUnit4::class)
class NativeDetectorLifecycleTests {

    @Test
    fun rawOcrInputScaleHasTheRegisteredNativeSignature() {
        val method = NativeDetector::class.java.getDeclaredMethod("readTextNative", String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Double::class.javaPrimitiveType)
        assertEquals(Array<NativeTextBlock>::class.java, method.returnType)
    }

    @Test
    fun rawOcrWordTransportPreservesUtf8AndItsJniConstructor() {
        val words = arrayOf(NativeTextBlock("🌱".toByteArray(Charsets.UTF_8), 10, 20, 30, 40, .75))
        val constructor = NativeTextBlock::class.java.getDeclaredConstructor(ByteArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Double::class.javaPrimitiveType, words.javaClass)
        assertNotNull(constructor)
        val decoded = NativeTextBlock("Grow 🌱".toByteArray(Charsets.UTF_8), 0, 10, 50, 50, .9, words).decoded()
        assertEquals("Grow 🌱", decoded.text)
        assertEquals("🌱", decoded.words.single().text)
        assertEquals(Rect(10, 20, 30, 40), decoded.words.single().bounds)
        assertEquals(.75, decoded.words.single().confidence, 0.0)
        assertEquals(emptyList<OcrTextBlock>(), decoded.words.single().words)
    }

    @Test
    fun closeBeforeInitializationDoesNotCrash() {
        val detector = NativeDetector.newInstance()
        assertNotNull(detector)

        detector!!.close()
        detector.close()
    }
}
