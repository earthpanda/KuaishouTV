package com.ai.playback.sample

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.TextView
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.FrameStepStatus
import com.ai.playback.PlaybackLoop
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.RecordingPhase
import com.ai.playback.SeekMode
import com.ai.playback.VideoEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A standalone consumer of the published SDK. No business modules, native stubs or hidden SDK APIs. */
class PlayerActivity : Activity(), SurfaceHolder.Callback {
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: AndroidPlayer? = null
    private var observation: Job? = null
    private var openJob: Job? = null
    private var captureJob: Job? = null
    private var pendingUri: Uri? = null
    private var selectedUri: Uri? = null
    private var visible = false
    private var destroyed = false
    private var released = false
    private var markA: Long? = null
    private var generation = 0L
    private lateinit var video: SurfaceView
    private lateinit var recorder: SampleRecording

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val base = (8 * resources.displayMetrics.density + .5f).toInt()
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(base + bars.left, base + bars.top, base + bars.right, base + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(base + insets.systemWindowInsetLeft, base + insets.systemWindowInsetTop,
                    base + insets.systemWindowInsetRight, base + insets.systemWindowInsetBottom)
            }
            insets
        }
        video = findViewById(R.id.video)
        video.holder.addCallback(this)
        recorder = SampleRecording(owner, File(requireNotNull(getExternalFilesDir(null)), "recordings")) { phase, detail ->
            if (!destroyed) {
                text(R.id.record_state, phase.name)
                text(R.id.message, when (phase) {
                    RecordingPhase.PREPARING -> getString(R.string.record_wait)
                    RecordingPhase.RECORDING -> getString(R.string.record_active)
                    RecordingPhase.FINISHING -> getString(R.string.record_finishing)
                    RecordingPhase.COMPLETE -> getString(R.string.saved, detail)
                    RecordingPhase.CANCELLED -> getString(R.string.cancelled)
                    RecordingPhase.FAILED -> detail
                })
                updateRecordingControls(phase)
            }
        }
        click(R.id.choose_file) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "video/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }, OPEN_MEDIA)
        }
        click(R.id.play) {
            val current = player
            if (current?.state?.value?.phase == PlaybackPhase.ENDED) {
                // Natural EOF releases the pipeline. Reload on the explicit replay action,
                // following the SDK contract, rather than issuing play to an empty session.
                if (openJob?.isActive != true) { pendingUri = selectedUri; openPending() }
            } else command { play() }
        }
        click(R.id.open_network) {
            val value = findViewById<TextView>(R.id.network_url).text.toString().trim()
            if (value.isEmpty()) text(R.id.message, getString(R.string.url_required))
            else { pendingUri = Uri.parse(value); openPending() }
        }
        click(R.id.pause) { command { pause() } }
        click(R.id.stop) { recorder.cancel(); markA = null; command { stop() } }
        click(R.id.seek_start) { command { seekTo(0, SeekMode.ACCURATE) } }
        click(R.id.seek_forward) {
            command { seekTo((state.value.positionMs + 5_000).coerceAtMost(state.value.durationMs ?: Long.MAX_VALUE), SeekMode.ACCURATE) }
        }
        click(R.id.speed_half) { command { setSpeed(.5) } }
        click(R.id.speed_normal) { command { setSpeed(1.0) } }
        click(R.id.speed_double) { command { setSpeed(2.0) } }
        click(R.id.grayscale) {
            val effect = if (checked(R.id.grayscale)) VideoEffect.GRAYSCALE else VideoEffect.NONE
            command { setVideoEffect(effect) }
        }
        click(R.id.muted) { val muted = checked(R.id.muted); command { setMuted(muted) } }
        click(R.id.whole_loop) { val enabled = checked(R.id.whole_loop); command { setVideoLoop(enabled) } }
        click(R.id.mark_a) {
            markA = player?.state?.value?.positionMs
            markA?.let { text(R.id.message, getString(R.string.mark_a_value, it)) }
        }
        click(R.id.mark_b) {
            val a = markA
            val b = player?.state?.value?.positionMs ?: 0
            if (a == null || b - a < PlaybackLoop.MIN_DURATION_MS) text(R.id.message, getString(R.string.invalid_interval))
            else command { setLoop(PlaybackLoop(a, b)) }
        }
        click(R.id.clear_loop) { markA = null; command { setLoop(null) } }
        click(R.id.step) { command { stepForward() } }
        click(R.id.capture) { capture() }
        click(R.id.record_start) { player?.let(recorder::start) }
        click(R.id.record_finish) { recorder.finish() }
        click(R.id.record_cancel) { recorder.cancel() }
        click(R.id.release) { releasePlayer() }
        updateRecordingControls(RecordingPhase.CANCELLED)
        render(PlaybackSnapshot())
        owner.launch {
            try {
                player = AndroidPlayer.create(applicationContext)
                observe()
                bindSurface()
                text(R.id.message, getString(R.string.ready))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) {
                text(R.id.phase, PlaybackPhase.FAILED.name)
                text(R.id.failure, error.toString())
                Log.e(TAG, "SDK initialization failed", error)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        observe()
        bindSurface()
    }

    override fun onStop() {
        visible = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        openJob?.cancel()
        captureJob?.cancel()
        recorder.cancel()
        player?.stop()
        observation?.cancel()
        observation = null
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        video.holder.removeCallback(this)
        releasePlayer()
        owner.cancel()
        super.onDestroy()
    }

    @Deprecated("Platform Activity result callback for this dependency-free sample")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == OPEN_MEDIA && resultCode == RESULT_OK && !released) {
            selectedUri = data?.data
            pendingUri = selectedUri
            openPending()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) { bindSurface() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { bindSurface() }
    override fun surfaceDestroyed(holder: SurfaceHolder) { recorder.cancel(); player?.setSurface(null) }

    private fun bindSurface() {
        val current = player ?: return
        if (visible && video.holder.surface.isValid) {
            current.setSurface(video.holder.surface)
            openPending()
        }
    }

    private fun openPending() {
        val current = player ?: return
        val uri = pendingUri ?: return
        if (!visible || !video.holder.surface.isValid) return
        pendingUri = null
        recorder.cancel()
        openJob?.cancel()
        markA = null
        openJob = owner.launch {
            try {
                if (uri.scheme == "https" || uri.scheme == "http") {
                    val result = current.loadNetwork(uri.toString(), PlaybackOptions())
                    if (result is CommandResult.Accepted) selectedUri = uri
                    showResult(result)
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    requireNotNull(contentResolver.openFileDescriptor(uri, "r")) { "Cannot open media" }.use { fd ->
                        withContext(Dispatchers.Main.immediate) {
                            if (visible && player === current && video.holder.surface.isValid) {
                                showResult(current.load(fd, PlaybackOptions()))
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { text(R.id.message, error.message.orEmpty()) }
        }
    }

    private fun observe() {
        val current = player ?: return
        if (!visible || observation != null) return
        observation = owner.launch { current.state.collect { render(it) } }
    }

    private fun render(snapshot: PlaybackSnapshot) {
        if (destroyed) return
        if (snapshot.generation != generation) { generation = snapshot.generation; markA = null }
        text(R.id.phase, snapshot.phase.name)
        text(R.id.position, "${snapshot.positionMs}/${snapshot.durationMs ?: 0}")
        text(R.id.speed_value, snapshot.speed.toString())
        text(R.id.buffer_value, getString(R.string.buffer_value, snapshot.bufferedPercent))
        text(R.id.frame_time, snapshot.framePositionNs?.toString().orEmpty())
        text(R.id.loop_value, snapshot.loop?.let { if (it.wholeVideo) "WHOLE" else "${it.startMs}/${it.endMs}" } ?: "OFF")
        text(R.id.decoders, snapshot.decoders.joinToString("\n") { "${it.factory} (${if (it.hardware) "HW" else "SW"})" })
        text(R.id.failure, snapshot.failure?.let { "${it.code}: ${it.diagnostic}" }.orEmpty())
        text(R.id.subtitle, snapshot.subtitleCue?.text.orEmpty())
        findViewById<CheckBox>(R.id.grayscale).isChecked = snapshot.videoEffect == VideoEffect.GRAYSCALE
        findViewById<CheckBox>(R.id.muted).isChecked = snapshot.muted
        findViewById<CheckBox>(R.id.whole_loop).isChecked = snapshot.loop?.wholeVideo == true
        val ready = snapshot.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
        for (id in listOf(R.id.play, R.id.pause, R.id.stop, R.id.speed_half, R.id.speed_normal, R.id.speed_double,
            R.id.grayscale, R.id.muted, R.id.whole_loop, R.id.mark_a, R.id.mark_b, R.id.clear_loop, R.id.capture)) {
            findViewById<View>(id).isEnabled = player != null && ready
        }
        // The host reloads for replay after EOS; other controls require a prepared pipeline.
        for (id in listOf(R.id.play, R.id.stop)) {
            findViewById<View>(id).isEnabled = player != null && (ready || snapshot.phase == PlaybackPhase.ENDED)
        }
        findViewById<View>(R.id.stop).isEnabled = player != null && (ready || snapshot.phase in
            setOf(PlaybackPhase.PREPARING, PlaybackPhase.ENDED, PlaybackPhase.FAILED))
        findViewById<View>(R.id.pause).isEnabled = player != null && (ready || snapshot.phase == PlaybackPhase.PREPARING)
        for (id in listOf(R.id.seek_start, R.id.seek_forward)) findViewById<View>(id).isEnabled = ready && snapshot.seekable
        findViewById<View>(R.id.step).isEnabled = ready && snapshot.seekable && snapshot.phase == PlaybackPhase.PAUSED &&
            snapshot.frameStep !in setOf(FrameStepStatus.STEPPING, FrameStepStatus.END_OF_MEDIA)
        findViewById<View>(R.id.choose_file).isEnabled = player != null
        findViewById<View>(R.id.open_network).isEnabled = player != null
        findViewById<View>(R.id.release).isEnabled = player != null
        findViewById<View>(R.id.record_start).isEnabled = ready && !recorder.busy
    }

    private fun updateRecordingControls(phase: RecordingPhase) {
        findViewById<View>(R.id.record_start).isEnabled = phase in setOf(RecordingPhase.COMPLETE, RecordingPhase.CANCELLED, RecordingPhase.FAILED) &&
            player?.state?.value?.phase == PlaybackPhase.PLAYING
        findViewById<View>(R.id.record_finish).isEnabled = phase == RecordingPhase.RECORDING
        findViewById<View>(R.id.record_cancel).isEnabled = phase in setOf(RecordingPhase.PREPARING, RecordingPhase.RECORDING, RecordingPhase.FINISHING)
    }

    private fun capture() {
        val current = player ?: return
        if (captureJob?.isActive == true) return
        captureJob = owner.launch {
            try {
                val frame = current.captureFrame()
                val destination = withContext(Dispatchers.IO) {
                    val directory = File(requireNotNull(getExternalFilesDir(null)), "captures")
                    check(directory.isDirectory || directory.mkdirs())
                    val file = File(directory, "frame-${UUID.randomUUID()}.png")
                    val bitmap = frame.toBitmap()
                    try { file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                    catch (error: Exception) { file.delete(); throw error }
                    finally { bitmap.recycle() }
                    file
                }
                text(R.id.message, getString(R.string.saved, destination.name))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { text(R.id.message, error.message.orEmpty()) }
        }
    }

    private fun releasePlayer() {
        released = true
        pendingUri = null
        openJob?.cancel()
        captureJob?.cancel()
        recorder.cancel()
        val current = player ?: return
        player = null
        current.setSurface(null)
        current.close()
        owner.launch(NonCancellable) {
            current.awaitReleased()
            Log.i(TAG, "SDK_RELEASED")
            if (!destroyed) { render(current.state.value); text(R.id.phase, PlaybackPhase.RELEASED.name) }
        }
    }

    private fun command(action: AndroidPlayer.() -> CommandResult) { player?.let { showResult(it.action()) } }
    private fun showResult(result: CommandResult) {
        text(R.id.message, if (result is CommandResult.Rejected) "${result.failure.code}: ${result.failure.diagnostic}" else getString(R.string.submitted))
        if (result is CommandResult.Rejected) player?.state?.value?.let(::render)
    }
    private fun checked(id: Int) = findViewById<CheckBox>(id).isChecked
    private fun text(id: Int, value: String) { if (!destroyed) findViewById<TextView>(id).text = value }
    private fun click(id: Int, action: () -> Unit) { findViewById<View>(id).setOnClickListener { action() } }
    companion object { private const val OPEN_MEDIA = 1; private const val TAG = "PlaybackSample" }
}
