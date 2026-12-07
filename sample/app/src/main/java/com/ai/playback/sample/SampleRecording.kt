package com.ai.playback.sample

import android.os.ParcelFileDescriptor
import com.ai.playback.AndroidPlayer
import com.ai.playback.PlaybackRecording
import com.ai.playback.RecordingOptions
import com.ai.playback.RecordingPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Example-owned destination; the SDK owns encoding, never the user's file or publication policy. */
internal class SampleRecording(
    private val owner: CoroutineScope,
    private val directory: File,
    private val report: (RecordingPhase, String) -> Unit,
) {
    private var job: Job? = null
    private var recording: PlaybackRecording? = null
    val busy: Boolean get() = job != null

    fun start(player: AndroidPlayer) {
        if (busy) return
        report(RecordingPhase.PREPARING, "")
        job = owner.launch {
            val destination = File(directory, "recording-${UUID.randomUUID()}.mp4")
            var complete = false
            var phase = RecordingPhase.CANCELLED
            var detail = ""
            try {
                withContext(Dispatchers.IO) {
                    check(directory.isDirectory || directory.mkdirs()) { "Cannot create recording directory" }
                    ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
                        // Keep use outside Main's cancellable context so a late open cannot leak its fd.
                        withContext(Dispatchers.Main.immediate) {
                            val active = player.startRecording(fd, RecordingOptions(640, 360))
                            recording = active
                            active.awaitStarted()
                            report(RecordingPhase.RECORDING, "")
                            val terminal = active.state.first { it.finished }
                            phase = terminal.phase
                            complete = phase == RecordingPhase.COMPLETE
                            detail = if (complete) destination.name else terminal.diagnostic
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                complete = false
                phase = RecordingPhase.FAILED
                detail = error.message.orEmpty()
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try { recording?.cancel() } finally { recording = null }
                    if (!complete) withContext(Dispatchers.IO) { destination.delete() }
                    job = null
                    // Completion is reported only after native teardown and caller-fd closure.
                    report(phase, detail)
                }
            }
        }
    }

    fun finish() {
        val active = recording ?: return
        report(RecordingPhase.FINISHING, "")
        owner.launch {
            try { active.finish() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The destination owner reports the terminal state and cleans up. */ }
        }
    }

    fun cancel() { job?.cancel() }
}
