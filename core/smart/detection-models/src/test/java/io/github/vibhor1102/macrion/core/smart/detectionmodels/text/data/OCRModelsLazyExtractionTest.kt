/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text.data

import android.content.Context
import android.util.Log
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OCRModelsLazyExtractionTest {

    @Test
    fun constructingDataSourceDoesNotExtractModelsOrCleanStagingUntilRequested() = runTest {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        try {
            val context = mockk<Context>(relaxed = true)
            val storage = mockk<OCRModelStorage>(relaxed = true)
            val dataSource = OCRModelLocalDataSource(
                ioDispatcher = StandardTestDispatcher(testScheduler),
                context = context,
                storage = storage,
            )

            runCurrent()

            coVerify(exactly = 0) { storage.awaitStagingCleanup() }

            dataSource.awaitDefaultModels()
            runCurrent()

            coVerify(exactly = 1) { storage.awaitStagingCleanup() }
        } finally {
            unmockkStatic(Log::class)
        }
    }
}
