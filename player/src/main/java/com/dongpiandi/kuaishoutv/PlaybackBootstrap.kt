package com.dongpiandi.kuaishoutv

import android.content.Context
import android.os.SystemClock
import com.ai.playback.AndroidPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.atomic.AtomicBoolean

/** Initializes the shared playback runtime while the user browses, without loading media. */
internal object PlaybackBootstrap {
    private val started = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun prepare(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        scope.launch {
            val start = SystemClock.elapsedRealtime()
            try {
                AndroidPlayer.initializeRuntime(appContext)
                android.util.Log.i("KuaishouPlayback", "runtime warmup elapsedMs=${SystemClock.elapsedRealtime() - start}")
            } catch (cancelled: CancellationException) {
                started.set(false)
                throw cancelled
            } catch (error: Exception) {
                started.set(false)
                android.util.Log.w("KuaishouPlayback", "runtime warmup failed type=${error.javaClass.simpleName}")
            }
        }
    }
}
