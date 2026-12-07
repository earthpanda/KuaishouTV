package com.ai.playback.internal

import com.ai.playback.*
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class NativeAudioTracksTest {
    private fun encoded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
    private fun catalog() = "0\t${encoded("中文原声🎵")}\t${encoded("zh")}\t${encoded("AAC")}\n1\t\t\t"
    private val playing = PlaybackSnapshot(generation = 9, phase = PlaybackPhase.PLAYING,
        speed = 2.0, muted = true, loop = PlaybackLoop(500, 1500))

    @Test fun unicodeAndUnknownMetadataKeepSourceIdentity() {
        val tracks = NativeAudioTracks.decode(9, catalog())!!
        assertEquals("中文原声🎵", tracks[0].title)
        assertEquals("zh", tracks[0].language)
        assertEquals(9L, tracks[1].generation)
        assertEquals("", tracks[1].codec)
        assertEquals(emptyList<AudioTrack>(), NativeAudioTracks.decode(9, ""))
    }

    @Test fun malformedAndOversizedCatalogCannotCreatePartialTrackChoices() {
        listOf("0\t?\t\t", "1\t\t\t", "0\t\t", "0\t/w==\t\t",
            "0\t${encoded("a".repeat(257))}\t\t", "0\t${encoded("bad\ntitle")}\t\t",
            (0..64).joinToString("\n") { "$it\t\t\t" }).forEach {
            assertNull(NativeAudioTracks.decode(9, it))
        }
        assertNotNull(NativeAudioTracks.decode(9, "0\t${encoded("🎵".repeat(256))}\t\t"))
    }

    @Test fun queuedSelectionDoesNotPretendTrackHasChangedAndKeepsPlaybackOptions() {
        val listed = NativeEvents.reduce(playing, 9, 17, 0, 0, catalog())
        val pending = listed.copy(pendingAudioTrack = AudioTrackChange(4, 1))
        val update = NativeEvents.reduce(pending, 9, 17, 0, 0, catalog())
        assertEquals(0, update.selectedAudioTrackIndex)
        assertEquals(4L, update.pendingAudioTrack?.id)
        val done = NativeEvents.reduce(update, 9, 18, 4, 1, "")
        assertEquals(1, done.selectedAudioTrackIndex)
        assertNull(done.pendingAudioTrack)
        assertEquals(2.0, done.speed, 0.0)
        assertTrue(done.muted)
        assertEquals(playing.loop, done.loop)
        assertEquals(PlaybackPhase.PLAYING, done.phase)
    }

    @Test fun failedSwitchRetainsConfirmedTrackAndExposesFailure() {
        val listed = NativeEvents.reduce(playing, 9, 17, 0, 0, catalog())
            .copy(pendingAudioTrack = AudioTrackChange(5, 1))
        val failed = NativeEvents.reduce(listed, 9, 18, 5, -1, "unavailable")
        assertEquals(0, failed.selectedAudioTrackIndex)
        assertNull(failed.pendingAudioTrack)
        assertEquals(PlaybackErrorCode.AUDIO_TRACK_UNAVAILABLE, failed.failure?.code)
        assertEquals(PlaybackPhase.PLAYING, failed.phase)
    }

    @Test fun pausedSelectionStaysPendingUntilNativeConfirmationAfterResume() {
        val pending = NativeEvents.reduce(playing, 9, 17, 0, 0, catalog())
            .copy(phase = PlaybackPhase.PAUSED, pendingAudioTrack = AudioTrackChange(7, 1))
        val resumed = NativeEvents.reduce(pending, 9, 1, PlaybackPhase.PLAYING.ordinal.toLong(), 0, "")
        assertEquals(0, resumed.selectedAudioTrackIndex)
        assertEquals(7L, resumed.pendingAudioTrack?.id)
        val confirmed = NativeEvents.reduce(resumed, 9, 18, 7, 1, "")
        assertEquals(1, confirmed.selectedAudioTrackIndex)
        assertNull(confirmed.pendingAudioTrack)
    }

    @Test fun staleSourceOperationAndInvalidIndexCannotOverwriteSelection() {
        val current = NativeEvents.reduce(playing, 9, 17, 0, 0, catalog())
            .copy(pendingAudioTrack = AudioTrackChange(6, 1))
        assertSame(current, NativeEvents.reduce(current, 8, 18, 6, 1, ""))
        assertSame(current, NativeEvents.reduce(current, 9, 18, 5, 1, ""))
        assertSame(current, NativeEvents.reduce(current, 8, 17, 0, 0, catalog()))
        assertSame(current, NativeEvents.reduce(current, 9, 17, 4, 0, catalog()))
    }

    @Test fun stopErrorAndReleaseClearTracksAndPendingAndDoNotResurrect() {
        val current = NativeEvents.reduce(playing, 9, 17, 0, 0, catalog())
            .copy(pendingAudioTrack = AudioTrackChange(6, 1))
        for ((event, first) in listOf(1 to 0L, 8 to 2L, 10 to 0L)) {
            val cleared = NativeEvents.reduce(current, 9, event, first, 0, "")
            assertTrue(cleared.audioTracks.isEmpty())
            assertNull(cleared.pendingAudioTrack)
            assertNull(cleared.selectedAudioTrackIndex)
            assertSame(cleared, NativeEvents.reduce(cleared, 9, 18, 6, 1, ""))
            assertSame(cleared, NativeEvents.reduce(cleared, 9, 17, 0, 0, catalog()))
        }
    }
}
