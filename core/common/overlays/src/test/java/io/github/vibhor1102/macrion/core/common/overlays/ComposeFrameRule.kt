package io.github.vibhor1102.macrion.core.common.overlays

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.junit.rules.ExternalResource
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** Drive snapshot changes on the current Robolectric looper, independent of earlier windows. */
class ComposeFrameRule : ExternalResource() {
    private val clock = BroadcastFrameClock()
    private val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate + clock
    val recomposer = Recomposer(context)
    private val runner = CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
    private var frameTime = 0L

    fun pumpFrames() {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            frameTime += 16_000_000L
            clock.sendFrame(frameTime)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    override fun after() {
        recomposer.cancel()
        runner.cancel()
    }
}
