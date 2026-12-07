package com.ai.playback.internal

import com.ai.playback.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NativeSubtitlesTest {
    private fun wire(text: String) = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
    private val track = SubtitleTrack(8, 0, "中文字幕", "zh", "UTF-8")
    private val active = PlaybackSnapshot(generation = 8, phase = PlaybackPhase.PAUSED,
        subtitleTracks = listOf(track), selectedSubtitleTrackIndex = 0, speed = 2.0, muted = true,
        loop = PlaybackLoop(500, 2500))

    @Test fun unicodeMultilineAndBoundsArePreservedWithoutMarkupInterpretation() {
        val text = "白色十字 🧩\n第二行 <b>文字</b>"
        assertEquals(text, NativeSubtitles.cue(500, 1500, wire(text))?.text)
        assertNull(NativeSubtitles.cue(-1, 1500, wire(text)))
        assertNull(NativeSubtitles.cue(500, 500, wire(text)))
        assertNull(NativeSubtitles.cue(500, 1500, "!not-base64"))
        assertNull(NativeSubtitles.cue(500, 1500, wire("bad\u0001")))
        assertNull(NativeSubtitles.cue(500, 1500, wire("x".repeat(16385))))
        assertNull(NativeSubtitles.cue(500, 1500, Base64.getEncoder().encodeToString(byteArrayOf(0xc3.toByte()))))
    }

    @Test fun staleTimelineAndSelectionCannotDeliverSubtitleAfterAReplacement() {
        val text = wire("当前字幕")
        fun apply(event: String, epoch: Long, selection: Long): PlaybackSnapshot {
            val payload = NativeSubtitles.currentCuePayload(event, epoch, selection) ?: return active
            return NativeEvents.reduce(active, 8, 21, 500, 1500, payload)
        }
        assertEquals("当前字幕", apply("3\t42\t$text", 3, 42).subtitleCue?.text)
        assertSame(active, apply("2\t42\t$text", 3, 42))
        assertSame(active, apply("3\t41\t$text", 3, 42))
        assertNull(NativeSubtitles.currentCuePayload("3\t42\t$text", 4, 43))
        assertNull(NativeSubtitles.currentCuePayload("3\t42", 3, 42))
        assertNull(NativeSubtitles.currentCuePayload("-1\t42\t$text", -1, 42))
        assertNull(NativeSubtitles.currentCuePayload("3\t42\t" + "x".repeat(21849), 3, 42))
        assertEquals("", NativeSubtitles.currentCuePayload("3\t42\t", 3, 42))
        val showing = active.copy(subtitleCue = SubtitleCue("旧字幕", 500, 1500))
        val cleared = NativeSubtitles.currentCuePayload("3\t42\t", 3, 42)!!
        assertNull(NativeEvents.reduce(showing, 8, 21, -1, -1, cleared).subtitleCue)
    }

    @Test fun positionNoticeRequiresCurrentTimelineSelectionTrackAndActualFrame() {
        fun notice(wire: String = "3\t42\t1", epoch: Long = 3, selection: Long = 42,
            track: Int? = 1, status: Long = 1, frame: Long = 220_000_000_000) =
            NativeSubtitles.positionNoticeChange(wire, epoch, selection, track, status, frame)
        assertEquals(NativeSubtitles.PositionNoticeChange.Unconfirmed(1, 220_000_000_000), notice())
        assertEquals(NativeSubtitles.PositionNoticeChange.Clear, notice(status = 0, frame = -1))
        assertNull(notice(epoch = 4))
        assertNull(notice(selection = 43))
        assertNull(notice(track = 0))
        assertNull(notice(track = null))
        assertNull(notice(track = 64, wire = "3\t42\t64"))
        assertNull(notice(frame = -1))
        assertNull(notice(status = 2))
        assertNull(notice(wire = "3\t42\t1\t4"))
        assertNull(notice(wire = "3\t42\t" + "1".repeat(65)))
    }

    @Test fun catalogUsesGenerationAndRejectsInvalidIndicesAndCounts() {
        val catalog = "0\t${wire(track.title)}\t${wire(track.language)}\t${wire(track.codec)}"
        assertEquals(listOf(track), NativeSubtitles.tracks(8, catalog))
        assertEquals(emptyList<SubtitleTrack>(), NativeSubtitles.tracks(8, ""))
        assertNull(NativeSubtitles.tracks(8, catalog.replaceFirst("0\t", "1\t")))
        assertNull(NativeSubtitles.tracks(8, (0..64).joinToString("\n") { "$it\t\t\t" }))
    }

    @Test fun queuedSelectionAndWrongAcknowledgementsCannotShowOldCue() {
        val pending = active.copy(pendingSubtitleTrack = SubtitleTrackChange(42, 0))
        assertNull(NativeEvents.reduce(pending, 8, 21, 500, 1500, wire("旧字幕")).subtitleCue)
        assertSame(pending, NativeEvents.reduce(pending, 8, 20, 41, 0, ""))
        assertSame(pending, NativeEvents.reduce(pending, 7, 20, 42, 0, ""))
        val done = NativeEvents.reduce(pending, 8, 20, 42, 0, "")
        assertNull(done.pendingSubtitleTrack)
        assertEquals(0, done.selectedSubtitleTrackIndex)
        assertEquals(active.speed, done.speed, 0.0)
        assertEquals(active.loop, done.loop)
        assertTrue(done.muted)
        assertEquals("白色十字", NativeEvents.reduce(done, 8, 21, 500, 1500, wire("白色十字")).subtitleCue?.text)
    }

    @Test fun disableFailureStopAndReleaseClearAndDoNotResurrectText() {
        val showing = active.copy(subtitleCue = SubtitleCue("中文", 500, 1500))
        val off = NativeEvents.reduce(showing.copy(pendingSubtitleTrack = SubtitleTrackChange(43, null)), 8, 20, 43, -1, "")
        assertNull(off.subtitleCue)
        assertNull(off.selectedSubtitleTrackIndex)
        assertNull(NativeEvents.reduce(off, 8, 21, 500, 1500, wire("迟到")).subtitleCue)
        val failed = NativeEvents.reduce(showing.copy(pendingSubtitleTrack = SubtitleTrackChange(43, 0)), 8, 20, 43, -2, "failed")
        assertEquals(PlaybackErrorCode.SUBTITLE_UNAVAILABLE, failed.failure?.code)
        assertNull(failed.subtitleCue)
        for (event in listOf(8, 10, 19)) {
            val clear = NativeEvents.reduce(showing, 8, event, 0, 0, "")
            assertTrue(clear.subtitleTracks.isEmpty())
            assertNull(clear.subtitleCue)
            assertNull(clear.selectedSubtitleTrackIndex)
        }
        val stopped = NativeEvents.reduce(showing, 8, 1, 0, 0, "")
        assertNull(NativeEvents.reduce(stopped, 8, 21, 500, 1500, wire("迟到")).subtitleCue)
    }

    @Test fun externalCatalogIsExplicitAndSelectionRetainsOneSourceOfTruth() {
        val embedded = "0\t${wire(track.title)}\t${wire(track.language)}\t${wire(track.codec)}"
        val external = "64\t${wire("外挂.srt")}\t\t${wire("SubRip")}\texternal"
        val catalog = NativeSubtitles.tracks(8, "$embedded\n$external")!!
        assertEquals(listOf(track, SubtitleTrack(8, 64, "外挂.srt", "", "SubRip", true)), catalog)
        assertEquals(1, NativeSubtitles.tracks(8, external)?.size)
        assertNull(NativeSubtitles.tracks(8, "$external\n$embedded"))
        assertNull(NativeSubtitles.tracks(8, external.replace("external", "unknown")))
        val pending = active.copy(subtitleTracks = catalog, pendingSubtitleTrack = SubtitleTrackChange(50, 64))
        val selected = NativeEvents.reduce(pending, 8, 20, 50, 64, "")
        assertEquals(64, selected.selectedSubtitleTrackIndex)
        assertEquals("外挂", NativeEvents.reduce(selected, 8, 21, 1, 100, wire("外挂")).subtitleCue?.text)
        assertSame(selected, NativeEvents.reduce(selected, 7, 19, 0, 0, external))
        assertTrue(NativeEvents.reduce(selected, 8, 1, 0, 0, "").subtitleTracks.isEmpty())
    }
}
