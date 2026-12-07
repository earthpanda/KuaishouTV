package com.ai.playback.sample.test

import android.content.Context
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.DecoderMode
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import com.ai.playback.SessionCacheStatus
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Runs in the sample APK so R8 can optimize both the probe and its coroutine runtime together. */
object SessionCacheChecks {
    @JvmStatic
    fun run(context: Context, mediaUrl: String, localFixture: File) {
        runBlocking { verify(context, mediaUrl, localFixture) }
    }

    @JvmStatic
    fun runSubtitleNotice(context: Context, mediaUrl: String) {
        runBlocking { verifySubtitleNotice(context, mediaUrl) }
    }

    private suspend fun verifySubtitleNotice(context: Context, mediaUrl: String) {
        val drain = HandlerThread("sample-subtitle-output").apply { start() }
        try {
            ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4).use { output ->
                output.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(drain.looper))
                val player = withTimeout(20_000) { AndroidPlayer.create(context) }
                try {
                    withContext(Dispatchers.Main) {
                        accepted(player.setSurface(output.surface))
                        accepted(player.loadNetwork(mediaUrl, PlaybackOptions(decoderMode = DecoderMode.HARDWARE_ONLY, playWhenReady = false)))
                        val prepared = await(player, "network subtitle source") {
                            it.phase == PlaybackPhase.PAUSED && it.subtitleTracks.size == 2
                        }
                        accepted(player.seekTo(10_000, SeekMode.ACCURATE))
                        await(player, "initial subtitle frame") { it.positionMs in 9_900..10_200 }
                        accepted(player.selectSubtitleTrack(prepared.subtitleTracks[1]))
                        await(player, "second subtitle selected") {
                            it.selectedSubtitleTrackIndex == 1 && it.subtitleCue?.text == "Second long"
                        }
                        markServer(mediaUrl, "mark-blank")
                        accepted(player.seekTo(6_000, SeekMode.ACCURATE))
                        await(player, "known blank frame") { it.positionMs in 5_900..6_200 && it.subtitleCue == null }
                        withTimeout(6_000) {
                            while (readServer(mediaUrl, "blank-complete") != "1") delay(40)
                        }
                        markServer(mediaUrl, "text-weak")
                        accepted(player.seekTo(220_000, SeekMode.ACCURATE))
                        val notice = withTimeout(8_000) {
                            while (player.subtitlePositionNotice.value == null) delay(20)
                            checkNotNull(player.subtitlePositionNotice.value)
                        }
                        check(notice.generation == prepared.generation && notice.trackIndex == 1 &&
                            notice.framePositionNs in 220_000_000_000L until 221_000_000_000L)
                        check(player.state.value.subtitleCue == null)
                        val frame = withTimeout(6_000) { player.captureFrame() }
                        check(frame.positionNs in 219_900_000_000L..220_300_000_000L)
                        accepted(player.play())
                        withTimeout(15_000) {
                            while (player.state.value.subtitleCue?.text != "Second next") {
                                check(player.state.value.subtitleCue?.text != "First next")
                                check(player.state.value.phase != PlaybackPhase.FAILED)
                                delay(40)
                            }
                        }
                        withTimeout(3_000) {
                            while (player.subtitlePositionNotice.value != null) delay(20)
                        }
                        accepted(player.stop())
                        await(player, "stop after subtitle notice") { it.phase == PlaybackPhase.IDLE }
                        check(player.subtitlePositionNotice.value == null)
                    }
                } finally {
                    withContext(Dispatchers.Main) { player.close() }
                    withTimeout(8_000) { player.awaitReleased() }
                }
            }
        } finally {
            drain.quitSafely()
            drain.join(5_000)
            check(!drain.isAlive) { "Surface output thread did not stop" }
        }
    }

    private suspend fun verify(context: Context, mediaUrl: String, localFixture: File) {
        val drain = HandlerThread("sample-cache-output").apply { start() }
        try {
            ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4).use { output ->
                output.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(drain.looper))
                val player = withTimeout(20_000) { AndroidPlayer.create(context) }
                try {
                    withContext(Dispatchers.Main) {
                        accepted(player.setSurface(output.surface))
                        val options = PlaybackOptions(decoderMode = DecoderMode.HARDWARE_ONLY, playWhenReady = false)
                        val initial = player.state.value
                        check(player.loadNetworkWithSessionCache(mediaUrl, options, 1L) is CommandResult.Rejected)
                        check(player.state.value == initial && player.sessionCacheStatus.value == null)

                        accepted(player.loadNetworkWithSessionCache(mediaUrl, options))
                        val prepared = await(player, "network prepared") {
                            it.phase == PlaybackPhase.PAUSED && it.subtitleTracks.size == 2 &&
                                player.sessionCacheStatus.value?.phase == SessionCacheStatus.Phase.ATTACHED
                        }
                        check(player.sessionCacheStatus.value?.generation == prepared.generation)
                        accepted(player.seekTo(10_000, SeekMode.ACCURATE))
                        await(player, "initial seek") { it.positionMs in 9_900..10_200 }
                        accepted(player.selectSubtitleTrack(prepared.subtitleTracks[1]))
                        await(player, "initial second subtitle") {
                            it.selectedSubtitleTrackIndex == 1 && it.subtitleCue?.text == "Second long"
                        }
                        accepted(player.seekTo(220_000, SeekMode.ACCURATE))
                        await(player, "cached seek") {
                            it.positionMs in 219_900..220_200 && it.subtitleCue?.text == "Second long"
                        }
                        withTimeout(12_000) {
                            while (true) {
                                val coverage = player.sessionCacheRanges.value
                                if (coverage != null && coverage.generation == prepared.generation &&
                                    coverage.ranges.any { it.startPositionMs <= 220_000 && it.endPositionMs > 220_000 }) break
                                delay(20)
                            }
                        }
                        accepted(player.selectSubtitleTrack(prepared.subtitleTracks[0]))
                        await(player, "cached seek track switch") {
                            it.selectedSubtitleTrackIndex == 0 && it.subtitleCue?.text == "First long"
                        }
                        val frame = withTimeout(6_000) { player.captureFrame() }
                        check(frame.positionNs in 219_900_000_000L..220_300_000_000L)

                        accepted(player.seekTo(10_000, SeekMode.ACCURATE))
                        await(player, "return to earlier position") {
                            it.positionMs in 9_900..10_200 && it.subtitleCue?.text == "First long"
                        }
                        markServer(mediaUrl, "mark-return")
                        accepted(player.seekTo(220_000, SeekMode.ACCURATE))
                        await(player, "reuse of previously read distant position") {
                            it.positionMs in 219_900..220_200 && it.subtitleCue?.text == "First long"
                        }
                        val revisited = withTimeout(6_000) { player.captureFrame() }
                        check(revisited.positionNs in 219_900_000_000L..220_300_000_000L)
                        markServer(mediaUrl, "mark-reopen")

                        accepted(player.selectSubtitleTrack(null))
                        await(player, "subtitle off") {
                            it.selectedSubtitleTrackIndex == null && it.pendingSubtitleTrack == null && it.subtitleCue == null
                        }
                        ParcelFileDescriptor.open(localFixture, ParcelFileDescriptor.MODE_READ_ONLY).use {
                            accepted(player.load(it, options))
                        }
                        await(player, "local replacement") {
                            it.generation != prepared.generation && it.phase == PlaybackPhase.PAUSED &&
                                it.subtitleTracks.isEmpty() && it.subtitleCue == null
                        }
                        check(player.sessionCacheStatus.value == null)
                        check(player.sessionCacheRanges.value == null)
                        val localFrame = withTimeout(6_000) { player.captureFrame() }
                        check(localFrame.positionNs in 0..300_000_000L)
                        accepted(player.stop())
                        await(player, "stop") { it.phase == PlaybackPhase.IDLE }
                        check(player.sessionCacheRanges.value == null)
                    }
                } finally {
                    withContext(Dispatchers.Main) { player.close() }
                    withTimeout(8_000) { player.awaitReleased() }
                }
            }
        } finally {
            drain.quitSafely()
            drain.join(5_000)
            check(!drain.isAlive) { "Surface output thread did not stop" }
        }
    }

    private fun accepted(result: CommandResult) {
        check(result is CommandResult.Accepted) { "Command result: $result" }
    }

    private suspend fun markServer(mediaUrl: String, action: String) { readServer(mediaUrl, action) }

    private suspend fun readServer(mediaUrl: String, action: String): String = withContext(Dispatchers.IO) {
        val connection = URL(URL(mediaUrl), "/control/$action").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            check(connection.responseCode == 200) { "Server marker $action failed" }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun await(player: AndroidPlayer, label: String, matches: (PlaybackSnapshot) -> Boolean): PlaybackSnapshot {
        try {
            return withTimeout(8_000) {
                var state = player.state.value
                while (!matches(state)) {
                    check(state.phase != PlaybackPhase.FAILED) { "$label: ${state.failure}" }
                    delay(20)
                    state = player.state.value
                }
                state
            }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("$label timed out: ${player.state.value}", error)
        }
    }
}
