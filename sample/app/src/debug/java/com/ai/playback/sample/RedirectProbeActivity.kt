package com.ai.playback.sample

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.NetworkRedirectResolver
import com.ai.playback.NetworkRedirectResult
import com.ai.playback.PlaybackPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Debug-only real Surface smoke probe; never included in the release sample. */
class RedirectProbeActivity : Activity(), SurfaceHolder.Callback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: AndroidPlayer? = null
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(SurfaceView(this).also { it.holder.addCallback(this) })
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (started) return
        started = true
        scope.launch {
            try {
                val source = intent.getStringExtra("uri") ?: error("missing test source")
                val current = AndroidPlayer.create(applicationContext)
                player = current
                check(current.setSurface(holder.surface) is CommandResult.Accepted)
                intent.getStringExtra("warmup")?.let { warmup ->
                    check(current.loadNetwork(warmup) is CommandResult.Accepted)
                    val generation = current.state.value.generation
                    val prior = withTimeout(40_000) {
                        current.state.first { it.generation == generation &&
                            (it.phase == PlaybackPhase.PLAYING || it.phase == PlaybackPhase.FAILED) }
                    }
                    check(prior.phase == PlaybackPhase.PLAYING) { "warmup failure ${prior.failure?.code}" }
                    Log.i(TAG, "warmup=playing")
                    delay(1_000)
                }
                val uri = if (intent.getBooleanExtra("resolve", true)) {
                    when (val result = NetworkRedirectResolver.resolve(source)) {
                        is NetworkRedirectResult.Resolved -> { Log.i(TAG, "resolve=success"); result.uri }
                        is NetworkRedirectResult.Failed -> error("resolve failure ${result.reason} status=${result.httpStatus}")
                    }
                } else source
                check(current.loadNetwork(uri) is CommandResult.Accepted)
                val generation = current.state.value.generation
                val first = withTimeout(40_000) {
                    current.state.first { it.generation == generation &&
                        (it.phase == PlaybackPhase.PLAYING || it.phase == PlaybackPhase.FAILED) }
                }
                check(first.phase == PlaybackPhase.PLAYING) { "playback failure ${first.failure?.code}" }
                Log.i(TAG, "playing start=${first.positionMs} seekable=${first.seekable}")
                delay(3_000)
                Log.i(TAG, "decoders=${current.state.value.decoders.joinToString { it.factory }}")
                check(current.pause() is CommandResult.Accepted)
                withTimeout(10_000) { current.state.first { it.phase == PlaybackPhase.PAUSED } }
                val before = current.state.value.positionMs
                check(first.seekable)
                check(current.seekTo(5_000) is CommandResult.Accepted)
                delay(2_000)
                check(current.play() is CommandResult.Accepted)
                val resumed = withTimeout(20_000) {
                    current.state.first { it.phase == PlaybackPhase.PLAYING && it.positionMs >= 4_000 }
                }
                Log.i(TAG, "PASS paused=$before resumed=${resumed.positionMs}")
                delay(5_000)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.e(TAG, "FAIL ${error.javaClass.simpleName}: ${error.message}") }
            finally { player?.close(); player = null; finish() }
        }
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { player?.setSurface(null) }
    override fun onDestroy() { scope.cancel(); player?.close(); player = null; super.onDestroy() }
    companion object { private const val TAG = "PlaybackRedirectProbe" }
}
