package com.ai.playback.internal;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Isolated shell test of the production JNI session. The name matches its JNI exports;
 * this test class is never included in the SDK/app source set. ImageReader is test-only:
 * readback checks GPU output for blank frames, not a production pixel-processing path.
 */
class NativeSession {
    static final class AudioCatalog {
        final long generation, selected;
        AudioCatalog(long generation, long selected) { this.generation = generation; this.selected = selected; }
    }
    static final class Capture {
        final long generation, id, position;
        final int width, height;
        final String detail;
        final byte[] rgba;
        Capture(long generation, long id, long position, int width, int height, String detail, byte[] rgba) {
            this.generation = generation; this.id = id; this.position = position;
            this.width = width; this.height = height; this.detail = detail; this.rgba = rgba;
        }
    }
    static final class CacheWriteStats {
        final long generation, count, bytes;
        final String reasons;
        CacheWriteStats(long generation, long count, long bytes, String reasons) {
            this.generation = generation; this.count = count; this.bytes = bytes; this.reasons = reasons;
        }
    }
    final LinkedBlockingQueue<Capture> captures = new LinkedBlockingQueue<>();
    private void onNativeCapture(long generation, long id, long position, int width, int height, String detail, byte[] rgba) {
        captures.offer(new Capture(generation, id, position, width, height, detail, rgba));
    }
    native boolean nativeCapture(long handle, long generation, long id);
    native void nativeCancelCapture(long handle, long id);
    final LinkedBlockingQueue<long[]> events = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> testErrors = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> testRangeErrorTrace = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> scrubEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> bufferedRanges = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> testAudioEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> testCacheEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testRateEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testPendingRateEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testMediaIndexEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testTextIndexEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testTextOriginEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testTextStatusEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<long[]> testTextInvalidatedEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> testMediaRangeEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<Long> testProjectionHeldEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<Long> testCoverageInvalidationEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<CacheWriteStats> testCacheWriteStats = new LinkedBlockingQueue<>();
    volatile boolean testCacheFallbackStarted = false;
    volatile boolean testCacheFallbackDone = false;
    volatile int testPlayingEventsAtCacheFallbackDone = -1;
    volatile boolean testCacheLoopSeekDispatched = false;
    volatile boolean testCacheRecordingHeld = false;
    volatile int testPlayingEvents = 0;
    volatile int currentPhase = -1;
    volatile long currentPhaseGeneration = -1;
    final LinkedBlockingQueue<String> audioCatalogs = new LinkedBlockingQueue<>();
    volatile AudioCatalog latestAudioCatalog;
    final LinkedBlockingQueue<String> subtitleCatalogs = new LinkedBlockingQueue<>();
    volatile String latestSubtitleCatalog;
    final LinkedBlockingQueue<String> subtitleHistory = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> subtitleIdentityEvents = new LinkedBlockingQueue<>();
    final LinkedBlockingQueue<String> subtitleNoticeEvents = new LinkedBlockingQueue<>();
    volatile boolean testCueWireSupported, testCueWireInvalid;
    volatile String subtitle = "";
    volatile long subtitleEvents;
    volatile boolean testWatchWrongSubtitle, testWrongSubtitleObserved;
    volatile boolean testDenseSubtitleWatch, testDenseWrongSubtitle;
    volatile long testDenseSubtitleCount;
    volatile boolean testDenseAfterSwitch, testDenseOldEvent;
    volatile long subtitleGeneration = 0;
    final List<long[]> observed = new ArrayList<>();
    volatile String decoders = "";
    volatile long decoderGeneration = -1;
    volatile String mediaFormat = "";
    volatile long mediaGeneration = -1;
    volatile boolean seekable = false;
    volatile long seekableGeneration = -1;
    private void onNativeEvent(long generation, int event, long first, long second, String detail) {
        if (event == 20) System.out.println("SUBTITLE_SELECTION_EVENT gen=" + generation +
            " id=" + first + " track=" + second + " elapsed_ns=" + System.nanoTime());
        if (event == 23) subtitleNoticeEvents.offer(generation + "\t" + first + "\t" + second + "\t" + detail);
        if (testDenseAfterSwitch && generation == 1 && (event == 21 || event == 1008 || event == 1010))
            testDenseOldEvent = true;
        if (event == 8) {
            testErrors.offer(generation + "\t" + first + "\t" + detail);
            testRangeErrorTrace.offer(generation + "\terror\t" + first + "\t" + detail);
        }
        if (event == 1004) testRangeErrorTrace.offer(generation + "\trange\t" + detail);
        if (event == 1) {
            currentPhase = (int) first;
            currentPhaseGeneration = generation;
            if (first == 2) ++testPlayingEvents;
        }
        if (event == 5) testRateEvents.offer(new long[] {generation, first});
        if (event == 1002) testPendingRateEvents.offer(new long[] {generation, first});
        if (event == 1003) testMediaIndexEvents.offer(new long[] {generation, first, second});
        if (event == 1008) testTextIndexEvents.offer(new long[] {generation, first, second});
        if (event == 1009) testTextOriginEvents.offer(new long[] {generation, first, second});
        if (event == 1010) testTextStatusEvents.offer(new long[] {generation, first, second});
        if (event == 1011) testTextInvalidatedEvents.offer(new long[] {generation, first});
        if (event == 1004) testMediaRangeEvents.offer(generation + "\t" + detail);
        if (event == 1005) testProjectionHeldEvents.offer(generation);
        if (event == 1006) testCoverageInvalidationEvents.offer(generation);
        if (event == 1007) testCacheWriteStats.offer(new CacheWriteStats(generation, first, second, detail));
        if (event == 12) { mediaFormat = detail; mediaGeneration = generation; }
        if (event == 4) { seekable = first == 1; seekableGeneration = generation; }
        if (event == 6) {
            if (!detail.equals(decoders)) System.out.println("NATIVE_STEP_DECODERS " + detail.replace('\n', ' '));
            decoders = detail;
            decoderGeneration = generation;
        }
        if (event == 16) scrubEvents.offer(generation + "\t" + first + "\t" + second + "\t" + detail);
        if (event == 22) bufferedRanges.offer(generation + "\t" + first + "\t" + second + "\t" + detail);
        if (event == 1000) testAudioEvents.offer(generation + "\t" + first + "\t" + second + "\t" + detail);
        if (event == 1001) {
            if (first == 4) testCacheFallbackStarted = true;
            if (first == 5) { testPlayingEventsAtCacheFallbackDone = testPlayingEvents; testCacheFallbackDone = true; }
            if (first == 6) testCacheLoopSeekDispatched = true;
            if (first == 7) testCacheRecordingHeld = true;
            if (first != 6 && first != 7) testCacheEvents.offer(generation + "\t" + first + "\t" + second);
        }
        if (event == 17) {
            latestAudioCatalog = new AudioCatalog(generation, first);
            audioCatalogs.offer(generation + "\t" + first + "\t" + detail);
            if ("1".equals(System.getenv("PLAYBACK_TEST_AUDIO_FALLBACK")))
                System.out.println("NATIVE_AUDIO_CATALOG gen=" + generation + " selected=" + first + " tracks=" + detail.replace('\n', '|'));
        }
        if (event == 19) {
            latestSubtitleCatalog = generation + "\t" + detail;
            subtitleCatalogs.offer(latestSubtitleCatalog);
        }
        if (event == 21) {
            int firstTab = detail.indexOf('\t');
            int secondTab = firstTab < 0 ? -1 : detail.indexOf('\t', firstTab + 1);
            // Older AARs used raw Base64; retain them for explicit baseline comparisons.
            String payload = secondTab < 0 ? detail : detail.substring(secondTab + 1);
            if (secondTab >= 0) {
                try {
                    long epoch = Long.parseLong(detail.substring(0, firstTab));
                    long selection = Long.parseLong(detail.substring(firstTab + 1, secondTab));
                    if (epoch < 0 || selection < 0) testCueWireInvalid = true;
                    else {
                        testCueWireSupported = true;
                        subtitleIdentityEvents.offer(generation + "\t" + epoch + "\t" + selection + "\t" + first + "\t" + second);
                    }
                } catch (NumberFormatException badIdentity) { testCueWireInvalid = true; }
            }
            String text = payload.isEmpty() ? "" : new String(java.util.Base64.getDecoder().decode(payload), java.nio.charset.StandardCharsets.UTF_8);
            subtitleHistory.offer(generation + "\t" + text);
            subtitle = text;
            subtitleGeneration = generation;
            if (testWatchWrongSubtitle && text.startsWith("First ")) testWrongSubtitleObserved = true;
            if (testDenseSubtitleWatch && !text.isEmpty()) {
                ++testDenseSubtitleCount;
                if (!text.startsWith("Track 2 ")) testDenseWrongSubtitle = true;
            }
            ++subtitleEvents;
            System.out.println("SUBTITLE_CUE gen=" + generation + " start=" + first + " end=" + second +
                " elapsed_ns=" + System.nanoTime() + " text=" + subtitle.replace('\n', '|'));
        }
        // Publish completion after its payload. await() runs on another thread:
        // offering the event first lets it return before the catalog is visible.
        events.offer(new long[] {generation, event, first, second});
        if (event == 18) System.out.println("NATIVE_AUDIO_RESULT id=" + first + " index=" + second + " detail=" + detail);
        if (event == 8 || event == 9) System.err.println("NATIVE_STEP_ERROR " + first + " " + detail);
    }
    native long nativeCreate();
    native boolean nativeLoad(long handle, long generation, int fd, String uri, boolean test,
        int mode, int effect, boolean play, long startMs);
    native boolean nativeCommand(long handle, int kind, long value, double scalar, long endMs);
    native boolean nativeTimelineCommand(long handle, int kind, long value, double scalar, long endMs, long epoch);
    native boolean nativeSurface(long handle, Surface surface);
    native boolean nativeTestAudio(long handle, int error, int disconnectsAfterOpen);
    native boolean nativeTestCacheContinue(long handle);
    native boolean nativeTestCacheFail(long handle);
    native boolean nativeTestRecordingHoldFrames(long handle);
    native boolean nativeTestRecordingResumeFrames(long handle);
    native boolean nativeTestDemuxTrace(long handle);
    native boolean nativeTestInvalidateTextOrigin(long handle);
    native boolean nativeTestContinueTextIndex(long handle);
    native long nativeStartRecording(long handle, long generation, int fd, int width, int height, String encoder);
    native boolean nativeFinishRecording(long handle, long lease, boolean cancel);
    native boolean nativeSurfaceWithEpoch(long handle, Surface surface, long epoch);
    native boolean nativeSelectAudio(long handle, long generation, long id, int index);
    native boolean nativeSelectAudioWithEpoch(long handle, long generation, long id, int index, long epoch);
    native boolean nativeSelectSubtitle(long handle, long generation, long id, int index);
    native boolean nativeAddSubtitle(long handle, long generation, long id, byte[] title, byte[] payload);
    native void nativeRelease(long handle);
    long[] await(int kind, long value, long generation) throws Exception {
        return awaitFor(kind, value, generation, 6);
    }
    long[] awaitFor(int kind, long value, long generation, long seconds) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            long[] event = events.poll(50, TimeUnit.MILLISECONDS);
            if (event == null) continue;
            observed.add(event);
            if (event[1] == 8 || event[1] == 9) throw new AssertionError("native command failed: " + event[2]);
            if (event[0] == generation && event[1] == kind && event[2] == value) return event;
        }
        throw new AssertionError("native event deadline: kind=" + kind + " value=" + value);
    }
}

public final class NativeStepSession {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    public static void run(String directory) throws Exception {
        HandlerThread consumer = new HandlerThread("step-output-verifier");
        consumer.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        final LinkedBlockingQueue<Boolean> pictures = new LinkedBlockingQueue<>();
        output.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireNextImage()) {
                if (image == null) return;
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer data = plane.getBuffer();
                boolean nonblack = false;
                for (int y = 12; y < 84 && !nonblack; y += 8) {
                    for (int x = 12; x < 116; x += 8) {
                        int p = y * plane.getRowStride() + x * plane.getPixelStride();
                        if ((data.get(p) & 255) > 20 || (data.get(p + 1) & 255) > 20 || (data.get(p + 2) & 255) > 20) {
                            nonblack = true; break;
                        }
                    }
                }
                pictures.offer(nonblack);
            }
        }, new Handler(consumer.getLooper()));
        NativeSession session = new NativeSession();
        long handle = session.nativeCreate();
        check(handle != 0, "native session created");
        try {
            check(session.nativeSurface(handle, output.getSurface()), "GPU output attached");
            check(session.nativeCommand(handle, 10, 1, 0, -1), "speaker muted throughout shell test");
            File source = new File(directory, "tone.mp4.gpu-steps.mp4");
            List<String> expected = java.nio.file.Files.readAllLines(new File(source + ".pts").toPath());
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(session.nativeLoad(handle, 1, fd.getFd(), null, false, 1, 0, false, 0), "hardware-only paused fd load");
            }
            session.await(1, 3, 1); // PAUSED
            check(Boolean.TRUE.equals(pictures.poll(3, TimeUnit.SECONDS)), "initial nonblack GPU picture");
            // Drain duplicate redisplays of the initial image before measuring steps.
            Thread.sleep(150);
            pictures.clear();
            for (int i = 1; i < expected.size(); ++i) {
                check(session.nativeCommand(handle, 12, 0, 0, -1), "step queued");
                long[] done = session.await(15, 2, 1);
                check(Math.abs(done[3] - Long.parseLong(expected.get(i))) < 2000, "GPU output matches next ffprobe media time");
                check(Boolean.TRUE.equals(pictures.poll(2, TimeUnit.SECONDS)), "next nonblack GPU picture");
                Boolean extra;
                while ((extra = pictures.poll()) != null) check(extra, "no intervening blank output");
                System.out.println("native_gpu_step=" + i + " frame_ns=" + done[3]);
            }
            check(session.nativeCommand(handle, 12, 0, 0, -1), "EOF step queued");
            session.await(15, 3, 1);
            Boolean last;
            while ((last = pictures.poll(100, TimeUnit.MILLISECONDS)) != null) check(last, "EOF must not clear to black");
            check(session.nativeCommand(handle, 1, 0, 0, -1), "replay from retained EOF frame");
            session.await(1, 2, 1);
            check(Boolean.TRUE.equals(pictures.poll(2, TimeUnit.SECONDS)), "replay renders after EOF step");
            check(session.nativeCommand(handle, 2, 0, 0, -1), "pause replay");
            session.await(1, 3, 1);
            check(session.nativeCommand(handle, 5, 0, 2, -1), "2x requested while paused");
            session.await(5, 2000, 1);
            for (boolean whole : new boolean[] {false, true}) {
                check(session.nativeCommand(handle, 11, whole ? 0 : 325, whole ? 1 : 0, whole ? -1 : 925), "loop queued");
                session.await(14, whole ? 0 : 325, 1);
                // Configuring a loop is an accurate seek; wait for its new preroll before
                // the first step. This fixed bounded delay is test setup, not frame advance.
                Thread.sleep(200);
                pictures.clear();
                int wraps = 0;
                long previous = -1;
                for (int i = 0; i < (whole ? 84 : 32); ++i) {
                    check(session.nativeCommand(handle, 12, 0, 0, -1), "loop step queued");
                    long[] done = session.await(15, 2, 1);
                    check(Boolean.TRUE.equals(pictures.poll(2, TimeUnit.SECONDS)), "nonblack GPU loop step");
                    Boolean extra;
                    while ((extra = pictures.poll()) != null) check(extra, "no black output at GPU loop boundary");
                    if (previous >= 0 && done[3] < previous) ++wraps;
                    previous = done[3];
                }
                check(wraps >= 2, "GPU steps wrap current loop at 2x");
                System.out.println("native_gpu_loop whole=" + whole + " wraps=" + wraps);
            }
            check(session.nativeCommand(handle, 3, 0, 0, -1), "stop queued");
            session.await(1, 0, 1);
            session.nativeRelease(handle);
            session.await(10, 0, 1);
            handle = 0;
            System.out.println("PASS: production JNI hardware decode, GPU shader output, 39 VFR steps, EOF replay, 2x loop wraps and release");
        } finally {
            if (handle != 0) session.nativeRelease(handle);
            output.close();
            consumer.quitSafely();
            consumer.join(2000);
        }
    }
}
