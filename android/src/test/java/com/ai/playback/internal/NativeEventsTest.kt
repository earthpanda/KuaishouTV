package com.ai.playback.internal

import com.ai.playback.DecoderInfo
import com.ai.playback.PlaybackErrorCode
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.VideoEffect
import com.ai.playback.MediaInfo
import com.ai.playback.PlaybackLoop
import com.ai.playback.FrameStepStatus
import com.ai.playback.ScrubStatus
import com.ai.playback.VideoScrub
import org.junit.Assert.*
import org.junit.Test

class NativeEventsTest {
    @Test fun unsupportedSourceSeekIsTerminalAndKeepsExistingWireCodes() {
        assertEquals(0, PlaybackErrorCode.SOURCE_IO.ordinal)
        assertEquals(16, PlaybackErrorCode.SOURCE_CHANGED.ordinal)
        assertEquals(17, PlaybackErrorCode.SOURCE_SEEK_UNSUPPORTED.ordinal)
        val failed = NativeEvents.reduce(playing, 8, 8, 17, 0, "http_range_not_supported")
        assertEquals(PlaybackPhase.FAILED, failed.phase)
        assertEquals(PlaybackErrorCode.SOURCE_SEEK_UNSUPPORTED, failed.failure?.code)
        assertFalse(failed.seekable)
        assertSame(playing, NativeEvents.reduce(playing, 7, 8, 17, 0, "http_range_not_supported"))
    }

    @Test fun previewAcknowledgementDoesNotReplaceNewerPointerTargetOrFinishFinalSeek() {
        val dragging = playing.copy(phase = PlaybackPhase.PAUSED,
            scrub = VideoScrub(41, ScrubStatus.DRAGGING, 1800))
        val preview = NativeEvents.reduce(dragging, 8, 16, 1, 41, "400\t333333333")
        assertEquals(1800L, preview.scrub?.requestedPositionMs)
        assertEquals(333333333L, preview.scrub?.framePositionNs)
        val settling = preview.copy(scrub = preview.scrub!!.copy(status = ScrubStatus.SETTLING))
        val late = NativeEvents.reduce(settling, 8, 16, 1, 41, "400\t366666666")
        assertEquals(ScrubStatus.SETTLING, late.scrub?.status)
        assertSame(late, NativeEvents.reduce(late, 8, 16, 3, 41, "400\t400000000"))
        val done = NativeEvents.reduce(late, 8, 16, 3, 41, "1800\t1800000000")
        assertEquals(ScrubStatus.COMPLETE, done.scrub?.status)
        assertSame(done, NativeEvents.reduce(done, 8, 16, 1, 41, "400\t400000000"))
    }

    @Test fun oldGestureOrSourceCannotClearOrCompleteCurrentDrag() {
        val current = playing.copy(scrub = VideoScrub(42, ScrubStatus.SETTLING, 1200))
        assertSame(current, NativeEvents.reduce(current, 8, 16, 0, 41, ""))
        assertSame(current, NativeEvents.reduce(current, 8, 16, 3, 41, "1200\t1200000000"))
        assertSame(current, NativeEvents.reduce(current, 7, 16, 3, 42, "1200\t1200000000"))
        assertSame(current, NativeEvents.reduce(current, 8, 16, 3, 42, "invalid"))
        assertNull(NativeEvents.reduce(current, 8, 16, 0, 42, "").scrub)
    }

    @Test fun timeoutIsRecoverableAndCannotOverrideANewerTargetOrGesture() {
        val pending = playing.copy(phase = PlaybackPhase.BUFFERING,
            scrub = VideoScrub(42, ScrubStatus.SETTLING, 1200, 500_000_000))
        assertSame(pending, NativeEvents.reduce(pending, 8, 16, 4, 41, "1200\t500000000"))
        assertSame(pending, NativeEvents.reduce(pending, 8, 16, 4, 42, "900\t500000000"))
        val timedOut = NativeEvents.reduce(pending, 8, 16, 4, 42, "1200\t500000000")
        assertEquals(ScrubStatus.TIMED_OUT, timedOut.scrub?.status)
        assertFalse(timedOut.scrub!!.active)
        assertEquals(PlaybackErrorCode.SCRUB_TIMEOUT, timedOut.failure?.code)
        assertEquals(PlaybackPhase.BUFFERING, timedOut.phase)
        assertTrue(timedOut.seekable)
        assertEquals(timedOut.failure, NativeEvents.reduce(timedOut, 8, 1, PlaybackPhase.PAUSED.ordinal.toLong(), 0, "").failure)
        val retry = timedOut.copy(scrub = VideoScrub(43, ScrubStatus.DRAGGING, 2000), failure = null)
        assertSame(retry, NativeEvents.reduce(retry, 8, 16, 4, 42, "1200\t500000000"))
        assertSame(timedOut, NativeEvents.reduce(timedOut, 8, 16, 1, 42, "1200\t1200000000"))
        assertEquals(15, PlaybackErrorCode.SCRUB_TIMEOUT.ordinal)
    }

    @Test fun timeoutForEarlierVisitToSameTargetDoesNotOverrideNewMove() {
        val current = playing.copy(scrub = VideoScrub(42, ScrubStatus.DRAGGING, 1200))
        assertSame(current, NativeEvents.reduce(current, 8, 16, 4, 42, "1200\t500000000\t0", expectedScrubRevision = 2))
        val timeout = NativeEvents.reduce(current, 8, 16, 4, 42, "1200\t500000000\t2", expectedScrubRevision = 2)
        assertEquals(ScrubStatus.TIMED_OUT, timeout.scrub?.status)
    }

    @Test fun teardownClearsDragWithoutBeingResurrectedByLatePreroll() {
        val current = playing.copy(scrub = VideoScrub(42, ScrubStatus.DRAGGING, 1200))
        val stopped = NativeEvents.reduce(current, 8, 1, 0, 0, "")
        assertNull(stopped.scrub)
        assertSame(stopped, NativeEvents.reduce(stopped, 8, 16, 1, 42, "1200\t1200000000"))
        assertNull(NativeEvents.reduce(current, 8, 8, 12, 0, "seek failed").scrub)
        assertNull(NativeEvents.reduce(current, 8, 10, 0, 0, "").scrub)
    }

    @Test fun stepCompletionUsesActualNanosecondPtsAndPreservesPausedLoopAndAudioSettings() {
        val pending = playing.copy(phase = PlaybackPhase.PAUSED, frameStep = FrameStepStatus.STEPPING,
            loop = PlaybackLoop(1000, 2000), volume = 0.3, muted = true)
        val done = NativeEvents.reduce(pending, 8, 15, 2, 1_066_666_666, "")
        assertEquals(pending.copy(frameStep = FrameStepStatus.COMPLETE, framePositionNs = 1_066_666_666,
            positionMs = 1066), done)
        val end = NativeEvents.reduce(pending, 8, 15, 3, 1_966_666_666, "")
        assertEquals(FrameStepStatus.END_OF_MEDIA, end.frameStep)
        assertEquals(PlaybackPhase.PAUSED, end.phase)
    }

    @Test fun lateStepCannotResurrectStoppedFailedOrNewSource() {
        val pending = playing.copy(phase = PlaybackPhase.PAUSED, frameStep = FrameStepStatus.STEPPING)
        assertSame(pending, NativeEvents.reduce(pending, 7, 15, 2, 123, ""))
        for (state in listOf(NativeEvents.reduce(pending, 8, 1, 0, 0, ""),
                NativeEvents.reduce(pending, 8, 8, 11, 0, "timeout"), playing)) {
            assertEquals(FrameStepStatus.IDLE, state.frameStep)
            assertNull(state.framePositionNs)
            assertSame(state, NativeEvents.reduce(state, 8, 15, 2, 123, ""))
        }
    }

    @Test fun seekCancellationRejectsLateStepEvenWithinSamePausedGeneration() {
        val pending = playing.copy(phase = PlaybackPhase.PAUSED, frameStep = FrameStepStatus.STEPPING)
        val canceled = NativeEvents.reduce(pending, 8, 15, 0, -1, "")
        assertEquals(FrameStepStatus.IDLE, canceled.frameStep)
        assertSame(canceled, NativeEvents.reduce(canceled, 8, 15, 2, 123, ""))
    }

    private val playing = PlaybackSnapshot(generation = 8, phase = PlaybackPhase.PLAYING, positionMs = 5000,
        durationMs = 12000, seekable = true, speed = 1.5)

    @Test fun loopAcknowledgementPreservesPauseAndOtherPlaybackFacts() {
        val paused = playing.copy(phase = PlaybackPhase.PAUSED)
        val looping = NativeEvents.reduce(paused, 8, 14, 1234, 4567, "")
        assertEquals(paused.copy(loop = PlaybackLoop(1234, 4567)), looping)
        assertEquals(paused, NativeEvents.reduce(looping, 8, 14, -1, -1, ""))
        assertSame(looping, NativeEvents.reduce(looping, 7, 14, -1, -1, ""))
    }

    @Test fun invalidAndLateLoopCallbacksCannotActivateAnInterval() {
        for ((a, b) in listOf(-1L to 1000L, 1000L to 1499L, 2000L to 1000L, 0L to Long.MAX_VALUE))
            assertSame(playing, NativeEvents.reduce(playing, 8, 14, a, b, ""))
        val closing = playing.copy(phase = PlaybackPhase.RELEASING)
        assertSame(closing, NativeEvents.reduce(closing, 8, 14, 1000, 2000, ""))
    }

    @Test fun stopFailureEndAndReleaseClearTheCurrentLoop() {
        val looping = playing.copy(loop = PlaybackLoop(1000, 2000))
        for ((event, first) in listOf(1 to 0L, 1 to 5L, 8 to 10L, 10 to 0L))
            assertNull(NativeEvents.reduce(looping, 8, event, first, 0, "").loop)
        val rejected = NativeEvents.reduce(looping, 8, 9, 10, 0, "unsupported range")
        assertEquals(looping.loop, rejected.loop)
        assertEquals(PlaybackErrorCode.LOOP_UNAVAILABLE, rejected.failure?.code)
    }

    @Test fun intervalRejectsOverflowAndTinyRanges() {
        assertEquals(500L, PlaybackLoop(0, 500).endMs)
        for ((a, b) in listOf(-1L to 500L, 0L to 499L, 0L to Long.MAX_VALUE, Long.MAX_VALUE to 0L)) {
            try { PlaybackLoop(a, b); fail("invalid range accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun wholeVideoAcknowledgementIsDistinctFromIntervalAndClearsOnStop() {
        val full = NativeEvents.reduce(playing, 8, 14, 0, 12000, "video")
        assertEquals(PlaybackLoop(0, 12000, wholeVideo = true), full.loop)
        assertEquals(playing.positionMs, full.positionMs)
        val part = NativeEvents.reduce(full, 8, 14, 1000, 2000, "interval")
        assertFalse(part.loop!!.wholeVideo)
        assertNull(NativeEvents.reduce(full, 8, 1, 0, 0, "").loop)
    }

    @Test fun liveEffectAcknowledgementPreservesPlaybackContinuity() {
        val result = NativeEvents.reduce(playing, 8, 11, 1, 0, "")
        assertEquals(playing.copy(videoEffect = VideoEffect.GRAYSCALE), result)
        assertEquals(playing, NativeEvents.reduce(result, 8, 11, 0, 0, ""))
    }

    @Test fun staleOrReleasedEffectAcknowledgementCannotChangeTheNewSession() {
        assertSame(playing, NativeEvents.reduce(playing, 7, 11, 1, 0, ""))
        val closing = playing.copy(phase = PlaybackPhase.RELEASING)
        assertSame(closing, NativeEvents.reduce(closing, 8, 11, 1, 0, ""))
    }

    @Test fun oldSourcePositionCannotOverwriteNewSource() {
        assertSame(playing, NativeEvents.reduce(playing, 7, 2, 100, 200, ""))
    }
    @Test fun oldSourceFailureCannotFailNewSource() {
        assertSame(playing, NativeEvents.reduce(playing, 7, 8, 0, 0, "old input failed"))
    }
    @Test fun releasingSessionCannotBeResurrectedByPlayingCallback() {
        val closing = playing.copy(phase = PlaybackPhase.RELEASING)
        assertSame(closing, NativeEvents.reduce(closing, 8, 1, 2, 0, ""))
    }
    @Test fun stopClearsMediaSpecificFacts() {
        assertEquals(PlaybackSnapshot(generation = 8), NativeEvents.reduce(playing, 8, 1, 0, 0, ""))
    }
    @Test fun stopClearsFormatButRetainsPerPlayerGainAndMute() {
        val old = playing.copy(volume = 0.25, muted = true, mediaInfo = MediaInfo(videoWidth = 1920))
        assertEquals(PlaybackSnapshot(generation = 8, volume = 0.25, muted = true),
            NativeEvents.reduce(old, 8, 1, 0, 0, ""))
    }
    @Test fun audioAcknowledgementDoesNotChangePositionRateEffectOrFormat() {
        val old = playing.copy(videoEffect = VideoEffect.GRAYSCALE, mediaInfo = MediaInfo(videoWidth = 720))
        assertEquals(old.copy(volume = 0.3, muted = true), NativeEvents.reduce(old, 8, 13, 3000, 1, ""))
        assertSame(old, NativeEvents.reduce(old, 7, 13, 3000, 1, ""))
        assertSame(old, NativeEvents.reduce(old, 8, 13, 10001, 0, ""))
        assertSame(old, NativeEvents.reduce(old, 8, 13, 3000, 2, ""))
    }
    @Test fun formatAcknowledgementIsBoundedAndCannotLeakAcrossSources() {
        val wire = "1920\t1080\t30000\t1001\t1\t1\t90\t48000\t2\t1\t2\t0\tH.264\tAAC"
        val result = NativeEvents.reduce(playing, 8, 12, 0, 0, wire)
        val info = requireNotNull(result.mediaInfo)
        assertEquals(1920, info.videoWidth)
        assertEquals(2, info.audioStreamCount)
        assertEquals(90, info.rotationDegrees)
        assertEquals(30000.0 / 1001, info.frameRate!!, 0.00001)
        assertEquals(9.0 / 16, info.displayAspectRatio!!, 0.00001)
        assertSame(playing, NativeEvents.reduce(playing, 7, 12, 0, 0, wire))
        assertSame(result, NativeEvents.reduce(result, 8, 12, 0, 0, "bad envelope"))
        assertSame(result, NativeEvents.reduce(result, 8, 12, 0, 0, "x".repeat(513)))
    }
    @Test fun unknownAndAudioOnlyFormatDoesNotInventVideoDimensionsOrFrameRate() {
        val result = NativeMediaInfo.decode("0\t0\t0\t1\t0\t0\t0\t44100\t1\t0\t1\t0\t\tAAC")!!
        assertNull(result.videoWidth)
        assertNull(result.frameRate)
        assertNull(result.displayAspectRatio)
        assertNull(result.videoCodec)
        assertEquals(44100, result.audioSampleRateHz)
        val anamorphic = MediaInfo(videoWidth = 720, videoHeight = 576, pixelAspectNumerator = 16,
            pixelAspectDenominator = 15)
        assertEquals(4.0 / 3, anamorphic.displayAspectRatio!!, 0.00001)
    }
    @Test fun unsupportedRateLeavesPlaybackAndSpeedIntact() {
        val result = NativeEvents.reduce(playing, 8, 9, PlaybackErrorCode.RATE_UNAVAILABLE.ordinal.toLong(), 0, "not seekable")
        assertEquals(PlaybackPhase.PLAYING, result.phase)
        assertEquals(1.5, result.speed, 0.0)
        assertEquals(PlaybackErrorCode.RATE_UNAVAILABLE, result.failure?.code)
    }
    @Test fun rateAcknowledgementKeepsPositionPhaseDecodersAndEffect() {
        val old = playing.copy(videoEffect = VideoEffect.GRAYSCALE,
            decoders = listOf(DecoderInfo("hardware", true, true)))
        assertEquals(old.copy(speed = 2.0), NativeEvents.reduce(old, 8, 5, 2000, 0, ""))
        assertSame(old, NativeEvents.reduce(old, 7, 5, 2000, 0, ""))
    }
    @Test fun nativeFailureEndsTheSessionWithoutRetryingOrSelectingAnotherDecoder() {
        val result = NativeEvents.reduce(playing, 8, 8, PlaybackErrorCode.SOURCE_IO.ordinal.toLong(), 0, "resource:5")
        assertEquals(PlaybackPhase.FAILED, result.phase)
        assertEquals(PlaybackErrorCode.SOURCE_IO, result.failure?.code)
    }
    @Test fun changedSourceErrorIsReportedForCurrentGeneration() {
        val result = NativeEvents.reduce(playing, 8, 8, 16, 0, "source_changed_reopen_required")
        assertEquals(PlaybackPhase.FAILED, result.phase)
        assertEquals(PlaybackErrorCode.SOURCE_CHANGED, result.failure?.code)
        assertEquals("source_changed_reopen_required", result.failure?.diagnostic)
        assertSame(result, NativeEvents.reduce(result, 8, 9, PlaybackErrorCode.COMMAND_REJECTED.ordinal.toLong(), 0, "load media before play"))
        assertSame(playing, NativeEvents.reduce(playing, 7, 8, 16, 0, "source_changed_reopen_required"))
    }
    @Test fun activeDecoderReportReplacesPreviousCandidates() {
        val old = playing.copy(decoders = listOf(DecoderInfo("attempted-decoder", false, true)))
        val result = NativeEvents.reduce(old, 8, 6, 0, 0, "amcviddec-example\t1\t1\navdec_aac\t0\t0\n")
        assertEquals(listOf(DecoderInfo("amcviddec-example", true, true), DecoderInfo("avdec_aac", false, false)), result.decoders)
    }
    @Test fun unknownDurationRemainsUnknown() {
        val result = NativeEvents.reduce(playing, 8, 2, -1, -1, "")
        assertEquals(0L, result.positionMs)
        assertNull(result.durationMs)
    }
    @Test fun nativeReleaseAcknowledgementCompletesAfterQueuedLoadsWereSuperseded() {
        val closing = playing.copy(phase = PlaybackPhase.RELEASING)
        val released = NativeEvents.reduce(closing, 7, 10, 0, 0, "")
        assertEquals(PlaybackPhase.RELEASED, released.phase)
        assertFalse(released.seekable)
        assertSame(released, NativeEvents.reduce(released, 8, 2, 9000, 12000, ""))
    }
}
