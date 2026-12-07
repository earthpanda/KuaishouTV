package com.dongpiandi.kuaishoutv

import android.content.Context
import android.os.SystemClock
import com.ai.playback.AndroidPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Initializes the shared playback runtime while the user browses, without loading media. */
internal object PlaybackBootstrap {
    private var started = false // Called from the main thread.

    fun prepare(context: Context, scope: CoroutineScope) {
        if (started) return
        started = true
        scope.launch {
            val start = SystemClock.elapsedRealtime()
            try {
                AndroidPlayer.initializeRuntime(context.applicationContext)
                android.util.Log.i("LanternPlayback", "runtime warmup elapsedMs=${SystemClock.elapsedRealtime() - start}")
            } catch (cancelled: CancellationException) {
                started = false
                throw cancelled
            } catch (error: Exception) {
                started = false
                android.util.Log.w("LanternPlayback", "runtime warmup failed type=${error.javaClass.simpleName}")
            }
        }
    }
}
