package com.ai.playback.probe;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import com.ai.playback.CommandResult;
import com.ai.playback.DecoderMode;
import com.ai.playback.FrameCaptureError;
import com.ai.playback.FrameCaptureException;
import com.ai.playback.PlaybackOptions;
import com.ai.playback.PlaybackBufferedRange;
import com.ai.playback.PlaybackErrorCode;
import com.ai.playback.PlaybackPhase;
import com.ai.playback.PlaybackSnapshot;
import com.ai.playback.PlaybackRecording;
import com.ai.playback.RecordingOptions;
import com.ai.playback.RecordingPhase;
import com.ai.playback.RecordingResult;
import com.ai.playback.SessionCacheStatus;
import com.ai.playback.SubtitleCue;
import com.ai.playback.SubtitleTrack;
import com.ai.playback.SrtSubtitle;
import com.ai.playback.VideoEffect;
import com.ai.playback.VideoFrame;
import com.ai.playback.internal.NativeSession;
import java.io.File;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import kotlinx.coroutines.flow.StateFlow;

/** Uses the actual AAR Kotlin session and JNI in an isolated shell process. */
public final class KotlinSubtitleIdentityProbe {
    private static Handler main;
    private static File probeDirectory;
    private static volatile PlaybackRecording seekAudioRecording;
    private static volatile String seekAudioMarker;
    private static volatile String seekAudioWhiteLabel;
    private static boolean seekAudioWasWhite;
    private static native boolean injectCacheFailure(long handle);
    private static native boolean continueCacheRecovery(long handle);
    private static native boolean omitCacheBytes(long handle, long offset, int length);
    private static native boolean checkCacheGap(long handle, long offset, int length, int priorLength);
    private static native boolean dumpThreads(String directory);

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static int sessionCacheDescriptors() throws Exception {
        File[] descriptors = new File("/proc/self/fd").listFiles();
        check(descriptors != null, "cannot inspect process file descriptors");
        int count = 0;
        for (File descriptor : descriptors) {
            try {
                if (Os.readlink(descriptor.getAbsolutePath()).contains("/.playback-session-")) count++;
            } catch (ErrnoException closedDuringScan) {
                // Other threads may close unrelated descriptors during enumeration.
                if (closedDuringScan.errno != android.system.OsConstants.ENOENT) throw closedDuringScan;
            }
        }
        return count;
    }

    private static void awaitCacheDescriptorsReleased(String operation) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int count;
        while ((count = sessionCacheDescriptors()) != 0 && System.nanoTime() < deadline) Thread.sleep(20);
        check(count == 0, operation + " retained " + count + " session cache descriptors");
        System.out.println("CACHE_FD_RELEASED operation=" + operation);
    }

    private static <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        check(main.post(task), "main thread unavailable");
        return task.get(5, TimeUnit.SECONDS);
    }

    private static void accepted(CommandResult result, String operation) {
        check(result instanceof CommandResult.Accepted, operation + ": " + result);
    }

    private static void traceMarkedFrame(Image image, NativeSession session) {
        String marker = seekAudioMarker;
        PlaybackRecording recording = seekAudioRecording;
        if (marker == null || recording == null || image.getWidth() != 128 || image.getHeight() != 96) return;
        Image.Plane plane = image.getPlanes()[0];
        java.nio.ByteBuffer pixels = plane.getBuffer();
        int red = 0, green = 0, blue = 0, count = 0;
        for (int y = 10; y < 15; y++) for (int x = 10; x < 15; x++) {
            int offset = y * plane.getRowStride() + x * plane.getPixelStride();
            if (offset + 2 >= pixels.limit()) return;
            red += pixels.get(offset) & 255;
            green += pixels.get(offset + 1) & 255;
            blue += pixels.get(offset + 2) & 255;
            count++;
        }
        if (red / count > 230 && green / count < 35 && blue / count < 35) {
            seekAudioMarker = null;
            System.out.println("SEEK_AUDIO_SURFACE label=" + marker + " image_ns=" + image.getTimestamp() +
                " monotonic_ns=" + System.nanoTime() + " recording_ms=" + recording.getState().getValue().getDurationMs() +
                " phase=" + session.getState().getValue().getPhase() +
                " buffering=" + session.getState().getValue().getBufferedPercent());
        }
    }

    private static void traceSeekWhite(Image image) {
        String label = seekAudioWhiteLabel;
        PlaybackRecording recording = seekAudioRecording;
        if (label == null || recording == null || image.getWidth() != 128 || image.getHeight() != 96) return;
        Image.Plane plane = image.getPlanes()[0];
        java.nio.ByteBuffer pixels = plane.getBuffer();
        int sum = 0, count = 0;
        for (int y = 46; y < 50; y++) for (int x = 60; x < 68; x++) {
            int offset = y * plane.getRowStride() + x * plane.getPixelStride();
            if (offset + 2 >= pixels.limit()) return;
            sum += (pixels.get(offset) & 255) + (pixels.get(offset + 1) & 255) + (pixels.get(offset + 2) & 255);
            count += 3;
        }
        boolean white = sum / count > 225;
        if (white && !seekAudioWasWhite) {
            android.util.Log.i("PlaybackCacheTest", "event=test_seek_white label=" + label +
                " image_ns=" + image.getTimestamp() + " recording_ms=" + recording.getState().getValue().getDurationMs());
        }
        seekAudioWasWhite = white;
    }

    private static PlaybackSnapshot await(NativeSession session, String reason,
                                           Predicate<PlaybackSnapshot> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        PlaybackSnapshot current = null;
        while (System.nanoTime() < deadline) {
            current = session.getState().getValue();
            check(current.getPhase() != PlaybackPhase.FAILED, reason + ": " + current.getFailure());
            if (condition.test(current)) return current;
            Thread.sleep(20);
        }
        throw new AssertionError(reason + ": " + current);
    }

    private static void awaitUnsupportedRecovery(NativeSession session) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadline) {
            String eventPath = System.getenv("PLAYBACK_TEST_RECOVERY_EVENT_FILE");
            if (eventPath != null) {
                java.io.File eventFile = new java.io.File(eventPath);
                if (eventFile.isFile()) {
                    try (java.io.FileInputStream input = new java.io.FileInputStream(eventFile);
                         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] data = new byte[256];
                        int read;
                        while ((read = input.read(data)) != -1) output.write(data, 0, read);
                        if (new String(output.toByteArray(), StandardCharsets.UTF_8).contains("event=cache_fallback_done")) return;
                    }
                }
                // When the independent channel is configured, require it to
                // confirm completion instead of silently succeeding via logcat.
                Thread.sleep(100);
                continue;
            }
            java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int count;
            while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
            check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "startup recovery logcat check failed");
            if (new String(collected.toByteArray(), StandardCharsets.UTF_8).contains("event=cache_fallback_done")) return;
            Thread.sleep(100);
        }
        System.out.println("UNSUPPORTED_RECOVERY_TIMEOUT state=" + session.getState().getValue() +
            " cache=" + session.getSessionCacheStatus().getValue());
        throw new AssertionError("unsupported-index fallback must finish before selecting an audio track");
    }

    private static String cue(PlaybackSnapshot state) {
        SubtitleCue cue = state.getSubtitleCue();
        return cue == null ? "" : cue.getText();
    }

    private static VideoFrame captureOutputFrame(NativeSession session) throws Exception {
        CompletableFuture<VideoFrame> result = new CompletableFuture<>();
        main(() -> {
            Object immediate = session.captureFrame(new kotlin.coroutines.Continuation<VideoFrame>() {
                @Override public kotlin.coroutines.CoroutineContext getContext() {
                    return kotlin.coroutines.EmptyCoroutineContext.INSTANCE;
                }
                @Override public void resumeWith(Object value) {
                    try { kotlin.ResultKt.throwOnFailure(value); result.complete((VideoFrame) value); }
                    catch (Throwable failure) { result.completeExceptionally(failure); }
                }
            });
            if (immediate != kotlin.coroutines.intrinsics.IntrinsicsKt.getCOROUTINE_SUSPENDED())
                result.complete((VideoFrame) immediate);
            return null;
        });
        return result.get(6, TimeUnit.SECONDS);
    }

    private static long capturedFrame(NativeSession session) throws Exception {
        return captureOutputFrame(session).getPositionNs();
    }

    private static void waitCue(NativeSession session, String expected) throws Exception {
        await(session, "subtitle " + expected, state -> expected.equals(cue(state)));
    }

    private static void injectStale(NativeSession session, long epoch, long selection) throws Exception {
        Method event = NativeSession.class.getDeclaredMethod("onNativeEvent", long.class, int.class,
            long.class, long.class, String.class);
        event.setAccessible(true);
        String text = Base64.getEncoder().encodeToString("STALE-CUE".getBytes(StandardCharsets.UTF_8));
        String wire = "1".equals(System.getenv("PLAYBACK_TEST_LEGACY_CUE_WIRE")) ? text :
            epoch + "\t" + selection + "\t" + text;
        main(() -> { event.invoke(session, 1L, 21, 500_000_000L, 1_500_000_000L,
            wire); return null; });
        // The queued delivery runs before this marker on the same Android main looper.
        check(!"STALE-CUE".equals(main(() -> cue(session.getState().getValue()))),
            "stale subtitle reached the Kotlin state");
    }

    private static void clearCurrent(NativeSession session, long epoch, long selection) throws Exception {
        Method event = NativeSession.class.getDeclaredMethod("onNativeEvent", long.class, int.class,
            long.class, long.class, String.class);
        event.setAccessible(true);
        String wire = "1".equals(System.getenv("PLAYBACK_TEST_LEGACY_CUE_WIRE")) ? "" : epoch + "\t" + selection + "\t";
        main(() -> { event.invoke(session, 1L, 21, -1L, -1L, wire); return null; });
        check("".equals(main(() -> cue(session.getState().getValue()))), "current identity clear was not delivered");
    }

    private static void notice(NativeSession session, long epoch, long selection, int track,
                               long status, long frameNs) throws Exception {
        Method event = NativeSession.class.getDeclaredMethod("onNativeEvent", long.class, int.class,
            long.class, long.class, String.class);
        event.setAccessible(true);
        main(() -> { event.invoke(session, 1L, 23, status, frameNs, epoch + "\t" + selection + "\t" + track); return null; });
        main(() -> null); // Wait until the event posted to the Android main looper is delivered.
    }

    private static Object currentNotice(NativeSession session) throws Exception {
        Object flow = NativeSession.class.getMethod("getSubtitlePositionNotice").invoke(session);
        return ((StateFlow<?>) flow).getValue();
    }

    private static String networkControl(String base, String action) throws Exception {
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection)
            new java.net.URL(base + "/control/" + action).openConnection();
        connection.setConnectTimeout(2000); connection.setReadTimeout(2000);
        try {
            check(connection.getResponseCode() == 200, "network control " + action);
            try (java.io.InputStream input = connection.getInputStream()) {
                int value = input.read();
                return value < 0 ? "" : Character.toString((char) value);
            }
        } finally { connection.disconnect(); }
    }

    private static boolean externalCue(PlaybackSnapshot state, String text) {
        return Integer.valueOf(64).equals(state.getSelectedSubtitleTrackIndex()) &&
            state.getPendingSubtitleTrack() == null && text.equals(cue(state));
    }

    private static boolean subtitlesCleared(PlaybackSnapshot state) {
        return state.getSubtitleCue() == null && state.getSelectedSubtitleTrackIndex() == null &&
            state.getPendingSubtitleTrack() == null && state.getSubtitleTracks().stream().noneMatch(SubtitleTrack::getExternal);
    }

    private static void verifyExternalCache(NativeSession session, String base, String mode,
                                            PlaybackOptions options) throws Exception {
        PlaybackSnapshot initial = await(session, "cached source prepared", state ->
            state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2);
        if (System.getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED") == null)
            check(session.getSessionCacheStatus().getValue().getPhase() == com.ai.playback.SessionCacheStatus.Phase.ATTACHED,
                "cache must be initialised before recovery");
        boolean realCapacity = System.getenv("PLAYBACK_TEST_REAL_DEMAND_CAPACITY") != null;
        long firstSeekMs = realCapacity ? 50000 : 10000;
        String srt = (realCapacity ? "1\n00:00:49,000 --> 00:00:59,000\nExternal before\n\n" :
                                     "1\n00:00:09,000 --> 00:00:19,000\nExternal before\n\n") +
            "2\n00:03:39,000 --> 00:03:43,000\nExternal target\n\n" +
            "3\n00:03:44,000 --> 00:03:48,000\nExternal next\n\n";
        SrtSubtitle external = SrtSubtitle.Companion.read(
            new ByteArrayInputStream(srt.getBytes(StandardCharsets.UTF_8)), "External recovery");
        boolean capacityFallback = System.getenv("PLAYBACK_TEST_DEMAND_CAPACITY_FALLBACK") != null;
        boolean indexFallback = System.getenv("PLAYBACK_TEST_DEMAND_INDEX_FALLBACK") != null;
        boolean secondAudio = System.getenv("PLAYBACK_TEST_INDEX_SECOND_AUDIO") != null ||
            System.getenv("PLAYBACK_TEST_AUDIO_START_ONLY") != null;
        if (secondAudio) {
            check(initial.getAudioTracks().size() == 2, "second-audio test requires two audio tracks");
            if (System.getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED") != null) {
                awaitUnsupportedRecovery(session);
                PlaybackSnapshot pausedAfterRecovery = await(session, "unsupported source remains paused", state ->
                    state.getPhase() == PlaybackPhase.PAUSED && state.getPositionMs() < 500 &&
                        session.getSessionCacheStatus().getValue() != null &&
                        session.getSessionCacheStatus().getValue().getReason() == SessionCacheStatus.FallbackReason.INDEX_UNAVAILABLE);
                VideoFrame beforePause = captureOutputFrame(session);
                networkControl(base, "mark-pause-start");
                Thread.sleep(1500);
                networkControl(base, "mark-pause-end");
                VideoFrame afterPause = captureOutputFrame(session);
                check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED &&
                    afterPause.getPositionNs() == beforePause.getPositionNs(),
                    "unsupported-index recovery changed paused playback");
                android.graphics.Bitmap beforeBitmap = beforePause.toBitmap();
                android.graphics.Bitmap afterBitmap = null;
                try {
                    afterBitmap = afterPause.toBitmap();
                    check(beforeBitmap.sameAs(afterBitmap), "paused captured frame pixels changed");
                } finally {
                    beforeBitmap.recycle();
                    if (afterBitmap != null) afterBitmap.recycle();
                }
                System.out.println("UNSUPPORTED_INDEX_PAUSED position_ms=" + pausedAfterRecovery.getPositionMs());
            }
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play before second audio selection");
            if (System.getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_START") != null) awaitUnsupportedRecovery(session);
            await(session, "playing before second audio selection", state -> state.getPhase() == PlaybackPhase.PLAYING);
            PlaybackSnapshot currentTracks = session.getState().getValue();
            check(currentTracks.getAudioTracks().size() == 2, "second audio must remain available after recovery");
            accepted(main(() -> session.selectAudio(currentTracks.getAudioTracks().get(1))), "select second audio before index fallback");
            await(session, "second audio selected before index fallback", state ->
                Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) && state.getPendingAudioTrack() == null);
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause before second-audio seek");
            await(session, "second audio paused", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()));
            System.out.println("INDEX_SECOND_AUDIO_SELECTED=1");
            if (System.getenv("PLAYBACK_TEST_AUDIO_START_ONLY") != null) {
                check(capturedFrame(session) >= 0, "audio startup comparison must output a frame");
                SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                if (System.getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_START") != null) {
                    check(cache != null && cache.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                        cache.getReason() == SessionCacheStatus.FallbackReason.INDEX_UNAVAILABLE,
                        "unsupported startup index must use its explicit fallback");
                } else check(cache != null && cache.getPhase() == SessionCacheStatus.Phase.ATTACHED,
                    "audio startup comparison must retain the cache");
                System.out.println("AUDIO_START_COMPARISON=PASS");
                return;
            }
        }
        if (capacityFallback || indexFallback) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            boolean limitsObserved = false;
            while (!limitsObserved && System.nanoTime() < deadline) {
                java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                    "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
                java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int count;
                while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
                check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "queue limits logcat check failed");
                limitsObserved = new String(collected.toByteArray(), StandardCharsets.UTF_8)
                    .contains("event=test_multiqueue_limits");
                if (!limitsObserved) Thread.sleep(100);
            }
            check(limitsObserved, "queue configuration must be observed before capacity fallback");
            networkControl(base, "mark-return");
        }
        accepted(main(() -> session.command(NativeSession.SEEK, firstSeekMs, 1, -1)), "initial seek");
        if (capacityFallback || indexFallback) {
            await(session, "demand fallback", state -> {
                SessionCacheStatus status = session.getSessionCacheStatus().getValue();
                return status != null && status.getGeneration() == initial.getGeneration() &&
                    status.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                    status.getReason() == (indexFallback ? SessionCacheStatus.FallbackReason.INDEX_UNAVAILABLE :
                                                          SessionCacheStatus.FallbackReason.CAPACITY);
            });
            check(session.getSessionCacheRanges().getValue() == null, "capacity fallback retained cache ranges");
            String interrupt = System.getenv("PLAYBACK_TEST_DEMAND_FALLBACK_INTERRUPT");
            if (interrupt != null) {
                networkControl(base, "mark-pause-start");
                android.util.Log.i("PlaybackCacheTest", "event=test_demand_fallback_interrupt_requested kind=" + interrupt);
                if ("stop".equals(interrupt)) {
                    accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during demand fallback");
                    await(session, "stop during demand fallback", state -> state.getPhase() == PlaybackPhase.IDLE && subtitlesCleared(state));
                } else if ("release".equals(interrupt)) {
                    main(() -> { session.close(); return null; });
                    await(session, "release during demand fallback", state -> state.getPhase() == PlaybackPhase.RELEASED && subtitlesCleared(state));
                } else if ("local".equals(interrupt)) {
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                        accepted(main(() -> session.load(fd, null, false, options)), "local source during demand fallback");
                    }
                    await(session, "local source during demand fallback", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getGeneration() != initial.getGeneration() && state.getSubtitleTracks().size() == 2 && subtitlesCleared(state));
                    check(capturedFrame(session) >= 0, "local replacement must output a frame");
                } else throw new AssertionError("unknown demand fallback interrupt");
                check(session.getSessionCacheStatus().getValue() == null, "interrupted demand fallback retained cache status");
                networkControl(base, "mark-pause-end");
                System.out.println("DEMAND_FALLBACK_INTERRUPT=" + interrupt + " PASS");
                return;
            }
            long targetFrame = awaitFrame(session, firstSeekMs * 1_000_000L, (firstSeekMs + 3000) * 1_000_000L);
            System.out.println("DEMAND_CAPACITY_FALLBACK_FRAME_NS=" + targetFrame);
            accepted(main(() -> session.addSubtitle(external, initial.getGeneration())), "add subtitle after capacity fallback");
            await(session, "external subtitle after capacity fallback", state -> externalCue(state, "External before"));
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after capacity fallback");
            await(session, "continued playback after capacity fallback", state ->
                state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= firstSeekMs + 2000 && externalCue(state, "External before") &&
                    (!secondAudio || Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex())));
            networkControl(base, "mark-reopen");
            System.out.println("DEMAND_CAPACITY_FALLBACK=PASS");
            return;
        }
        await(session, "initial frame", state -> Math.abs(state.getPositionMs() - 10000) < 200);
        accepted(main(() -> session.addSubtitle(external, initial.getGeneration())), "add external subtitle");
        await(session, "initial external cue", state -> externalCue(state, "External before"));
        boolean prefetchStop = System.getenv("PLAYBACK_TEST_PREFETCH_STOP") != null;
        boolean prefetchSeek = System.getenv("PLAYBACK_TEST_PREFETCH_SEEK") != null;
        boolean prefetchRelease = System.getenv("PLAYBACK_TEST_PREFETCH_RELEASE") != null;
        boolean prefetchLocal = System.getenv("PLAYBACK_TEST_PREFETCH_LOCAL") != null;
        if (prefetchStop || prefetchSeek || prefetchRelease || prefetchLocal) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            boolean waiting = false;
            while (System.nanoTime() < deadline) {
                java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                    "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
                java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int count;
                while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
                String output = new String(collected.toByteArray(), StandardCharsets.UTF_8);
                check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "prefetch logcat check failed");
                if (output.lastIndexOf("event=test_prefetch_wait") > output.lastIndexOf("event=test_prefetch_resume")) {
                    waiting = true;
                    break;
                }
                Thread.sleep(100);
            }
            check(waiting, "source writer must be waiting before the operation");
            if (prefetchSeek) {
                networkControl(base, "mark-return");
                android.util.Log.i("PlaybackCacheTest", "event=test_prefetch_seek_requested");
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek while prefetch waits");
                await(session, "weak response causes fallback while prefetch waits", state -> {
                    com.ai.playback.SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                    return cache != null && cache.getGeneration() == initial.getGeneration() &&
                        cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                        cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN;
                });
                await(session, "paused target after prefetch seek", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                    state.getGeneration() == initial.getGeneration() && state.getPositionMs() >= 219900 &&
                    externalCue(state, "External target"));
                assertExternalFrame(session, "External target", 219900000000L, 223000000000L);
                networkControl(base, "mark-reopen");
                System.out.println("PREFETCH_WAIT_SEEK result=PASS");
                return;
            }
            networkControl(base, "mark-pause-start");
            if (prefetchRelease || prefetchLocal) {
                android.util.Log.i("PlaybackCacheTest", "event=test_prefetch_" + (prefetchRelease ? "release" : "local") + "_requested");
                if (prefetchRelease) {
                    main(() -> { session.close(); return null; });
                    await(session, "released while prefetch waits", state -> state.getPhase() == PlaybackPhase.RELEASED && subtitlesCleared(state));
                } else {
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                        accepted(main(() -> session.load(fd, null, false, options)), "local replacement while prefetch waits");
                    }
                    await(session, "local replacement after prefetch waits", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getGeneration() != initial.getGeneration() && state.getSubtitleTracks().size() == 2 && subtitlesCleared(state));
                    check(capturedFrame(session) >= 0, "local replacement must output a frame");
                }
                check(session.getSessionCacheStatus().getValue() == null, "previous session retains cache state");
                networkControl(base, "mark-pause-end");
                System.out.println("PREFETCH_WAIT_" + (prefetchRelease ? "RELEASE" : "LOCAL") + " result=PASS");
                return;
            }
            android.util.Log.i("PlaybackCacheTest", "event=test_prefetch_stop_requested");
            accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop while prefetch waits");
            await(session, "stopped while prefetch waits", state -> state.getPhase() == PlaybackPhase.IDLE && subtitlesCleared(state));
            check(session.getSessionCacheStatus().getValue() == null, "stopped session retains cache state");
            networkControl(base, "mark-pause-end");
            System.out.println("PREFETCH_WAIT_STOP result=PASS");
            return;
        }
        if (System.getenv("PLAYBACK_TEST_EXTERNAL_EVICT_CONTROL") != null) {
            awaitCandidates(session, 10000, -1);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            boolean evicted = false;
            while (System.nanoTime() < deadline) {
                java.util.List<?> ranges = candidateRanges(session);
                if (!ranges.isEmpty() && !candidateContains(ranges, 10000)) {
                    evicted = true;
                    System.out.println("EXTERNAL_EVICT_CONTROL withdrawn=1 ranges=" + ranges);
                    break;
                }
                Thread.sleep(50);
            }
            check(evicted, "diagnostic requires the target to be withdrawn after confirmed coverage");
        }
        boolean playing = "external-cache-playing".equals(mode);
        if (playing) {
            if (System.getenv("PLAYBACK_TEST_GATE_DEMAND_CAPACITY") != null ||
                System.getenv("PLAYBACK_TEST_GATE_INVALIDATE_INDEX") != null) networkControl(base, "mark-return");
            if (System.getenv("PLAYBACK_TEST_PROTECT_RATE_2") != null) {
                accepted(main(() -> session.command(NativeSession.RATE, 0, 2, -1)), "set diagnostic 2x rate");
                await(session, "diagnostic 2x rate acknowledged", state -> Math.abs(state.getSpeed() - 2.0) < 0.01);
                System.out.println("PROTECTION_TEST_RATE=2");
            }
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play before recovery");
            try {
                await(session, "playing with external cue", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPositionMs() >= 10500 && externalCue(state, "External before"));
            } catch (AssertionError failure) {
                if (System.getenv("PLAYBACK_TEST_EXTERNAL_RESEEK_OBSERVE") != null) {
                    try {
                        networkControl(base, "mark-external-reseek");
                        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "diagnostic reseek");
                        PlaybackSnapshot resumed = await(session, "diagnostic reseek resumed", state ->
                            state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= 10500 &&
                                externalCue(state, "External before"));
                        System.out.println("EXTERNAL_RESEEK_OBSERVATION resumed_ms=" + resumed.getPositionMs());
                        await(session, "diagnostic reseek continues", state ->
                            state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= 15000 &&
                                externalCue(state, "External before"));
                        long continuedFrame = awaitFrame(session, 15_000_000_000L, 18_900_000_000L);
                        System.out.println("EXTERNAL_RESEEK_OBSERVATION continued_frame_ns=" + continuedFrame);
                    } catch (Throwable observation) {
                        System.out.println("EXTERNAL_RESEEK_OBSERVATION failed=" + observation);
                    }
                }
                throw failure; // Preserve the original deadline and failure.
            }
            if (System.getenv("PLAYBACK_TEST_GATE_DEMAND_CAPACITY") != null) {
                await(session, "gate capacity fallback", state -> {
                    SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                    return cache != null && cache.getGeneration() == initial.getGeneration() &&
                        cache.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                        cache.getReason() == SessionCacheStatus.FallbackReason.CAPACITY;
                });
                String interrupt = System.getenv("PLAYBACK_TEST_GATE_FALLBACK_INTERRUPT");
                if (interrupt != null) {
                    await(session, "gate recovery held before rebuild", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    networkControl(base, "mark-pause-start");
                    android.util.Log.i("PlaybackCacheTest", "event=test_gate_fallback_interrupt_requested");
                    if ("stop".equals(interrupt)) {
                        accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during gate recovery");
                        await(session, "stopped during gate recovery", state -> state.getPhase() == PlaybackPhase.IDLE && subtitlesCleared(state));
                    } else if ("release".equals(interrupt)) {
                        main(() -> { session.close(); return null; });
                        await(session, "closed during gate recovery", state -> state.getPhase() == PlaybackPhase.RELEASED && subtitlesCleared(state));
                    } else if ("local".equals(interrupt)) {
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                            accepted(main(() -> session.load(fd, null, false, options)), "replace source during gate recovery");
                        }
                        await(session, "local source after gate recovery", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                            state.getGeneration() != initial.getGeneration() && state.getSubtitleTracks().size() == 2 && subtitlesCleared(state));
                        check(capturedFrame(session) >= 0, "local source must output a frame after gate recovery");
                    } else throw new AssertionError("unknown gate fallback interrupt");
                    check(session.getSessionCacheStatus().getValue() == null, "interrupted gate recovery retained cache status");
                    networkControl(base, "mark-pause-end");
                    System.out.println("GATE_FALLBACK_INTERRUPT=PASS operation=" + interrupt);
                    return;
                }
                try {
                    await(session, "playback after gate capacity fallback", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                        state.getPositionMs() >= 16000 && externalCue(state, "External before"));
                } catch (AssertionError original) {
                    if (System.getenv("PLAYBACK_TEST_OBSERVE_SLOW_FALLBACK") != null) {
                        long started = System.nanoTime(), end = started + TimeUnit.SECONDS.toNanos(25);
                        boolean resumed = false;
                        PlaybackSnapshot observed = null;
                        while (System.nanoTime() < end) {
                            observed = session.getState().getValue();
                            if (observed.getPhase() == PlaybackPhase.PLAYING && observed.getPositionMs() >= 16000 &&
                                externalCue(observed, "External before")) { resumed = true; break; }
                            Thread.sleep(100);
                        }
                        long frame = resumed ? capturedFrame(session) : -1;
                        System.out.println("GATE_CAPACITY_SLOW_OBSERVATION resumed=" + resumed +
                            " elapsed_after_failure_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) +
                            " frame_ns=" + frame + " state=" + observed);
                    }
                    throw original; // Keep the original assertion and failure.
                }
                long resumedFrame = awaitFrame(session, 16_000_000_000L, 18_900_000_000L);
                System.out.println("GATE_CAPACITY_FALLBACK_FRAME_NS=" + resumedFrame);
                networkControl(base, "mark-reopen");
                return;
            }
            if (System.getenv("PLAYBACK_TEST_GATE_INVALIDATE_INDEX") != null) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                boolean fallback = false;
                long lastPlaybackPosition = 10000;
                while (!fallback && System.nanoTime() < deadline) {
                    PlaybackSnapshot state = session.getState().getValue();
                    check(state.getPhase() != PlaybackPhase.FAILED, "gate index fallback failed: " + state.getFailure());
                    lastPlaybackPosition = Math.max(lastPlaybackPosition, state.getPositionMs());
                    SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                    fallback = cache != null && cache.getGeneration() == initial.getGeneration() &&
                        cache.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                        cache.getReason() == SessionCacheStatus.FallbackReason.INDEX_UNAVAILABLE;
                    if (!fallback) Thread.sleep(100);
                }
                check(fallback, "invalidated gate index did not trigger its fallback");
                final long resumeTarget = lastPlaybackPosition + 1000;
                await(session, "playback after gate index fallback", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPositionMs() >= resumeTarget && Integer.valueOf(64).equals(state.getSelectedSubtitleTrackIndex()));
                long resumedFrame = awaitFrame(session, resumeTarget * 1_000_000L, (resumeTarget + 3000) * 1_000_000L);
                System.out.println("GATE_INDEX_FALLBACK_FRAME_NS=" + resumedFrame);
                networkControl(base, "mark-reopen");
                return;
            }
            if (System.getenv("PLAYBACK_TEST_EXTERNAL_SUSTAINED") != null) {
                await(session, "external playback continues", state ->
                    state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= 15000 &&
                        externalCue(state, "External before"));
                long frame = awaitFrame(session, 15_000_000_000L, 18_900_000_000L);
                System.out.println("EXTERNAL_SUSTAINED_FRAME_NS=" + frame);
            }
            if (System.getenv("PLAYBACK_TEST_PROTECT_PAUSE_PREFETCH") != null) {
                accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause protected playback");
                PlaybackSnapshot paused = await(session, "protected playback paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                long pausedFrame = capturedFrame(session);
                networkControl(base, "mark-pause-start");
                awaitCandidates(session, paused.getPositionMs(), -1);
                long endBefore = -1;
                for (Object range : candidateRanges(session)) {
                    long start = ((Number) range.getClass().getMethod("getStartPositionMs").invoke(range)).longValue();
                    long end = ((Number) range.getClass().getMethod("getEndPositionMs").invoke(range)).longValue();
                    if (start <= paused.getPositionMs() && paused.getPositionMs() < end) endBefore = end;
                }
                check(endBefore >= 0 && endBefore <= 596000, "paused coverage has no forward test target: " + endBefore);
                awaitCandidates(session, endBefore + 2000, -1);
                check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED && capturedFrame(session) == pausedFrame,
                    "prefetch changed paused playback");
                networkControl(base, "mark-pause-end");
                System.out.println("PROTECTED_PAUSE_PREFETCH old_end_ms=" + endBefore + " target_ms=" + (endBefore + 2000));
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume protected playback");
            }
            if (System.getenv("PLAYBACK_TEST_GATE_DEMAND_HOLD") != null) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                boolean held = false;
                while (!held && System.nanoTime() < deadline) {
                    java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                        "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
                    java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int count;
                    while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
                    check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "gate worker logcat check failed");
                    held = new String(collected.toByteArray(), StandardCharsets.UTF_8).contains("event=test_demand_worker_held");
                    if (!held) Thread.sleep(100);
                }
                check(held, "gate demand must be held before the new seek");
                if (System.getenv("PLAYBACK_TEST_PREPARE_BEFORE_GATE") != null &&
                    System.getenv("PLAYBACK_TEST_GATE_INTERRUPT") != null) {
                    // Give the real network writer time to make observable
                    // progress while the candidate calculation stays held.
                    Thread.sleep(1500);
                }
                String interrupt = System.getenv("PLAYBACK_TEST_GATE_INTERRUPT");
                if (interrupt != null) {
                    networkControl(base, "mark-pause-start");
                    android.util.Log.i("PlaybackCacheTest", "event=test_gate_interrupt_requested");
                    if ("stop".equals(interrupt)) {
                        accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop while gate demand is held");
                        await(session, "stopped while gate demand is held", state -> state.getPhase() == PlaybackPhase.IDLE && subtitlesCleared(state));
                    } else if ("release".equals(interrupt)) {
                        main(() -> { session.close(); return null; });
                        await(session, "closed while gate demand is held", state -> state.getPhase() == PlaybackPhase.RELEASED && subtitlesCleared(state));
                    } else if ("local".equals(interrupt)) {
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                            accepted(main(() -> session.load(fd, null, false, options)), "replace source while gate demand is held");
                        }
                        await(session, "local source after held gate demand", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                            state.getGeneration() != initial.getGeneration() && state.getSubtitleTracks().size() == 2 && subtitlesCleared(state));
                        check(capturedFrame(session) >= 0, "local replacement must output a frame");
                    } else throw new AssertionError("unknown gate interrupt");
                    check(session.getSessionCacheStatus().getValue() == null, "interrupted gate retained cache state");
                    networkControl(base, "mark-pause-end");
                    System.out.println("GATE_INTERRUPT_SCENARIO=PASS operation=" + interrupt);
                    return;
                }
                android.util.Log.i("PlaybackCacheTest", "event=test_gate_handoff_seek_requested");
                accepted(main(() -> session.command(NativeSession.SEEK, 40000, 1, -1)), "seek while gate demand is held");
                long frame = awaitFrame(session, 40_000_000_000L, 43_000_000_000L);
                try {
                    await(session, "gate handoff continues playing", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                        state.getPositionMs() >= 42000 && session.getSessionCacheStatus().getValue() != null &&
                        session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED);
                } catch (AssertionError original) {
                    long started = System.nanoTime(), end = started + TimeUnit.SECONDS.toNanos(12);
                    PlaybackSnapshot observed = session.getState().getValue();
                    while (System.nanoTime() < end && observed.getPhase() != PlaybackPhase.FAILED &&
                           !(observed.getPhase() == PlaybackPhase.PLAYING && observed.getPositionMs() >= 42000 &&
                             session.getSessionCacheStatus().getValue() != null &&
                             session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED)) {
                        Thread.sleep(100);
                        observed = session.getState().getValue();
                    }
                    System.out.println("GATE_HANDOFF_OBSERVATION elapsed_after_failure_ms=" +
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " state=" + observed);
                    throw original; // The original eight-second assertion remains authoritative.
                }
                System.out.println("GATE_HANDOFF_TARGET_FRAME_NS=" + frame);
                System.out.println("GATE_HANDOFF_SCENARIO=PASS");
                return;
            }
            if (System.getenv("PLAYBACK_TEST_PREEXISTING_PROTECTION") != null) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                boolean protectedOld = false;
                String protectionEvent = System.getenv("PLAYBACK_TEST_PROTECT_GATE_RUNWAY") != null
                    ? "test_gate_runway_protection" : "test_playback_protection";
                java.util.regex.Pattern oldProtection = java.util.regex.Pattern.compile(
                    "event=" + protectionEvent + " frame_ns=(\\d+)[^\\r\\n]*result=0(?:\\s|$)");
                while (!protectedOld && System.nanoTime() < deadline) {
                    java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                        "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
                    java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int count;
                    while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
                    check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "old protection logcat check failed");
                    java.util.regex.Matcher match = oldProtection.matcher(new String(collected.toByteArray(), StandardCharsets.UTF_8));
                    while (match.find()) {
                        long protectedFrame = Long.parseLong(match.group(1));
                        if (protectedFrame >= 10_000_000_000L && protectedFrame < 20_000_000_000L) {
                            protectedOld = true; break;
                        }
                    }
                    if (!protectedOld) Thread.sleep(100);
                }
                check(protectedOld, "existing playback must have confirmed protection before the next seek");
                android.util.Log.i("PlaybackCacheTest", "event=test_handoff_second_seek_requested");
                System.out.println("PREEXISTING_PLAYBACK_PROTECTION=1");
                accepted(main(() -> session.command(NativeSession.SEEK, 20000, 1, -1)), "seek with old playback protected");
                boolean overlapping = System.getenv("PLAYBACK_TEST_OVERLAPPING_DEMAND") != null;
                if (overlapping) {
                    long heldDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                    boolean held = false;
                    while (!held && System.nanoTime() < heldDeadline) {
                        java.lang.Process dump = new ProcessBuilder("logcat", "-d", "--pid=" + android.os.Process.myPid(),
                            "-s", "PlaybackCacheTest:I", "*:S").redirectErrorStream(true).start();
                        java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
                        byte[] chunk = new byte[4096];
                        int count;
                        while ((count = dump.getInputStream().read(chunk)) != -1) collected.write(chunk, 0, count);
                        check(dump.waitFor(3, TimeUnit.SECONDS) && dump.exitValue() == 0, "held demand logcat check failed");
                        held = new String(collected.toByteArray(), StandardCharsets.UTF_8)
                            .contains("event=test_demand_worker_held");
                        if (!held) Thread.sleep(100);
                    }
                    check(held, "the second seek must be held in the index worker");
                    android.util.Log.i("PlaybackCacheTest", "event=test_handoff_third_seek_requested");
                    accepted(main(() -> session.command(NativeSession.SEEK, 30000, 1, -1)), "replace held seek");
                }
                boolean rejected = System.getenv("PLAYBACK_TEST_REJECT_OVERLAPPING_SEEK") != null;
                long targetFrame = overlapping && !rejected ? awaitFrame(session, 30_000_000_000L, 33_000_000_000L)
                                               : awaitFrame(session, 20_000_000_000L, 23_000_000_000L);
                System.out.println("HANDOFF_TARGET_FRAME_NS=" + targetFrame);
            }
            if (System.getenv("PLAYBACK_TEST_PROTECT_LONG") != null) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                PlaybackSnapshot current = null;
                while (System.nanoTime() < deadline) {
                    current = session.getState().getValue();
                    SessionCacheStatus status = session.getSessionCacheStatus().getValue();
                    check(current.getPhase() != PlaybackPhase.FAILED && status != null &&
                          status.getPhase() == SessionCacheStatus.Phase.ATTACHED,
                          "long protection playback unexpectedly left the cache: " + current);
                    if (current.getPhase() == PlaybackPhase.PLAYING && current.getPositionMs() >= 35000) break;
                    Thread.sleep(20);
                }
                check(current != null && current.getPhase() == PlaybackPhase.PLAYING && current.getPositionMs() >= 35000,
                      "long protection playback did not reach 35 seconds: " + current);
                long frame = awaitFrame(session, 35_000_000_000L, 39_900_000_000L);
                System.out.println("PROTECTED_LONG_FRAME_NS=" + frame);
            }
            if (System.getenv("PLAYBACK_TEST_PROTECT_PAUSE_PREFETCH") != null) {
                System.out.println("PROTECTED_PAUSE_PREFETCH_SCENARIO=PASS");
                return; // This scenario tests pause/resume; weak-origin recovery has separate assertions.
            }
            if (System.getenv("PLAYBACK_TEST_GATE_DEMAND_ONLY") != null) {
                System.out.println("GATE_DEMAND_SUCCESS_SCENARIO=PASS");
                return; // This scenario isolates successful reservation and continued cached playback.
            }
        }
        networkControl(base, "mark-return");
        accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek beyond the cache");
        await(session, "weak response causes fallback", state -> {
            com.ai.playback.SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
            return cache != null && cache.getGeneration() == initial.getGeneration() &&
                cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN;
        });
        if (mode.endsWith("-stop") || mode.endsWith("-local") || mode.endsWith("-release")) {
            await(session, "recovery held before graph rebuild", state -> state.getPhase() == PlaybackPhase.PREPARING);
            if (mode.endsWith("-stop")) {
                accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during recovery");
                await(session, "stopped and subtitles cleared", state -> state.getPhase() == PlaybackPhase.IDLE && subtitlesCleared(state));
            } else if (mode.endsWith("-local")) {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                    accepted(main(() -> session.load(fd, null, false, options)), "local replacement during recovery");
                }
                await(session, "local replacement ready", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                    state.getGeneration() != initial.getGeneration() && state.getSubtitleTracks().size() == 2 && subtitlesCleared(state));
                check(capturedFrame(session) >= 0, "local replacement outputs a video frame");
            } else {
                main(() -> { session.close(); return null; });
                await(session, "released and subtitles cleared", state -> state.getPhase() == PlaybackPhase.RELEASED && subtitlesCleared(state));
            }
            check(session.getSessionCacheStatus().getValue() == null, "abandoned cache state survived");
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < until) {
                check(subtitlesCleared(session.getState().getValue()), "old subtitle returned after recovery cancellation");
                Thread.sleep(20);
            }
            networkControl(base, "mark-reopen");
            return;
        }

        PlaybackPhase intent = playing ? PlaybackPhase.PLAYING : PlaybackPhase.PAUSED;
        try {
            await(session, "recovered playback and target external cue", state -> state.getPhase() == intent &&
                state.getGeneration() == initial.getGeneration() && state.getPositionMs() >= 219900 && externalCue(state, "External target"));
        } catch (AssertionError original) {
            if (System.getenv("PLAYBACK_TEST_OBSERVE_SLOW_FALLBACK") != null) {
                long started = System.nanoTime(), deadline = started + TimeUnit.SECONDS.toNanos(40);
                boolean resumed = false;
                PlaybackSnapshot observed = null;
                while (System.nanoTime() < deadline) {
                    observed = session.getState().getValue();
                    if (observed.getPhase() == PlaybackPhase.FAILED) break;
                    if (observed.getPhase() == intent && observed.getGeneration() == initial.getGeneration() &&
                        observed.getPositionMs() >= 219900 && externalCue(observed, "External target")) {
                        resumed = true; break;
                    }
                    Thread.sleep(100);
                }
                System.out.println("SLOW_FALLBACK_OBSERVATION resumed=" + resumed + " elapsed_after_failure_ms=" +
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " state=" + observed);
            }
            throw original; // Preserve the original deadline and outcome.
        }
        if (playing) {
            await(session, "position progresses after recovery", state -> state.getPositionMs() >= 220800 && externalCue(state, "External target"));
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause recovered playback");
            await(session, "paused target external cue", state -> state.getPhase() == PlaybackPhase.PAUSED && externalCue(state, "External target"));
        }
        assertExternalFrame(session, "External target", 219900000000L, 223000000000L);
        networkControl(base, "mark-reopen");

        accepted(main(() -> session.command(NativeSession.SEEK, 223500, 1, -1)), "seek into the subtitle gap");
        await(session, "no old cue in gap", state -> Math.abs(state.getPositionMs() - 223500) < 200 && externalCue(state, ""));
        awaitFrame(session, 223000000000L, 224000000000L);
        accepted(main(() -> session.command(NativeSession.SEEK, 224200, 1, -1)), "seek to next external cue");
        await(session, "next external cue", state -> externalCue(state, "External next"));
        assertExternalFrame(session, "External next", 224000000000L, 228000000000L);

        accepted(main(() -> session.selectSubtitle(initial.getSubtitleTracks().get(1))), "switch to embedded after recovery");
        await(session, "embedded selected in its blank interval", state -> Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
            state.getPendingSubtitleTrack() == null && state.getSubtitleCue() == null);
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play to the next embedded cue");
        await(session, "embedded replaces external", state -> state.getPhase() == PlaybackPhase.PLAYING &&
            Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second next".equals(cue(state)));
        accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause on the next embedded cue");
        await(session, "paused with embedded cue", state -> state.getPhase() == PlaybackPhase.PAUSED && "Second next".equals(cue(state)));
        SubtitleTrack track = session.getState().getValue().getSubtitleTracks().stream().filter(SubtitleTrack::getExternal).findFirst().get();
        accepted(main(() -> session.selectSubtitle(track)), "reselect the installed external subtitle");
        await(session, "external replaces embedded", state -> externalCue(state, "External next"));
        assertExternalFrame(session, "External next", 225000000000L, 228000000000L);
        accepted(main(() -> session.selectSubtitle(null)), "turn subtitles off");
        await(session, "subtitle off after recovery", state -> state.getSelectedSubtitleTrackIndex() == null &&
            state.getPendingSubtitleTrack() == null && state.getSubtitleCue() == null);
        accepted(main(() -> session.command(NativeSession.SEEK, 224200, 1, -1)), "seek while subtitles are off");
        await(session, "subtitle off survives seek", state -> Math.abs(state.getPositionMs() - 224200) < 200 && cue(state).isEmpty());
        check(currentNotice(session) == null, "external subtitles must not publish embedded-subtitle notices");
    }

    private static void assertExternalFrame(NativeSession session, String text, long lower, long upper) throws Exception {
        long frame = awaitFrame(session, lower, upper);
        SubtitleCue current = session.getState().getValue().getSubtitleCue();
        check(frame >= lower && frame < upper && current != null && text.equals(current.getText()) &&
            frame >= current.getStartPositionNs() && frame < current.getEndPositionNs(), "frame does not match " + text + ": " + frame);
    }

    private static long awaitFrame(NativeSession session, long lower, long upper) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        long frame = -1;
        while (System.nanoTime() < deadline) {
            try {
                frame = capturedFrame(session);
                if (frame >= lower && frame < upper) return frame;
            } catch (ExecutionException failure) {
                if (!(failure.getCause() instanceof FrameCaptureException) ||
                    ((FrameCaptureException) failure.getCause()).getCode() != FrameCaptureError.NO_FRAME) throw failure;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("no output frame in [" + lower + ", " + upper + "): " + frame +
            " state=" + session.getState().getValue());
    }

    private static void verifyAudioCache(NativeSession session, String base, String mode,
                                         PlaybackOptions options) throws Exception {
        PlaybackSnapshot initial = await(session, "dual audio prepared", state ->
            state.getPhase() == PlaybackPhase.PAUSED && state.getAudioTracks().size() == 2 &&
                Integer.valueOf(0).equals(state.getSelectedAudioTrackIndex()));
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "audio test requires an attached cache");
        accepted(main(() -> session.command(NativeSession.VOLUME, 0, 0.1, -1)), "lower playback volume");
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play cached audio");
        if (System.getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_START") != null) {
            awaitUnsupportedRecovery(session);
            PlaybackSnapshot recovered = await(session, "unsupported audio resumed", state ->
                state.getPhase() == PlaybackPhase.PLAYING && state.getAudioTracks().size() == 2 &&
                    session.getSessionCacheStatus().getValue() != null &&
                    session.getSessionCacheStatus().getValue().getReason() == SessionCacheStatus.FallbackReason.INDEX_UNAVAILABLE);
            accepted(main(() -> session.selectAudio(recovered.getAudioTracks().get(1))), "select audio after unsupported-index fallback");
            await(session, "second audio selected after unsupported-index fallback", state ->
                Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) && state.getPendingAudioTrack() == null);
            PlaybackRecording recording = startRecording(session, "cache-audio-fallback-output.mp4");
            Thread.sleep(3000);
            check(finishRecording(recording).getVideoFrames() > 20, "unsupported audio recording must have video");
            System.out.println("UNSUPPORTED_AUDIO_OUTPUT=PASS");
            return;
        }
        await(session, "playing before track selection", state -> state.getPhase() == PlaybackPhase.PLAYING &&
            state.getPositionMs() > 300);
        accepted(main(() -> session.selectAudio(initial.getAudioTracks().get(1))), "select the 880Hz track");
        await(session, "second audio selected", state ->
            Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) && state.getPendingAudioTrack() == null);
        accepted(main(() -> session.command(NativeSession.RATE, 0, 2, -1)), "set 2x playback");
        await(session, "2x confirmed", state -> state.getSpeed() == 2);
        boolean paused = mode.endsWith("-paused");
        boolean looping = mode.endsWith("-loop");
        boolean whole = mode.endsWith("-whole");
        if (whole) {
            accepted(main(() -> session.command(NativeSession.LOOP, 0, 1, -1)), "enable whole-video loop");
            await(session, "whole-video loop confirmed", state -> state.getLoop() != null && state.getLoop().getWholeVideo());
        }
        if (paused) {
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause before recovery");
            await(session, "paused before recovery", state -> state.getPhase() == PlaybackPhase.PAUSED);
        }
        networkControl(base, "mark-return");
        accepted(main(() -> looping ? session.command(NativeSession.LOOP, 220000, 0, 225000)
            : session.command(NativeSession.SEEK, 220000, 1, -1)), "request uncached target");
        await(session, "cache rejected weak range", state -> {
            SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
            return cache != null && cache.getGeneration() == initial.getGeneration() &&
                cache.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                cache.getReason() == SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN;
        });
        if (mode.endsWith("-stop") || mode.endsWith("-local")) {
            await(session, "held audio recovery", state -> state.getPhase() == PlaybackPhase.PREPARING);
            if (mode.endsWith("-stop")) {
                accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop selected audio recovery");
                await(session, "stopped during audio recovery", state -> state.getPhase() == PlaybackPhase.IDLE &&
                    state.getAudioTracks().isEmpty() && state.getSelectedAudioTrackIndex() == null);
            } else {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"),
                        ParcelFileDescriptor.MODE_READ_ONLY)) {
                    accepted(main(() -> session.load(fd, null, false, options)), "replace source while recovering audio");
                }
                await(session, "replacement source ready", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                    state.getGeneration() != initial.getGeneration() && state.getAudioTracks().size() == 1 &&
                    Integer.valueOf(0).equals(state.getSelectedAudioTrackIndex()) && state.getSpeed() == 1);
                awaitFrame(session, 0, 500_000_000L);
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < deadline) {
                PlaybackSnapshot state = session.getState().getValue();
                check(session.getSessionCacheStatus().getValue() == null && state.getPendingAudioTrack() == null &&
                    !Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) &&
                    state.getPhase() == (mode.endsWith("-stop") ? PlaybackPhase.IDLE : PlaybackPhase.PAUSED),
                    "cancelled audio recovery changed state: " + state);
                Thread.sleep(20);
            }
            networkControl(base, "mark-reopen");
            return;
        }
        await(session, "recovered selected audio and intent", state -> state.getGeneration() == initial.getGeneration() &&
            state.getPhase() == (paused ? PlaybackPhase.PAUSED : PlaybackPhase.PLAYING) &&
            state.getPositionMs() >= 219900 && Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) &&
            state.getPendingAudioTrack() == null && state.getSpeed() == 2 &&
            (!looping || (state.getLoop() != null && state.getLoop().getStartMs() == 220000 &&
                state.getLoop().getEndMs() == 225000)) &&
            (!whole || (state.getLoop() != null && state.getLoop().getWholeVideo())));
        long first = awaitFrame(session, 219900000000L, 225000000000L);
        networkControl(base, "mark-reopen");
        if (paused) {
            Thread.sleep(500);
            check(capturedFrame(session) == first && session.getState().getValue().getPhase() == PlaybackPhase.PAUSED,
                "paused recovery must keep the target frame still");
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume recovered audio");
            await(session, "resumed after explicit play", state -> state.getPhase() == PlaybackPhase.PLAYING);
        }
        if (looping) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            long previous = first;
            int wraps = 0;
            while (wraps < 2 && System.nanoTime() < deadline) {
                long frame = capturedFrame(session);
                check(frame >= 219900000000L && frame < 225000000000L, "frame escaped recovered loop: " + frame);
                if (previous - frame > 2_500_000_000L) wraps++;
                previous = frame;
                Thread.sleep(40);
            }
            check(wraps == 2, "two recovered loop wraps required: " + wraps);
            System.out.println("CACHE_AUDIO_LOOP_WRAPS=" + wraps);
        } else {
            // Measure steady playback after the first post-recovery/resume frame
            // has advanced. State PLAYING can precede that first rendered frame.
            long startFrame = awaitFrame(session, first + 800_000_000L, 230000000000L);
            long start = System.nanoTime();
            Thread.sleep(1250);
            double speed = (capturedFrame(session) - startFrame) / (double) (System.nanoTime() - start);
            System.out.println("CACHE_AUDIO_FRAME_SPEED=" + speed);
            check(speed >= 1.6 && speed <= 2.4, "recovered frame speed: " + speed);
        }
        PlaybackRecording recording = startRecording(session, "cache-audio-fallback-output.mp4");
        Thread.sleep(3000);
        check(finishRecording(recording).getVideoFrames() > 30, "audio recording must have video");
    }

    private static PlaybackRecording startRecording(NativeSession session, String name) throws Exception {
        File file = new File(probeDirectory, name);
        PlaybackRecording recording;
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(file,
                ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
            recording = main(() -> session.startRecording(fd, new RecordingOptions(320, 240)));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (recording.getState().getValue().getPhase() == RecordingPhase.PREPARING && System.nanoTime() < deadline)
            Thread.sleep(40);
        check(recording.getState().getValue().getPhase() == RecordingPhase.RECORDING, "audio recording did not start");
        return recording;
    }

    private static RecordingResult finishRecording(PlaybackRecording recording) throws Exception {
        CompletableFuture<RecordingResult> result = new CompletableFuture<>();
        main(() -> {
            Object immediate = recording.finish(new kotlin.coroutines.Continuation<RecordingResult>() {
                @Override public kotlin.coroutines.CoroutineContext getContext() {
                    return kotlin.coroutines.EmptyCoroutineContext.INSTANCE;
                }
                @Override public void resumeWith(Object value) {
                    try { kotlin.ResultKt.throwOnFailure(value); result.complete((RecordingResult) value); }
                    catch (Throwable failure) { result.completeExceptionally(failure); }
                }
            });
            if (immediate != kotlin.coroutines.intrinsics.IntrinsicsKt.getCOROUTINE_SUSPENDED())
                result.complete((RecordingResult) immediate);
            return null;
        });
        return result.get(8, TimeUnit.SECONDS);
    }

    private static void verifyRecordingCache(NativeSession session, String base) throws Exception {
        PlaybackSnapshot initial = await(session, "recording source ready", state ->
            state.getPhase() == PlaybackPhase.PAUSED && state.getAudioTracks().size() == 1);
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "recording test requires an attached cache");
        accepted(main(() -> session.command(NativeSession.VOLUME, 0, 0.15, -1)), "lower fixture volume");
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play fixture");
        awaitFrame(session, 400_000_000L, 6_000_000_000L);
        PlaybackRecording recording = startRecording(session, "cache-recording-fallback-output.mp4");
        Thread.sleep(3600);
        long before = recording.getState().getValue().getDurationMs();
        check(before >= 3200, "meaningful recording before fallback: " + before);
        networkControl(base, "mark-return");
        accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek beyond recording cache");
        await(session, "recording crosses weak cache response", state -> {
            SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
            return cache != null && cache.getGeneration() == initial.getGeneration() &&
                cache.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                cache.getReason() == SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN;
        });
        await(session, "recording source resumes", state -> state.getPhase() == PlaybackPhase.PLAYING &&
            state.getGeneration() == initial.getGeneration() && state.getPositionMs() >= 219900);
        awaitFrame(session, 219900000000L, 225000000000L);
        long resumed = recording.getState().getValue().getDurationMs();
        check(recording.getState().getValue().getPhase() == RecordingPhase.RECORDING && resumed > before,
            "same recording must survive the recovery");
        networkControl(base, "mark-reopen");
        Thread.sleep(3700);
        RecordingResult finished = finishRecording(recording);
        check(finished.getDurationMs() >= resumed + 3300 && finished.getVideoFrames() > 90,
            "recording must preserve frames and elapsed time across fallback");
        System.out.println("CACHE_RECORDING_TIMES before_ms=" + before + " resumed_ms=" + resumed +
            " duration_ms=" + finished.getDurationMs());
    }

    private static java.util.List<?> candidateRanges(NativeSession session) throws Exception {
        com.ai.playback.SessionCacheRanges snapshot = session.getSessionCacheRanges().getValue();
        if (snapshot == null) return java.util.Collections.emptyList();
        check(snapshot.getGeneration() == session.getState().getValue().getGeneration(),
            "cache range source generation must match the current source");
        return snapshot.getRanges();
    }

    private static boolean candidateContains(java.util.List<?> ranges, long target) throws Exception {
        for (Object range : ranges) {
            long start = ((Number) range.getClass().getMethod("getStartPositionMs").invoke(range)).longValue();
            long end = ((Number) range.getClass().getMethod("getEndPositionMs").invoke(range)).longValue();
            if (start <= target && target < end) return true;
        }
        return false;
    }

    private static long candidateEnd(java.util.List<?> ranges, long target) throws Exception {
        for (Object range : ranges) {
            long start = ((Number) range.getClass().getMethod("getStartPositionMs").invoke(range)).longValue();
            long end = ((Number) range.getClass().getMethod("getEndPositionMs").invoke(range)).longValue();
            if (start <= target && target < end) return end;
        }
        throw new AssertionError("missing range for " + target + ": " + ranges);
    }

    private static void awaitCandidates(NativeSession session, long first, long second) throws Exception {
        awaitCandidates(session, first, second, true);
    }

    private static void awaitCandidates(NativeSession session, long first, long second,
                                        boolean requireGap) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        java.util.List<?> ranges;
        do {
            ranges = candidateRanges(session);
            if (candidateContains(ranges, first) && (second < 0 || candidateContains(ranges, second))) {
                check(!requireGap || second < 0 || !candidateContains(ranges, (first + second) / 2),
                    "unbuffered gap must not be advertised");
                System.out.println("CACHE_CANDIDATE_RANGES " + ranges);
                return;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing candidate ranges for " + first + "," + second + ": " + ranges);
    }

    private static void awaitCurrentBufferedRange(NativeSession session, long target, long excluded) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        PlaybackBufferedRange range;
        do {
            range = session.getBufferedRange().getValue();
            if (range != null && range.getStartPositionMs() >= target - 1000 &&
                    range.getStartPositionMs() <= target + 500 && range.getEndPositionMs() > range.getStartPositionMs() &&
                    !(range.getStartPositionMs() <= excluded && excluded < range.getEndPositionMs())) {
                System.out.println("CACHE_CURRENT_BUFFERED_RANGE target_ms=" + target + " range=" + range);
                return;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing current buffered range for " + target + ": " + range);
    }

    private static void verifyCacheReuse(NativeSession session, String base, String mode,
                                         ImageReader replacement, java.util.concurrent.atomic.AtomicInteger replacementFrames) throws Exception {
        if ("cache-ranges-seek-audio".equals(mode)) {
            verifySeekAudioComparison(session, base);
            return;
        }
        boolean checkRanges = mode.startsWith("cache-ranges");
        PlaybackSnapshot initial = await(session, "cache source prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "cache must be attached");
        check(sessionCacheDescriptors() > 0, "attached cache descriptor was not observed");
        System.out.println("CACHE_FD_ATTACHED count=" + sessionCacheDescriptors());
        long first = awaitFrame(session, 0, 500_000_000L);
        networkControl(base, "mark-pause-start");
        Thread.sleep(9000);
        networkControl(base, "mark-pause-end");
        if (checkRanges) awaitCandidates(session, 10000, -1);
        String pauseCoverage = System.getenv("PLAYBACK_TEST_PAUSE_COVERAGE_MS");
        if (pauseCoverage != null) {
            long target = Long.parseLong(pauseCoverage);
            awaitCandidates(session, target, -1);
            System.out.println("PREFETCH_PAUSE_COVERAGE target_ms=" + target);
        }
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED &&
            capturedFrame(session) == first, "prefetch must leave playback paused");
        networkControl(base, "stall");
        networkControl(base, "mark-a");
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek to unwatched A");
        long a = awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED, "A must remain paused");
        networkControl(base, "mark-a-done");
        networkControl(base, "fast");
        networkControl(base, "unstall");
        networkControl(base, "mark-b");
        accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek to B");
        long b = awaitFrame(session, 219_900_000_000L, 220_100_000_000L);
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED, "B must remain paused");
        networkControl(base, "mark-b-ready");
        Thread.sleep("cache-ranges-scrub-sync".equals(mode) ? 7000 : "cache-ranges-speed-2".equals(mode) ? 5000 : 3000);
        networkControl(base, "mark-b-prefetched");
        if (checkRanges) awaitCandidates(session, 10000, 220000,
            !"cache-ranges-scrub-sync".equals(mode));
        if ("cache-ranges-source".equals(mode)) awaitCurrentBufferedRange(session, 220000, 10000);
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED &&
            capturedFrame(session) == b, "B prefetch must not play the content");
        networkControl(base, "stall");
        if (mode.startsWith("cache-ranges-surface")) {
            boolean onlineRebind = "cache-ranges-surface-online".equals(mode);
            boolean forceGraphRebuild = "cache-ranges-surface-changed".equals(mode) ||
                "cache-ranges-surface-weak".equals(mode) ||
                "cache-ranges-surface-weak-online".equals(mode) ||
                "cache-ranges-surface-weak-fast".equals(mode) ||
                "cache-ranges-surface-stop".equals(mode) ||
                "cache-ranges-surface-release".equals(mode) ||
                "cache-ranges-surface-local".equals(mode);
            if (!onlineRebind) networkControl(base, "mark-b-offline-start");
            accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "seek within cached B before output replacement");
            awaitFrame(session, 221_900_000_000L, 222_100_000_000L);
            final boolean replacementRangeConfirmed = checkRanges &&
                candidateContains(candidateRanges(session), 222000);
            await(session, "cached output replacement readiness", state ->
                state.getPhase() == PlaybackPhase.PAUSED &&
                    (state.getBufferedPercent() < 100 || replacementRangeConfirmed));
            if (forceGraphRebuild) {
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)),
                    "play before graph-rebuild surface scenario");
                awaitFrame(session, 222_200_000_000L, 223_000_000_000L);
            }
            boolean weakRebind = "cache-ranges-surface-weak".equals(mode) ||
                "cache-ranges-surface-weak-online".equals(mode) ||
                "cache-ranges-surface-weak-fast".equals(mode);
            if ("cache-ranges-surface-changed".equals(mode)) networkControl(base, "test-change-origin");
            if (weakRebind) networkControl(base, "text-weak");
            if (onlineRebind) networkControl(base, "unstall");
            boolean noBootstrap = "cache-ranges-surface-no-bootstrap".equals(mode);
            boolean interruptRebind = "cache-ranges-surface-stop".equals(mode) ||
                "cache-ranges-surface-release".equals(mode) ||
                "cache-ranges-surface-local".equals(mode);
            if (interruptRebind || noBootstrap) networkControl(base, "mark-rebind");
            // Surface recovery must return to the frame that was current when
            // the replacement was requested. The old fixed 222.2s upper
            // bound made a valid live position near the end of the 222s cue
            // look like a jump; retain a bounded 500ms tolerance instead.
            final long surfaceTargetMs = Math.max(0, capturedFrame(session) / 1_000_000L);
            android.util.Log.i("PlaybackCacheTest", "event=test_surface_replacement_requested");
            accepted(main(() -> session.surface(replacement.getSurface())), "replace output surface");
            if (System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY_BEFORE") != null)
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after surface replacement before fallback");
            if (interruptRebind) {
                long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                boolean marked = false;
                while (!marked && System.nanoTime() < pendingDeadline) {
                    marked = "1".equals(networkControl(base, "mark-stop"));
                    if (!marked) Thread.sleep(40);
                }
                check(marked, "replacement request must be active at interruption");
                if ("cache-ranges-surface-stop".equals(mode)) {
                    accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during output replacement");
                    await(session, "stop during rebind completes", state -> state.getPhase() == PlaybackPhase.IDLE);
                } else if ("cache-ranges-surface-release".equals(mode)) {
                    main(() -> { session.close(); return null; });
                    await(session, "release during rebind completes", state -> state.getPhase() == PlaybackPhase.RELEASED);
                } else {
                    PlaybackOptions localOptions = new PlaybackOptions(DecoderMode.HARDWARE_ONLY, VideoEffect.NONE, false, 0);
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"),
                            ParcelFileDescriptor.MODE_READ_ONLY)) {
                        accepted(main(() -> session.load(fd, null, false, localOptions)), "replace rebind with local source");
                    }
                    await(session, "local source prepared after rebind", state ->
                        state.getGeneration() != initial.getGeneration() && state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getSubtitleTracks().size() == 2);
                    accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "seek local source after rebind");
                    awaitFrame(session, 2_000_000_000L, 3_500_000_000L);
                }
                long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!"1".equals(networkControl(base, "rebind-cancelled")) && System.nanoTime() < cancelDeadline)
                    Thread.sleep(40);
                check("1".equals(networkControl(base, "rebind-cancelled")), "blocked replacement request must be cancelled");
                check(session.getSessionCacheStatus().getValue() == null, "stopped session retained cache status");
                check(session.getSessionCacheRanges().getValue() == null, "stopped or replaced session retained cache ranges");
                awaitCacheDescriptorsReleased(mode);
                System.out.println("CACHE_SURFACE_INTERRUPT result=PASS mode=" + mode);
                return;
            }
            if (noBootstrap) {
                long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!"1".equals(networkControl(base, "rebind-pending")) && System.nanoTime() < pendingDeadline)
                    Thread.sleep(40);
                check("1".equals(networkControl(base, "rebind-pending")), "network rebind must be blocked");
                Thread.sleep(1000);
                check(replacementFrames.get() == 0, "unavailable cached prefix must not pretend to restore output");
                networkControl(base, "test-unthrottled");
                networkControl(base, "unstall");
                long frameDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                while (replacementFrames.get() == 0 && System.nanoTime() < frameDeadline) Thread.sleep(40);
                check(replacementFrames.get() > 0, "network recovery must restore the replacement surface");
                awaitFrame(session, Math.max(0, surfaceTargetMs - 500) * 1_000_000L,
                    (surfaceTargetMs + 500) * 1_000_000L);
                await(session, "network recovery remains paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after network recovery");
                awaitFrame(session, 222_500_000_000L, 225_000_000_000L);
                System.out.println("CACHE_SURFACE_NO_BOOTSTRAP result=PASS");
                return;
            }
            if ("cache-ranges-surface-changed".equals(mode)) {
                long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                PlaybackSnapshot state;
                while ((state = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                    System.nanoTime() < failureDeadline) Thread.sleep(40);
                check(state.getPhase() == PlaybackPhase.FAILED && state.getFailure() != null &&
                    state.getFailure().getCode() == com.ai.playback.PlaybackErrorCode.SOURCE_CHANGED,
                    "changed source must stop before any cached bootstrap: " + state);
                check(replacementFrames.get() == 0, "changed source must not display cached content");
                long clearDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!candidateRanges(session).isEmpty() && System.nanoTime() < clearDeadline) Thread.sleep(20);
                check(candidateRanges(session).isEmpty(), "changed source must clear cached ranges");
                check(session.getSessionCacheRanges().getValue() == null, "changed source must mark cache ranges unavailable");
                Thread.sleep(1000);
                check(candidateRanges(session).isEmpty(), "changed source must not republish old ranges");
                System.out.println("CACHE_SURFACE_CHANGED result=PASS");
                return;
            }
            if (weakRebind) {
                if (!"cache-ranges-surface-weak".equals(mode)) {
                    Thread.sleep(1000);
                    check(replacementFrames.get() == 0, "blocked weak response must not present old cached content");
                    if ("cache-ranges-surface-weak-fast".equals(mode)) networkControl(base, "test-unthrottled");
                    networkControl(base, "unstall");
                }
                if ("cache-ranges-surface-weak".equals(mode)) {
                    check(replacementFrames.get() == 0, "weak response must not present old cached content");
                    // A fully blocked body has not failed yet. Release the
                    // controlled stall before waiting for cache rejection.
                    networkControl(base, "unstall");
                }
                await(session, "weak rebind response triggers cache fallback", state -> {
                    SessionCacheStatus status = session.getSessionCacheStatus().getValue();
                    return status != null && status.getGeneration() == initial.getGeneration() &&
                        status.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                        status.getReason() == SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN;
                });
                check(session.getSessionCacheRanges().getValue() == null, "cache fallback retained old ranges");
                if (System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY") != null ||
                    System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY_BEFORE") != null) {
                    long handle = main(() -> {
                        java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
                        field.setAccessible(true); return field.getLong(session);
                    });
                    if (System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY") != null)
                        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play during held surface recovery");
                    check(continueCacheRecovery(handle), "continue held surface recovery");
                    await(session, "explicit play survives surface recovery", state -> state.getPhase() == PlaybackPhase.PLAYING);
                    long resumed = awaitFrame(session, (surfaceTargetMs + 500) * 1_000_000L,
                        (surfaceTargetMs + 5000) * 1_000_000L);
                    System.out.println("CACHE_SURFACE_RECOVERY_PLAY result=PASS frame=" + resumed);
                    return;
                }
                long weakDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                while (replacementFrames.get() == 0 && System.nanoTime() < weakDeadline) Thread.sleep(40);
                check(replacementFrames.get() > 0, "network fallback must restore the replacement surface");
                awaitFrame(session, Math.max(0, surfaceTargetMs - 500) * 1_000_000L,
                    (surfaceTargetMs + 500) * 1_000_000L);
                await(session, "weak rebind remains paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                long pausedFrame = capturedFrame(session);
                long pausedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (System.nanoTime() < pausedDeadline) {
                    PlaybackSnapshot state = session.getState().getValue();
                    long currentFrame = capturedFrame(session);
                    check(state.getPhase() == PlaybackPhase.PAUSED && Math.abs(currentFrame - pausedFrame) <= 500_000_000L,
                        "weak rebind must stay paused before explicit PLAY: " + state +
                            " frame=" + pausedFrame + " -> " + currentFrame);
                    Thread.sleep(50);
                }
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after weak rebind fallback");
                try {
                    awaitFrame(session, 222_500_000_000L, 225_000_000_000L);
                } catch (AssertionError originalFailure) {
                    if (System.getenv("PLAYBACK_TEST_OBSERVE_SLOW_RESUME") != null) {
                        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(24);
                        long lastLog = 0;
                        while (System.nanoTime() < until) {
                            long frame = capturedFrame(session);
                            if (frame >= 222_500_000_000L && frame < 225_000_000_000L) {
                                System.out.println("SLOW_RESUME_OBSERVED frame_ns=" + frame + " state=" + session.getState().getValue());
                                break;
                            }
                            if (System.nanoTime() - lastLog >= TimeUnit.SECONDS.toNanos(2)) {
                                System.out.println("SLOW_RESUME_WAIT frame_ns=" + frame + " state=" + session.getState().getValue());
                                lastLog = System.nanoTime();
                            }
                            Thread.sleep(100);
                        }
                    }
                    throw originalFailure; // Do not turn an extended observation into a passing original test.
                }
                System.out.println("CACHE_SURFACE_WEAK result=PASS");
                return;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (replacementFrames.get() == 0 && System.nanoTime() < deadline) Thread.sleep(40);
            check(replacementFrames.get() > 0, "replacement surface must receive a new frame");
            android.util.Log.i("PlaybackCacheTest", "event=test_surface_replacement_frame");
            int beforeRestore = replacementFrames.get();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (replacementFrames.get() <= beforeRestore && System.nanoTime() < deadline) Thread.sleep(40);
            check(replacementFrames.get() > beforeRestore, "replacement surface must render the restored frame");
            awaitFrame(session, 221_700_000_000L, 222_200_000_000L);
            await(session, "replacement output paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
            if (onlineRebind) {
                networkControl(base, "stall");
                networkControl(base, "mark-b-offline-start");
            }
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after output replacement");
            if (System.getenv("PLAYBACK_TEST_CACHE_PREROLL_HOLD") != null ||
                    System.getenv("PLAYBACK_TEST_CACHE_AUDIO_HOLD") != null) {
                long held = capturedFrame(session);
                Thread.sleep(800);
                check(capturedFrame(session) == held && session.getState().getValue().getPhase() != PlaybackPhase.PLAYING,
                    "missing readiness evidence must keep the cached frame paused");
                if (System.getenv("PLAYBACK_TEST_CACHE_PREROLL_PAUSE") != null) {
                    accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause during pending preroll");
                    await(session, "paused during pending preroll", state -> state.getPhase() == PlaybackPhase.PAUSED);
                    Thread.sleep(2000);
                    check(capturedFrame(session) == held && session.getState().getValue().getPhase() == PlaybackPhase.PAUSED,
                        "completed preroll must not override the user's pause");
                    accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume after pending preroll");
                }
            }
            awaitFrame(session, 222_500_000_000L, 225_000_000_000L);
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause after output replacement");
            await(session, "replacement output paused again", state -> state.getPhase() == PlaybackPhase.PAUSED);
            networkControl(base, "mark-b-offline-end");
            System.out.println("CACHE_SURFACE_REPLACEMENT result=PASS");
        }
        if ("cache-ranges-short".equals(mode)) {
            // Let the index finish processing the already received bytes before
            // choosing a position with less than the startup runway available.
            Thread.sleep(500);
            long end = candidateEnd(candidateRanges(session), 220000);
            long target = end - 1000;
            check(target > 220000, "need a cached B tail with at least one second");
            networkControl(base, "mark-b-offline-start");
            accepted(main(() -> session.command(NativeSession.SEEK, target, 1, -1)), "seek near cached tail");
            awaitFrame(session, (target - 100) * 1_000_000L, (target + 100) * 1_000_000L);
            await(session, "low watermark at cache tail", state ->
                state.getPhase() == PlaybackPhase.PAUSED && state.getBufferedPercent() < 100);
            accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play with short cache runway");
            Thread.sleep(1500);
            PlaybackSnapshot waiting = session.getState().getValue();
            long heldFrame = capturedFrame(session);
            check(waiting.getPhase() == PlaybackPhase.BUFFERING && heldFrame < (target + 500) * 1_000_000L,
                "insufficient cached data must remain buffering: " + waiting + ", frame=" + heldFrame);
            networkControl(base, "mark-b-offline-end");
            networkControl(base, "unstall");
            awaitFrame(session, (target + 500) * 1_000_000L, (target + 5000) * 1_000_000L);
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause after cache refill");
            await(session, "refilled source paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
            networkControl(base, "stall");
            System.out.println("CACHE_SHORT_RUNWAY waited=1 resumed=1 target_ms=" + target);
        }
        if ("cache-ranges-av".equals(mode) || "cache-ranges-stress".equals(mode) || mode.startsWith("cache-ranges-scrub") ||
            "cache-ranges-speed-05".equals(mode) || "cache-ranges-speed-2".equals(mode) || "cache-av-baseline".equals(mode)) {
            if (checkRanges) awaitCandidates(session, 10000, 222000,
                !"cache-ranges-scrub-sync".equals(mode));
            networkControl(base, "mark-b-offline-start");
            if ("cache-ranges-scrub-sync".equals(mode))
                android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_offline_start");
            accepted(main(() -> session.command(NativeSession.VOLUME, 0, 0.15, -1)), "lower test volume");
            boolean speedTest = mode.startsWith("cache-ranges-speed-");
            boolean scrubTest = mode.startsWith("cache-ranges-scrub");
            boolean autoScrub = "cache-ranges-scrub-playing".equals(mode) || "cache-ranges-scrub-sync".equals(mode);
            final double playbackRate = "cache-ranges-speed-05".equals(mode) ? 0.5 : 2.0;
            if (speedTest) {
                accepted(main(() -> session.command(NativeSession.RATE, 0, playbackRate, -1)), "set cached playback rate");
                await(session, "cached playback rate acknowledged", state -> Math.abs(state.getSpeed() - playbackRate) < 0.01);
            }
            // Each blocked-read window stays below the configured 15-second
            // network timeout; two independent windows form the 20-run check.
            int rounds = ("cache-ranges-stress".equals(mode) || "cache-ranges-scrub-stress".equals(mode)) ? 10 : (speedTest || scrubTest) ? 3 : 1;
            if (autoScrub) {
                if ("cache-ranges-scrub-sync".equals(mode)) {
                    final boolean syncRangeConfirmed = checkRanges &&
                        candidateContains(candidateRanges(session), 220000);
                    await(session, "low watermark before sync playback", state ->
                        state.getPhase() == PlaybackPhase.PAUSED &&
                            (state.getBufferedPercent() < 100 || syncRangeConfirmed));
                }
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "start cached B before drag");
                awaitFrame(session, 220_500_000_000L, 222_000_000_000L);
            }
            for (int i = 0; i < rounds; i++) {
                if ("cache-ranges-scrub-sync".equals(mode))
                    android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_seek round=" + (i + 1));
                if (scrubTest) {
                    accepted(main(session::beginScrub), "begin cached drag");
                    accepted(main(() -> session.updateScrub(222000, true)), "finish cached drag");
                    await(session, "cached drag completed", state -> state.getScrub() != null &&
                        state.getScrub().getStatus() == com.ai.playback.ScrubStatus.COMPLETE);
                } else {
                    accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "seek within cached B");
                }
                if (autoScrub) {
                    Long actual = session.getState().getValue().getScrub().getFramePositionNs();
                    check(actual != null && actual >= 221_900_000_000L && actual < 222_100_000_000L,
                        "playing scrub must complete on the target frame: " + actual);
                } else awaitFrame(session, 221_900_000_000L, 222_100_000_000L);
                if (!autoScrub) {
                    // A cached seek can leave downloadbuffer at 100% even
                    // though the source is offline: this percentage describes
                    // the queue watermark, not the whole file. The candidate
                    // range is the stronger evidence in that case.
                    final boolean targetRangeConfirmed = checkRanges &&
                        candidateContains(candidateRanges(session), 222000);
                    await(session, "cached playback readiness", state ->
                        state.getPhase() == PlaybackPhase.PAUSED &&
                            (state.getBufferedPercent() < 100 || targetRangeConfirmed));
                    accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play cached B");
                }
                try { awaitFrame(session, speedTest && playbackRate == 2.0 ? 223_400_000_000L : 222_500_000_000L,
                    225_000_000_000L); }
                catch (Exception | AssertionError failure) {
                    System.out.println("CACHE_PLAY_STALLED_STATE round=" + (i + 1) + " " + session.getState().getValue());
                    throw failure;
                }
                System.out.println("CACHE_OFFLINE_PLAY_ROUND " + (i + 1) + " result=PASS");
                if (i + 1 < rounds && !autoScrub) {
                    accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause cached B before next round");
                    await(session, "cached B paused for next round", state -> state.getPhase() == PlaybackPhase.PAUSED);
                }
            }
            if (!speedTest) {
                long syncStart = "cache-ranges-scrub-sync".equals(mode) ? capturedFrame(session) : -1;
                PlaybackRecording recording = startRecording(session, "cache-ranges-output.mp4");
                Thread.sleep("cache-ranges-scrub-sync".equals(mode) ? 3500 : 1800);
                RecordingResult recorded = finishRecording(recording);
                if (syncStart >= 0) {
                    long syncEnd = capturedFrame(session);
                    PlaybackSnapshot syncState = session.getState().getValue();
                    check(syncState.getPhase() == PlaybackPhase.PLAYING &&
                        syncEnd - syncStart >= 3_000_000_000L,
                        "sync recording must continue in cached media: " + syncStart + " -> " + syncEnd +
                            " state=" + syncState);
                }
                // This fixture is 10 fps; 1.8 seconds cannot produce 30 frames.
                check(recorded.getDurationMs() >= 1200 && recorded.getVideoFrames() >= 12,
                    "cached B must output at least 1.2 seconds of 10 fps video: " + recorded);
            }
            accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause after cached B");
            await(session, "cached B paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
            if (speedTest) {
                accepted(main(() -> session.command(NativeSession.RATE, 0, 1, -1)), "restore playback rate");
                await(session, "normal playback rate acknowledged", state -> Math.abs(state.getSpeed() - 1) < 0.01);
            }
            networkControl(base, "mark-b-offline-end");
            if ("cache-ranges-scrub-sync".equals(mode))
                android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_offline_end");
        }
        networkControl(base, "mark-return");
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "return to A");
        long again = awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        if ("cache-ranges-source".equals(mode)) awaitCurrentBufferedRange(session, 10000, 220000);
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED &&
            session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "cached return must preserve pause and cache attachment");
        networkControl(base, "mark-reopen");
        networkControl(base, "unstall");
        if (checkRanges) {
            if (!"cache-ranges-source".equals(mode)) {
                accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop cached source");
                check(candidateRanges(session).isEmpty(), "stop must clear candidate ranges immediately");
                await(session, "cache source stopped", state -> state.getPhase() == PlaybackPhase.IDLE);
            }
            PlaybackOptions options = new PlaybackOptions(DecoderMode.HARDWARE_ONLY, VideoEffect.NONE, false, 0);
            accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "load uncached source");
            check(candidateRanges(session).isEmpty(), "replacement source starts without old ranges");
            await(session, "replacement prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
            awaitCacheDescriptorsReleased("source replacement");
            Thread.sleep(1500);
            check(candidateRanges(session).isEmpty(), "old candidates must not return after source change");
        }
        System.out.println("CACHE_REUSE_FRAMES first_ns=" + first + " a_ns=" + a + " b_ns=" + b + " returned_ns=" + again);
    }

    // Record across the same playing seek twice: first with a network miss,
    // then with the target prefetched and the HTTP body deliberately stalled.
    private static void verifySeekAudioComparison(NativeSession session, String base) throws Exception {
        await(session, "comparison source prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "comparison requires attached cache");
        awaitFrame(session, 0, 500_000_000L);
        Thread.sleep(9000);
        awaitCandidates(session, 10000, -1);
        networkControl(base, "stall");
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek to cached A");
        awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        accepted(main(() -> session.command(NativeSession.VOLUME, 0, 0.15, -1)), "lower test volume");
        networkControl(base, "fast");
        networkControl(base, "unstall");
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play A for network comparison");
        awaitFrame(session, 10_400_000_000L, 12_000_000_000L);
        PlaybackRecording online = startRecording(session, "seek-audio-online.mp4");
        Thread.sleep(1000);
        long onlineMark = online.getState().getValue().getDurationMs();
        networkControl(base, "mark-audio-online");
        seekAudioRecording = online;
        seekAudioMarker = "online";
        seekAudioWasWhite = false;
        seekAudioWhiteLabel = "online";
        System.out.println("SEEK_AUDIO_COMMAND label=online monotonic_ns=" + System.nanoTime() + " recording_ms=" + onlineMark);
        accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "network seek to B");
        long onlineFrame = awaitFrame(session, 222_500_000_000L, 223_000_000_000L);
        long onlineTarget = online.getState().getValue().getDurationMs();
        Thread.sleep(3000);
        check(finishRecording(online).getDurationMs() > onlineMark + 2000, "online recording too short");
        seekAudioWhiteLabel = null;
        accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause B for prefetch");
        await(session, "B paused for comparison", state -> state.getPhase() == PlaybackPhase.PAUSED);
        Thread.sleep(5000);
        awaitCandidates(session, 10000, 222000, false);
        networkControl(base, "stall");
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "return to cached A");
        awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play A for cached comparison");
        awaitFrame(session, 10_400_000_000L, 12_000_000_000L);
        PlaybackRecording cached = startRecording(session, "seek-audio-cached.mp4");
        Thread.sleep(1000);
        long cachedMark = cached.getState().getValue().getDurationMs();
        networkControl(base, "mark-audio-offline-start");
        android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_offline_start");
        android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_seek round=1");
        seekAudioRecording = cached;
        seekAudioMarker = "cached";
        seekAudioWasWhite = false;
        seekAudioWhiteLabel = "cached";
        System.out.println("SEEK_AUDIO_COMMAND label=cached monotonic_ns=" + System.nanoTime() + " recording_ms=" + cachedMark);
        accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "cached seek to B");
        long cachedFrame = awaitFrame(session, 222_500_000_000L, 223_000_000_000L);
        long cachedTarget = cached.getState().getValue().getDurationMs();
        if (System.getenv("PLAYBACK_TEST_REQUIRE_LOW_WATER") != null) {
            PlaybackSnapshot low = await(session, "cached low-water playback", state ->
                state.getPhase() == PlaybackPhase.PLAYING && state.getBufferedPercent() < 100);
            long lowFrame = capturedFrame(session);
            check(lowFrame >= 222_500_000_000L && lowFrame < 225_000_000_000L,
                "low-water frame must belong to the target seek: " + lowFrame);
            android.util.Log.i("PlaybackCacheTest", "event=test_cached_low_water percent=" + low.getBufferedPercent() +
                " frame_ns=" + lowFrame);
        }
        Thread.sleep(3000);
        check(finishRecording(cached).getDurationMs() > cachedMark + 2000, "cached recording too short");
        seekAudioMarker = null;
        seekAudioWhiteLabel = null;
        seekAudioRecording = null;
        networkControl(base, "mark-audio-offline-end");
        android.util.Log.i("PlaybackCacheTest", "event=test_cached_sync_offline_end");
        System.out.println("SEEK_AUDIO_MARKS online_ms=" + onlineMark + " online_target_ms=" + onlineTarget +
            " cached_ms=" + cachedMark + " cached_target_ms=" + cachedTarget +
            " online_frame_ns=" + onlineFrame + " cached_frame_ns=" + cachedFrame);
    }

    private static void verifySeekAudioWithoutCache(NativeSession session, String base) throws Exception {
        await(session, "ordinary network source prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
        check(session.getSessionCacheStatus().getValue() == null, "ordinary network comparison must not have session cache");
        networkControl(base, "fast");
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "ordinary network seek to A");
        awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        accepted(main(() -> session.command(NativeSession.VOLUME, 0, 0.15, -1)), "lower ordinary test volume");
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play ordinary network A");
        awaitFrame(session, 10_400_000_000L, 12_000_000_000L);
        PlaybackRecording recording = startRecording(session, "seek-audio-ordinary.mp4");
        Thread.sleep(1000);
        long mark = recording.getState().getValue().getDurationMs();
        networkControl(base, "mark-audio-online");
        seekAudioRecording = recording;
        seekAudioMarker = "ordinary";
        seekAudioWasWhite = false;
        seekAudioWhiteLabel = "ordinary";
        System.out.println("SEEK_AUDIO_COMMAND label=ordinary monotonic_ns=" + System.nanoTime() + " recording_ms=" + mark);
        accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "ordinary network seek to B");
        long frame = awaitFrame(session, 222_500_000_000L, 223_000_000_000L);
        long target = recording.getState().getValue().getDurationMs();
        Thread.sleep(3000);
        check(finishRecording(recording).getDurationMs() > mark + 2000, "ordinary recording too short");
        seekAudioMarker = null;
        seekAudioWhiteLabel = null;
        seekAudioRecording = null;
        networkControl(base, "mark-audio-offline-end");
        System.out.println("SEEK_AUDIO_BASELINE mark_ms=" + mark + " target_ms=" + target + " frame_ns=" + frame);
    }

    private static void verifyTightAudioCache(NativeSession session, String base) throws Exception {
        await(session, "tight cache source prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "tight test requires attached cache");
        awaitFrame(session, 0, 500_000_000L);
        Thread.sleep(9000);
        awaitCandidates(session, 10000, -1);
        networkControl(base, "fast");
        accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "prefetch tight B");
        awaitFrame(session, 221_900_000_000L, 222_100_000_000L);
        Thread.sleep(7000);
        awaitCandidates(session, 10000, 222000, false);
        networkControl(base, "stall");
        Thread.sleep(500);
        long offset = Long.parseLong(System.getenv("PLAYBACK_TEST_OMIT_OFFSET"));
        int length = Integer.parseInt(System.getenv("PLAYBACK_TEST_OMIT_LENGTH"));
        int priorLength = Integer.parseInt(System.getenv("PLAYBACK_TEST_PRIOR_LENGTH"));
        long handle = main(() -> {
            java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
            field.setAccessible(true); return field.getLong(session);
        });
        check(omitCacheBytes(handle, offset, length), "enqueue controlled cache gap");
        Thread.sleep(1000);
        boolean expectRejected = System.getenv("PLAYBACK_TEST_EXPECT_GAP_REJECTED") != null;
        if (expectRejected) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            boolean rejected = false;
            while (System.nanoTime() < deadline) {
                java.util.List<?> ranges = candidateRanges(session);
                if (candidateContains(ranges, 10000) && !candidateContains(ranges, 222000)) {
                    rejected = true;
                    break;
                }
                Thread.sleep(100);
            }
            check(rejected, "missing second AAC lead-in must withdraw B while A remains available");
        } else awaitCandidates(session, 10000, 222000, false);
        System.out.println("TIGHT_CACHE_CANDIDATE target=222000 present=" + (expectRejected ? 0 : 1) +
            " offset=" + offset + " length=" + length);
        accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "return to cached A");
        awaitFrame(session, 9_900_000_000L, 10_100_000_000L);
        check(checkCacheGap(handle, offset, length, priorLength), "enqueue cache gap verification");
        Thread.sleep(500);
        networkControl(base, "mark-audio-offline-start");
        android.util.Log.i("PlaybackCacheTest", "event=test_tight_offline_start");
        accepted(main(() -> session.command(NativeSession.SEEK, 222000, 1, -1)), "seek B with deliberate gap");
        accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play B with deliberate gap");
        Thread.sleep(4000);
        PlaybackSnapshot during = session.getState().getValue();
        long frame = -1;
        try { frame = capturedFrame(session); }
        catch (Exception unavailable) { System.out.println("TIGHT_CACHE_CAPTURE_UNAVAILABLE " + unavailable.getClass().getSimpleName()); }
        System.out.println("TIGHT_CACHE_OFFLINE phase=" + during.getPhase() + " buffering=" + during.getBufferedPercent() +
            " frame_ns=" + frame);
        networkControl(base, "mark-audio-offline-end");
        android.util.Log.i("PlaybackCacheTest", "event=test_tight_offline_end");
        networkControl(base, "unstall");
        awaitFrame(session, 222_100_000_000L, 230_000_000_000L);
        System.out.println("TIGHT_CACHE_NETWORK_RECOVERED=1");
    }

    private static void assertCacheStorageBound(long capacity) throws Exception {
        File[] descriptors = new File("/proc/self/fd").listFiles();
        check(descriptors != null, "cache descriptors must be observable");
        int matches = 0;
        for (File fd : descriptors) {
            try {
                String target = android.system.Os.readlink(fd.getAbsolutePath());
                if (!target.contains("/.playback-session-")) continue;
                android.system.StructStat stat = android.system.Os.stat(fd.getAbsolutePath());
                long allocated = stat.st_blocks * 512;
                check(stat.st_size <= capacity && allocated <= capacity,
                    "cache exceeds requested disk budget size=" + stat.st_size + " allocated=" + allocated);
                System.out.println("CACHE_STORAGE size=" + stat.st_size + " allocated=" + allocated);
                matches++;
            } catch (android.system.ErrnoException race) {
                // Other threads can close an unrelated descriptor during enumeration.
            }
        }
        check(matches == 1, "exactly one active session cache is expected: " + matches);
    }

    private static void verifyCacheCapacity(NativeSession session, String base, boolean checkRanges) throws Exception {
        await(session, "bounded cache prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
        check(session.getSessionCacheStatus().getValue().getPhase() == SessionCacheStatus.Phase.ATTACHED,
            "bounded cache must be attached");
        long[] positions = {20000, 220000, 400000, 20000};
        String sourceA = System.getenv("PLAYBACK_TEST_CAPACITY_A_MS");
        String sourceC = System.getenv("PLAYBACK_TEST_CAPACITY_C_MS");
        long firstFrameMs = sourceA == null ? positions[0] : Long.parseLong(sourceA);
        long thirdFrameMs = sourceC == null ? positions[2] : Long.parseLong(sourceC);
        for (int i = 0; i < positions.length; i++) {
            long position = positions[i];
            if (i == positions.length - 1) networkControl(base, "mark-return");
            accepted(main(() -> session.command(NativeSession.SEEK, position, 1, -1)), "seek through bounded cache");
            awaitFrame(session, (position - 100) * 1_000_000L, (position + 100) * 1_000_000L);
            long frameMs = i == 2 ? thirdFrameMs : firstFrameMs;
            Thread.sleep(2500);
            boolean stallSnapshot = checkRanges && System.getenv("PLAYBACK_TEST_CAPACITY_STALL_SNAPSHOT") != null &&
                (i == 0 || i == 2 || i == positions.length - 1);
            if (stallSnapshot) networkControl(base, "stall");
            assertCacheStorageBound(4L * 1024 * 1024);
            if (checkRanges && (i == 0 || i == positions.length - 1)) awaitCandidates(session, frameMs, -1);
            if (checkRanges && i == 2) {
                awaitCandidates(session, frameMs, -1);
                check(!candidateContains(candidateRanges(session), firstFrameMs),
                    "evicted A must not remain advertised");
            }
            if (stallSnapshot) networkControl(base, "unstall");
        }
        networkControl(base, "mark-reopen");
        // The A revisit made its blocks recent. Fill two distant locations so
        // the subsequent post-EOF seek must actually refetch A rather than
        // merely request later prefetch bytes while A is still cached.
        for (long position : new long[]{320000, 470000}) {
            accepted(main(() -> session.command(NativeSession.SEEK, position, 1, -1)), "evict revisited A");
            awaitFrame(session, (position - 100) * 1_000_000L, (position + 100) * 1_000_000L);
            Thread.sleep(2500);
            assertCacheStorageBound(4L * 1024 * 1024);
        }
        accepted(main(() -> session.command(NativeSession.SEEK, 598000, 1, -1)), "seek near end");
        awaitFrame(session, 597_900_000_000L, 598_100_000_000L);
        Thread.sleep(1200);
        networkControl(base, "mark-eof");
        Thread.sleep(3000);
        networkControl(base, "mark-eof-done");
        assertCacheStorageBound(4L * 1024 * 1024);
        check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED,
            "cache fill near the end must preserve pause");
        accepted(main(() -> session.command(NativeSession.SEEK, 20000, 1, -1)), "explicit seek after end");
        awaitFrame(session, 19_900_000_000L, 20_100_000_000L);
    }

    private static void verifyCandidateFallback(NativeSession session, String base) throws Exception {
        PlaybackSnapshot initial = await(session, "candidate source ready", state -> state.getPhase() == PlaybackPhase.PAUSED);
        awaitFrame(session, 0, 500_000_000L);
        Thread.sleep(9000);
        awaitCandidates(session, 10000, -1);
        networkControl(base, "mark-return");
        accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek to weak response");
        await(session, "cache falls back", state -> {
            SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
            return cache != null && cache.getGeneration() == initial.getGeneration() &&
                cache.getPhase() == SessionCacheStatus.Phase.FALLBACK;
        });
        check(candidateRanges(session).isEmpty(), "fallback must clear candidates");
        awaitFrame(session, 219_900_000_000L, 220_100_000_000L);
        Thread.sleep(1500);
        check(candidateRanges(session).isEmpty(), "fallback must not republish old candidates");
        networkControl(base, "mark-reopen");
    }

    private static void verifyNetwork(NativeSession session, String base, String mode) throws Exception {
        HandlerThread images = new HandlerThread("kotlin-network-subtitle-images");
        images.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        ImageReader replacement = mode.startsWith("cache-ranges-surface") ?
            ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4) : null;
        java.util.concurrent.atomic.AtomicInteger replacementFrames = new java.util.concurrent.atomic.AtomicInteger();
        if (replacement != null) replacement.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireLatestImage()) { if (image != null) replacementFrames.incrementAndGet(); }
        }, new Handler(images.getLooper()));
        output.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireLatestImage()) {
                if (image != null) { traceMarkedFrame(image, session); traceSeekWhite(image); }
            }
        }, new Handler(images.getLooper()));
        try {
            accepted(main(() -> session.surface(output.getSurface())), "network surface");
            PlaybackOptions options = new PlaybackOptions(DecoderMode.HARDWARE_ONLY, VideoEffect.NONE, false, 0);
            String cacheDirectory = System.getenv("PLAYBACK_TEST_FORMAL_CACHE_DIR");
            String requestedCacheDirectory = cacheDirectory != null && "cache-unavailable".equals(mode) &&
                System.getenv("PLAYBACK_TEST_USE_EXISTING_CACHE_DIR") == null
                ? cacheDirectory + "/missing-subdirectory" : cacheDirectory;
            // The changed-origin server only returns a new identity on a distant
            // range request. A full-file cache would never issue that request.
            long capacityMiB = ("cache-capacity".equals(mode) || "cache-ranges-evict".equals(mode)) ? 4 : ("cache-reuse".equals(mode) || "cache-av-baseline".equals(mode) || "cached-ignored-video-range".equals(mode) || mode.startsWith("cache-ranges")) ? 16 : "recording-cache".equals(mode) ? 8 :
                ("changed".equals(mode) || mode.startsWith("external-cache-") || mode.startsWith("audio-cache-") ? 2 : 512);
            String capacityControl = System.getenv("PLAYBACK_TEST_EXTERNAL_CAPACITY_MIB");
            if (capacityControl != null && "external-cache-playing".equals(mode)) {
                capacityMiB = Long.parseLong(capacityControl);
                check(capacityMiB >= 2 && capacityMiB <= 512, "diagnostic capacity must be bounded");
                System.out.println("EXTERNAL_CACHE_DIAGNOSTIC_CAPACITY_MIB=" + capacityMiB);
            }
            long capacityBytes = capacityMiB * 1024 * 1024;
            boolean missingSource = ("cache-unavailable".equals(mode) || "cached-source-404".equals(mode)) &&
                System.getenv("PLAYBACK_TEST_CACHE_SOURCE_404") != null;
            String mediaUrl = base + (missingSource ? "/missing.mp4" : "/scrub.mp4");
            accepted(main(() -> cacheDirectory == null
                ? session.load(null, mediaUrl, false, options)
                : session.loadWithSessionCache(mediaUrl, options, requestedCacheDirectory, capacityBytes)),
                "network load");
            if ("plain-ignored-video-range".equals(mode) || "cached-ignored-video-range".equals(mode)) {
                await(session, "ordinary source prepared", state -> state.getPhase() == PlaybackPhase.PAUSED);
                awaitFrame(session, 0, 500_000_000L);
                if ("cached-ignored-video-range".equals(mode)) {
                    Thread.sleep(9000);
                    awaitCandidates(session, 10000, -1);
                    check(sessionCacheDescriptors() > 0, "attached cache descriptor was not observed before failure");
                }
                networkControl(base, "mark-return");
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek on ordinary source");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                PlaybackSnapshot failed;
                while ((failed = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                    System.nanoTime() < deadline) Thread.sleep(20);
                check(failed.getPhase() == PlaybackPhase.FAILED && failed.getFailure() != null &&
                    failed.getFailure().getCode() == PlaybackErrorCode.SOURCE_SEEK_UNSUPPORTED &&
                    "http_range_not_supported".equals(failed.getFailure().getDiagnostic()),
                    "source ignoring Range must report the dedicated seek failure: " + failed);
                Thread.sleep(1000);
                check(candidateRanges(session).isEmpty(), "source failure must clear cached ranges");
                if ("cached-ignored-video-range".equals(mode)) awaitCacheDescriptorsReleased("source failure");
                networkControl(base, "mark-reopen");
                final long failedGeneration = failed.getGeneration();
                accepted(main(() -> cacheDirectory == null
                    ? session.load(null, mediaUrl, false, options)
                    : session.loadWithSessionCache(mediaUrl, options, requestedCacheDirectory, capacityBytes)),
                    "explicit retry of the same source");
                await(session, "manual retry prepared", state -> state.getGeneration() > failedGeneration &&
                    state.getPhase() == PlaybackPhase.PAUSED && state.getFailure() == null);
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek after manual retry");
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                PlaybackSnapshot failedAgain;
                while ((failedAgain = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                    System.nanoTime() < deadline) Thread.sleep(20);
                check(failedAgain.getPhase() == PlaybackPhase.FAILED && failedAgain.getFailure() != null &&
                    failedAgain.getFailure().getCode() == PlaybackErrorCode.SOURCE_SEEK_UNSUPPORTED,
                    "manual retry must still report an unsupported source: " + failedAgain);
                Thread.sleep(1000);
                check(candidateRanges(session).isEmpty(), "second failure must clear cached ranges");
                if ("cached-ignored-video-range".equals(mode)) awaitCacheDescriptorsReleased("repeated source failure");
                networkControl(base, "mark-retry-again");
                networkControl(base, "restore-video-range");
                final long retryGeneration = failedAgain.getGeneration();
                accepted(main(() -> cacheDirectory == null
                    ? session.load(null, mediaUrl, false, options)
                    : session.loadWithSessionCache(mediaUrl, options, requestedCacheDirectory, capacityBytes)),
                    "explicit retry after server recovery");
                await(session, "retry after server recovery prepared", state -> state.getGeneration() > retryGeneration &&
                    state.getPhase() == PlaybackPhase.PAUSED && state.getFailure() == null);
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek after server recovery");
                awaitFrame(session, 219_900_000_000L, 220_100_000_000L);
                System.out.println("PLAIN_IGNORED_RANGE result=PASS");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("network-seek-audio".equals(mode)) {
                verifySeekAudioWithoutCache(session, base);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("cache-ranges-tight-audio".equals(mode)) {
                verifyTightAudioCache(session, base);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("pause-buffering".equals(mode) || "pause-settled-buffering".equals(mode)) {
                boolean settled = "pause-settled-buffering".equals(mode);
                await(session, "network ready", state -> state.getPhase() == PlaybackPhase.PAUSED);
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "start network playback");
                awaitFrame(session, 400_000_000L, 6_000_000_000L);
                networkControl(base, "stall");
                try {
                    if (!settled)
                        accepted(main(() -> session.command(NativeSession.SEEK, 400000, 1, -1)), "seek while stalled");
                    await(session, "waiting for network", state -> state.getPhase() == PlaybackPhase.BUFFERING);
                    Thread.sleep(500);
                    accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause while buffering");
                    if (settled) await(session, "paused at settled buffer", state -> state.getPhase() == PlaybackPhase.PAUSED);
                } finally {
                    networkControl(base, "unstall");
                }
                if (!settled) awaitFrame(session, 399_900_000_000L, 400_100_000_000L);
                try { await(session, "paused after pending seek", state -> state.getPhase() == PlaybackPhase.PAUSED); }
                catch (AssertionError failure) {
                    System.out.println("NETWORK_PAUSE_SETTLE_RANGES " + candidateRanges(session));
                    throw failure;
                }
                long paused = capturedFrame(session);
                Thread.sleep(800);
                check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED && capturedFrame(session) == paused,
                    "network recovery must preserve the pause intent");
                System.out.println("NETWORK_PAUSE_BUFFERING result=PASS");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume network playback");
                if (settled) awaitFrame(session, paused + 400_000_000L, paused + 5_000_000_000L);
                else {
                    try { awaitFrame(session, 400_400_000_000L, 405_000_000_000L); }
                    catch (AssertionError failure) {
                        System.out.println("NETWORK_PAUSE_BUFFERING_RANGES " + candidateRanges(session));
                        throw failure;
                    }
                }
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if (mode.startsWith("external-cache-")) {
                verifyExternalCache(session, base, mode, options);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if (mode.startsWith("audio-cache-")) {
                verifyAudioCache(session, base, mode, options);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("recording-cache".equals(mode)) {
                verifyRecordingCache(session, base);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("cache-reuse".equals(mode) || "cache-ranges".equals(mode) || "cache-ranges-source".equals(mode) || "cache-ranges-av".equals(mode) || "cache-ranges-stress".equals(mode) || "cache-ranges-seek-audio".equals(mode) || mode.startsWith("cache-ranges-surface") || mode.startsWith("cache-ranges-scrub") || "cache-ranges-short".equals(mode) || mode.startsWith("cache-ranges-speed-") || "cache-av-baseline".equals(mode)) {
                verifyCacheReuse(session, base, mode, replacement, replacementFrames);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("cache-capacity".equals(mode) || "cache-ranges-evict".equals(mode)) {
                verifyCacheCapacity(session, base, "cache-ranges-evict".equals(mode));
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("cache-ranges-fallback".equals(mode)) {
                verifyCandidateFallback(session, base);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("cache-unavailable".equals(mode) || "cached-source-404".equals(mode)) {
                if (missingSource) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    PlaybackSnapshot failed;
                    while ((failed = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                        System.nanoTime() < deadline) Thread.sleep(20);
                    check(failed.getFailure() != null && failed.getFailure().getCode() == PlaybackErrorCode.SOURCE_IO,
                        "unavailable source must retain its network error: " + failed);
                    Thread.sleep(1000);
                    check(candidateRanges(session).isEmpty(), "source error must clear cached ranges");
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode + "-source-404");
                    return;
                }
                await(session, "ordinary network prepared without cache", state -> state.getPhase() == PlaybackPhase.PAUSED);
                SessionCacheStatus fallback = session.getSessionCacheStatus().getValue();
                check(fallback != null && fallback.getPhase() == SessionCacheStatus.Phase.FALLBACK &&
                    fallback.getReason() == SessionCacheStatus.FallbackReason.STORAGE_UNAVAILABLE,
                    "unavailable cache must report its fallback: " + fallback);
                check(candidateRanges(session).isEmpty(), "unavailable cache cannot expose cached ranges");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play without cache storage");
                awaitFrame(session, 400_000_000L, 6_000_000_000L);
                accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek without cache storage");
                awaitFrame(session, 9_900_000_000L, 12_000_000_000L);
                check(session.getSessionCacheStatus().getValue().getReason() == SessionCacheStatus.FallbackReason.STORAGE_UNAVAILABLE,
                    "playback and seek must retain the fallback reason");
                accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop after unavailable cache");
                await(session, "stopped after unavailable cache", state -> state.getPhase() == PlaybackPhase.IDLE);
                check(session.getSessionCacheStatus().getValue() == null, "stop must clear cache fallback status");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=cache-unavailable");
                return;
            }
            if ("audio-error".equals(mode)) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                PlaybackSnapshot failed;
                while ((failed = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                    System.nanoTime() < deadline) Thread.sleep(20);
                check(failed.getPhase() == PlaybackPhase.FAILED && failed.getFailure() != null,
                    "injected audio decoder failure must be reported: " + failed);
                check(failed.getFailure().getCode() == PlaybackErrorCode.DECODE_FAILED,
                    "audio decoder failure must retain its decode category: " + failed);
                accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "reload after audio failure");
                await(session, "network reload after audio failure", state ->
                    state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2);
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play after audio failure");
                await(session, "network advances after audio failure", state ->
                    state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= 500);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=audio-error");
                return;
            }
            if ("fallback-pending-audio".equals(mode)) {
                PlaybackSnapshot preparedAudio = await(session, "network prepared with two audio tracks", state ->
                    state.getPhase() == PlaybackPhase.PAUSED && state.getAudioTracks().size() == 2);
                check(session.getSessionCacheStatus().getValue() != null &&
                    session.getSessionCacheStatus().getValue().getPhase() == com.ai.playback.SessionCacheStatus.Phase.ATTACHED,
                    "session cache must be attached");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play before audio selection");
                await(session, "playing before audio selection", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPositionMs() >= 1000);
                com.ai.playback.AudioTrack secondAudio = preparedAudio.getAudioTracks().get(1);
                accepted(main(() -> session.selectAudio(secondAudio)), "select second audio before cache failure");
                await(session, "second audio selection held", state -> state.getPendingAudioTrack() != null);
                long handle = main(() -> {
                    java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
                    field.setAccessible(true); return field.getLong(session);
                });
                check(injectCacheFailure(handle), "cache failure during pending audio selection");
                await(session, "pending audio restored after fallback", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPendingAudioTrack() == null && Integer.valueOf(1).equals(state.getSelectedAudioTrackIndex()) &&
                    state.getPositionMs() >= 1200);
                com.ai.playback.SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                check(cache != null && cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                    cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.STORAGE_IO,
                    "pending audio fallback must report cache failure: " + cache);
                check(capturedFrame(session) >= 0, "video output must continue after audio fallback");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-pending-audio");
                return;
            }
            PlaybackSnapshot prepared = await(session, "network prepared with subtitles", state ->
                state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2);
            if (cacheDirectory != null) {
                com.ai.playback.SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                check(cache != null && cache.getGeneration() == prepared.getGeneration() &&
                    ("cache-weak-origin".equals(mode)
                        ? cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                          cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.UNCACHEABLE_ORIGIN
                        : cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.ATTACHED),
                    "session cache must report its current state: " + cache);
            }
            if ("whole-release-no-text".equals(mode)) {
                for (long target : new long[]{10000, 6000, 598000}) {
                    accepted(main(() -> session.command(NativeSession.SEEK, target, 1, -1)), "no-text seek " + target);
                    await(session, "no-text target " + target, state -> Math.abs(state.getPositionMs() - target) < 200);
                }
                accepted(main(() -> session.command(NativeSession.LOOP, 0, 1, -1)), "no-text whole loop");
                await(session, "no-text loop enabled", state -> state.getLoop() != null && state.getLoop().getWholeVideo());
                Thread.sleep(200);
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if (mode.startsWith("whole-release-baseline") || "whole-release-first-track".equals(mode)) {
                accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "baseline initial seek");
                await(session, "baseline initial frame", state -> Math.abs(state.getPositionMs() - 10000) < 200);
                int selectedIndex = "whole-release-first-track".equals(mode) ? 0 : 1;
                SubtitleTrack selected = prepared.getSubtitleTracks().get(selectedIndex);
                accepted(main(() -> session.selectSubtitle(selected)), "baseline select subtitle track");
                if (mode.endsWith("-playing"))
                    accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play to allow baseline track selection");
                await(session, "baseline selected subtitle track", state ->
                    Integer.valueOf(selectedIndex).equals(state.getSelectedSubtitleTrackIndex()) && state.getPendingSubtitleTrack() == null);
                if (mode.endsWith("-playing")) {
                    accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause after baseline track selection");
                    await(session, "baseline playback paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                }
                accepted(main(() -> session.command(NativeSession.SEEK, 6000, 1, -1)), "baseline gap seek");
                await(session, "baseline gap frame", state -> Math.abs(state.getPositionMs() - 6000) < 200);
                accepted(main(() -> session.command(NativeSession.SEEK, 598000, 1, -1)), "baseline seek near end");
                await(session, "baseline end frame", state -> Math.abs(state.getPositionMs() - 598000) < 200);
                accepted(main(() -> session.command(NativeSession.LOOP, 0, 1, -1)), "baseline whole loop");
                await(session, "baseline loop enabled", state -> state.getLoop() != null && state.getLoop().getWholeVideo());
                Thread.sleep(200); // Comparable readiness window; old SDK cannot restore this distant current cue.
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "initial network seek");
            await(session, "initial target", state -> Math.abs(state.getPositionMs() - 10000) < 200);
            SubtitleTrack second = prepared.getSubtitleTracks().get(1);
            accepted(main(() -> session.selectSubtitle(second)), "network second track");
            if ("cache-weak-origin".equals(mode)) {
                await(session, "weak source second track selected", state ->
                    Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && state.getPendingSubtitleTrack() == null);
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "weak source distant seek");
                await(session, "weak source target", state -> Math.abs(state.getPositionMs() - 220000) < 200 &&
                    Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()));
                long frame = capturedFrame(session);
                check(frame >= 219_900_000_000L && frame < 220_300_000_000L,
                    "weak-source fallback must show target frame: " + frame);
                if (cue(session.getState().getValue()).isEmpty()) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    while (currentNotice(session) == null && System.nanoTime() < deadline) Thread.sleep(20);
                    check(currentNotice(session) != null, "unconfirmed weak-source subtitle must be reported");
                } else check("Second long".equals(cue(session.getState().getValue())), "wrong weak-source subtitle");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume weak-source playback");
                long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!"Second next".equals(cue(session.getState().getValue())) && System.nanoTime() < nextDeadline) {
                    check(!"First next".equals(cue(session.getState().getValue())), "wrong track after weak-source fallback");
                    Thread.sleep(40);
                }
                check("Second next".equals(cue(session.getState().getValue())), "later subtitle must appear on weak source");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=cache-weak-origin");
                return;
            }
            await(session, "network second selected", state -> Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                state.getPendingSubtitleTrack() == null && "Second long".equals(cue(state)));
            if (mode.startsWith("fallback-pending-subtitle")) {
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play before pending selection");
                await(session, "playing before pending selection", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPositionMs() >= 11000 && "Second long".equals(cue(state)));
                SubtitleTrack first = prepared.getSubtitleTracks().get(0);
                accepted(main(() -> session.selectSubtitle(first)), "select first track before cache failure");
                await(session, "first selection held", state -> state.getPendingSubtitleTrack() != null);
                networkControl(base, "mark-return");
                long handle = main(() -> {
                    java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
                    field.setAccessible(true); return field.getLong(session);
                });
                check(injectCacheFailure(handle), "cache failure during pending subtitle selection");
                if ("fallback-pending-subtitle-stop".equals(mode) || "fallback-pending-subtitle-local".equals(mode)) {
                    await(session, "pending selection held during fallback", state -> state.getPhase() == PlaybackPhase.PREPARING &&
                        state.getPendingSubtitleTrack() != null);
                    long oldGeneration = session.getState().getValue().getGeneration();
                    if ("fallback-pending-subtitle-stop".equals(mode)) {
                        accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop with pending selection");
                        await(session, "pending selection stopped", state -> state.getPhase() == PlaybackPhase.IDLE &&
                            state.getPendingSubtitleTrack() == null && state.getSelectedSubtitleTrackIndex() == null);
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                        while (System.nanoTime() < deadline) {
                            PlaybackSnapshot current = session.getState().getValue();
                            check(current.getPhase() == PlaybackPhase.IDLE && current.getPendingSubtitleTrack() == null &&
                                cue(current).isEmpty(), "old selection revived after stop");
                            Thread.sleep(40);
                        }
                    } else {
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                            accepted(main(() -> session.load(fd, null, false, options)), "replace pending selection with local source");
                        }
                        PlaybackSnapshot local = await(session, "local source after pending selection", state ->
                            state.getGeneration() != oldGeneration && state.getPhase() == PlaybackPhase.PAUSED &&
                            state.getPendingSubtitleTrack() == null && state.getSelectedSubtitleTrackIndex() == null &&
                            state.getSubtitleTracks().size() == 2 && cue(state).isEmpty());
                        check(session.getSessionCacheStatus().getValue() == null, "old cache status survived source replacement");
                        accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "seek replacement local source");
                        await(session, "replacement local frame", state -> Math.abs(state.getPositionMs() - 2400) < 200);
                        accepted(main(() -> session.selectSubtitle(local.getSubtitleTracks().get(0))), "select replacement subtitle");
                        await(session, "replacement local subtitle", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                            "观察相邻中心色".equals(cue(state)));
                    }
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                    return;
                }
                await(session, "pending subtitle restored after fallback", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPendingSubtitleTrack() == null && Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                    "First long".equals(cue(state)));
                com.ai.playback.SessionCacheStatus cache = session.getSessionCacheStatus().getValue();
                check(cache != null && cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                    cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.STORAGE_IO,
                    "pending-selection fallback must report cache failure: " + cache);
                long frame = capturedFrame(session);
                check(frame >= 8_000_000_000L && frame < 600_000_000_000L,
                    "pending selection must match an actual output frame: " + frame);
                networkControl(base, "mark-reopen");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-pending-subtitle");
                return;
            }
            if ("selection-pending-stop".equals(mode) || "selection-pending-source".equals(mode)) {
                SubtitleTrack first = prepared.getSubtitleTracks().get(0);
                accepted(main(() -> session.selectSubtitle(first)), "start held second subtitle selection");
                await(session, "subtitle selection is pending", state -> state.getPendingSubtitleTrack() != null);
                check(main(() -> session.selectSubtitle(null)) instanceof CommandResult.Rejected,
                    "a second subtitle selection must be rejected while one is pending");
                check(main(() -> session.command(NativeSession.SEEK, 6000, 1, -1)) instanceof CommandResult.Rejected,
                    "seek must be rejected while subtitle selection is pending");
                check(session.getState().getValue().getPendingSubtitleTrack() != null,
                    "rejected operations must not cancel the accepted selection");
                if ("selection-pending-stop".equals(mode)) {
                    accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during pending selection");
                    await(session, "pending selection cancelled by stop", state -> state.getPhase() == PlaybackPhase.IDLE &&
                        state.getPendingSubtitleTrack() == null && state.getSubtitleTracks().isEmpty() && cue(state).isEmpty());
                }
                accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "reload after pending selection stop");
                PlaybackSnapshot reloaded = await(session, "reloaded after pending selection stop", state ->
                    state.getGeneration() != prepared.getGeneration() && state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getSubtitleTracks().size() == 2 && state.getPendingSubtitleTrack() == null && cue(state).isEmpty());
                accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek after pending selection stop");
                await(session, "reloaded frame", state -> Math.abs(state.getPositionMs() - 10000) < 200);
                SubtitleTrack reloadedFirst = reloaded.getSubtitleTracks().get(0);
                accepted(main(() -> session.selectSubtitle(reloadedFirst)), "select after pending selection stop");
                await(session, "new selection confirmed after stop", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                    state.getPendingSubtitleTrack() == null && "First long".equals(cue(state)));
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            if ("fallback".equals(mode) || "fallback-weak".equals(mode) || "fallback-stop".equals(mode) || "fallback-seek".equals(mode) || "fallback-source".equals(mode) || "fallback-local".equals(mode) || "fallback-switch".equals(mode) || "fallback-disable".equals(mode) || "fallback-release".equals(mode)) {
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play before cache failure");
                await(session, "network advancing before cache failure", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                    state.getPositionMs() >= 11000 && "Second long".equals(cue(state)));
                networkControl(base, "mark-return");
                if ("fallback-weak".equals(mode)) networkControl(base, "text-weak");
                long handle = main(() -> {
                    java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
                    field.setAccessible(true); return field.getLong(session);
                });
                check(injectCacheFailure(handle), "controlled cache failure admitted");
                if (cacheDirectory != null) {
                    long statusDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    com.ai.playback.SessionCacheStatus cache;
                    while ((cache = session.getSessionCacheStatus().getValue()) != null &&
                        cache.getPhase() != com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                        System.nanoTime() < statusDeadline) Thread.sleep(20);
                    check(cache != null && cache.getPhase() == com.ai.playback.SessionCacheStatus.Phase.FALLBACK &&
                        cache.getReason() == com.ai.playback.SessionCacheStatus.FallbackReason.STORAGE_IO,
                        "cache storage failure must be reported: " + cache);
                }
                if ("fallback-disable".equals(mode)) {
                    await(session, "fallback held before subtitle disable", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    check(main(() -> session.selectSubtitle(null)) instanceof CommandResult.Rejected,
                        "subtitle disable during fallback must be explicitly rejected");
                    check(continueCacheRecovery(handle), "continue fallback after rejected disable");
                    await(session, "previous subtitle after rejected disable", state -> state.getPhase() == PlaybackPhase.PLAYING &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                    accepted(main(() -> session.selectSubtitle(null)), "disable after fallback completed");
                    await(session, "subtitle disabled after fallback", state -> state.getPendingSubtitleTrack() == null &&
                        state.getSelectedSubtitleTrackIndex() == null && cue(state).isEmpty());
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (System.nanoTime() < until) {
                        check(cue(session.getState().getValue()).isEmpty(), "old cue returned after disabling subtitles");
                        Thread.sleep(40);
                    }
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-disable");
                    return;
                }
                if ("fallback-release".equals(mode)) {
                    await(session, "fallback held before release", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    main(() -> { session.close(); return null; });
                    await(session, "release during held fallback", state -> state.getPhase() == PlaybackPhase.RELEASED &&
                        state.getSubtitleTracks().isEmpty() && cue(state).isEmpty());
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-release");
                    return;
                }
                if ("fallback-switch".equals(mode)) {
                    await(session, "fallback held before track selection", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    SubtitleTrack first = prepared.getSubtitleTracks().get(0);
                    check(main(() -> session.selectSubtitle(first)) instanceof CommandResult.Rejected,
                        "track selection while fallback is preparing must be explicitly rejected");
                    check(continueCacheRecovery(handle), "continue fallback after rejected selection");
                    await(session, "previous subtitle remains selected after rejected switch", state ->
                        state.getPhase() == PlaybackPhase.PLAYING && Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                        "Second long".equals(cue(state)));
                    accepted(main(() -> session.selectSubtitle(first)), "switch after fallback completed");
                    await(session, "first subtitle selected after fallback", state ->
                        Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) && state.getPendingSubtitleTrack() == null &&
                        "First long".equals(cue(state)));
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-switch");
                    return;
                }
                if ("fallback-local".equals(mode)) {
                    await(session, "fallback held before local replacement", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    long oldGeneration = session.getState().getValue().getGeneration();
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                        accepted(main(() -> session.load(fd, null, false, options)), "replace held fallback with local file");
                    }
                    PlaybackSnapshot local = await(session, "local source after held fallback", state -> {
                        check(state.getGeneration() != oldGeneration && cue(state).isEmpty(), "held fallback leaked old subtitle");
                        return state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2 &&
                            state.getSelectedSubtitleTrackIndex() == null;
                    });
                    accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "seek local source after fallback");
                    await(session, "local frame after fallback", state -> Math.abs(state.getPositionMs() - 2400) < 200);
                    SubtitleTrack localFirst = local.getSubtitleTracks().get(0);
                    accepted(main(() -> session.selectSubtitle(localFirst)), "select local subtitle after fallback");
                    await(session, "local subtitle after fallback", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                        "观察相邻中心色".equals(cue(state)));
                    long frame = capturedFrame(session);
                    check(frame >= 2_000_000_000L && frame < 3_500_000_000L, "local actual frame differs: " + frame);
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-local");
                    return;
                }
                if ("fallback-source".equals(mode)) {
                    await(session, "fallback held before source replacement", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    long oldGeneration = session.getState().getValue().getGeneration();
                    accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "replace source during fallback");
                    if (cacheDirectory != null) check(session.getSessionCacheStatus().getValue() == null,
                        "replacement source must clear previous cache status");
                    await(session, "replacement prepared after cancelling fallback", state -> {
                        check(state.getGeneration() != oldGeneration && cue(state).isEmpty(), "fallback leaked an old subtitle");
                        return state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2 &&
                            state.getSelectedSubtitleTrackIndex() == null;
                    });
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-source");
                    return;
                }
                if ("fallback-seek".equals(mode)) {
                    await(session, "fallback held before seek", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    accepted(main(() -> session.command(NativeSession.SEEK, 22000, 1, -1)), "first seek during fallback");
                    accepted(main(() -> session.command(NativeSession.SEEK, 6000, 1, -1)), "latest seek during fallback");
                    check(continueCacheRecovery(handle), "continue held fallback after seek");
                    await(session, "fallback resumes at new blank position", state ->
                        state.getPhase() == PlaybackPhase.PLAYING && state.getPositionMs() >= 6000 && state.getPositionMs() < 8000 &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && cue(state).isEmpty());
                    accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause to inspect fallback output frame");
                    await(session, "fallback paused at blank position", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getPositionMs() >= 6000 && state.getPositionMs() < 8000 && cue(state).isEmpty());
                    long frame = capturedFrame(session);
                    check(frame >= 6_000_000_000L && frame < 8_000_000_000L,
                        "fallback actual frame must match blank position: " + frame);
                    accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek after resumed fallback");
                    await(session, "subtitle remains usable after fallback seek", state -> state.getPositionMs() >= 10000 &&
                        state.getPositionMs() < 12000 && Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                        "Second long".equals(cue(state)));
                    networkControl(base, "mark-reopen");
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-seek");
                    return;
                }
                if ("fallback-stop".equals(mode)) {
                    await(session, "fallback held before stop", state -> state.getPhase() == PlaybackPhase.PREPARING);
                    accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop while fallback is held");
                    if (cacheDirectory != null) check(session.getSessionCacheStatus().getValue() == null,
                        "stop must clear previous cache status");
                    await(session, "stop during fallback", state -> state.getPhase() == PlaybackPhase.IDLE &&
                        state.getSubtitleTracks().isEmpty() && cue(state).isEmpty());
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (System.nanoTime() < until) {
                        PlaybackSnapshot state = session.getState().getValue();
                        check(state.getPhase() == PlaybackPhase.IDLE && cue(state).isEmpty(), "held fallback revived after stop");
                        Thread.sleep(40);
                    }
                    accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "reload after stopping fallback");
                    await(session, "reload after stopping fallback", state -> state.getPhase() == PlaybackPhase.PAUSED &&
                        state.getSubtitleTracks().size() == 2 && state.getSelectedSubtitleTrackIndex() == null && cue(state).isEmpty());
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=fallback-stop");
                    return;
                }
                await(session, "old subtitle cleared during cache recovery", state -> cue(state).isEmpty());
                if ("fallback".equals(mode)) {
                    await(session, "selected current cue after cache recovery", state -> state.getPositionMs() >= 11000 &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                    check(currentNotice(session) == null, "confirmed fallback cue must not retain an unknown notice");
                } else {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    Object notice;
                    while ((notice = currentNotice(session)) == null && System.nanoTime() < until) Thread.sleep(20);
                    check(notice != null, "weak fallback must report unknown for the current cue");
                    long frame = (Long) notice.getClass().getMethod("getFramePositionNs").invoke(notice);
                    check(frame >= 8_000_000_000L && frame < 15_000_000_000L, "weak fallback notice frame");
                    check(cue(session.getState().getValue()).isEmpty(), "weak fallback must not show old cue");
                    long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    while (!"Second next".equals(cue(session.getState().getValue())) && System.nanoTime() < nextDeadline) {
                        check(!"First next".equals(cue(session.getState().getValue())), "fallback changed subtitle track");
                        Thread.sleep(40);
                    }
                    check("Second next".equals(cue(session.getState().getValue())), "weak fallback later cue missing");
                    long clearDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (currentNotice(session) != null && System.nanoTime() < clearDeadline) Thread.sleep(20);
                    check(currentNotice(session) == null, "later fallback cue must clear unknown notice");
                }
                networkControl(base, "mark-reopen");
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                return;
            }
            networkControl(base, "mark-blank");
            accepted(main(() -> session.command(NativeSession.SEEK, 6000, 1, -1)), "network blank seek");
            await(session, "network blank target", state -> Math.abs(state.getPositionMs() - 6000) < 200 && cue(state).isEmpty());
            long blankDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (!"1".equals(networkControl(base, "blank-complete")) && System.nanoTime() < blankDeadline) Thread.sleep(40);
            check("1".equals(networkControl(base, "blank-complete")), "strong gap read must finish before identity change");
            if ("concurrent-disable".equals(mode) || "concurrent-switch".equals(mode) || "concurrent-seek".equals(mode) || "concurrent-source".equals(mode) || "concurrent-local".equals(mode) || "concurrent-external".equals(mode) || "concurrent-stop".equals(mode) || "concurrent-fallback".equals(mode)) {
                networkControl(base, "text-block");
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek before disabling subtitles");
                long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (!"1".equals(networkControl(base, "text-long-pending")) && System.nanoTime() < pendingDeadline) Thread.sleep(40);
                check("1".equals(networkControl(base, "text-long-pending")), "old subtitle request must be blocked");
                if ("concurrent-external".equals(mode)) {
                    String srt = "1\n00:03:39,000 --> 00:03:42,000\nExternal target\n\n";
                    SrtSubtitle external = SrtSubtitle.Companion.read(
                        new ByteArrayInputStream(srt.getBytes(StandardCharsets.UTF_8)), "External");
                    accepted(main(() -> session.addSubtitle(external, prepared.getGeneration())), "select external subtitle during blocked request");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < deadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "external selection must cancel old request");
                    networkControl(base, "text-unblock");
                    await(session, "external cue after blocked request", state -> {
                        check(!"Second long".equals(cue(state)), "old embedded subtitle returned after external selection");
                        return Integer.valueOf(64).equals(state.getSelectedSubtitleTrackIndex()) &&
                            state.getPendingSubtitleTrack() == null && "External target".equals(cue(state));
                    });
                    long frame = capturedFrame(session);
                    check(frame >= 219_000_000_000L && frame < 222_000_000_000L, "external cue frame mismatch: " + frame);
                    accepted(main(() -> session.selectSubtitle(second)), "restore embedded subtitle");
                    await(session, "embedded cue restored", state -> Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                        state.getPendingSubtitleTrack() == null && "Second long".equals(cue(state)));
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-external");
                    return;
                }
                if ("concurrent-fallback".equals(mode)) {
                    networkControl(base, "mark-return");
                    long handle = main(() -> {
                        java.lang.reflect.Field field = NativeSession.class.getDeclaredField("handle");
                        field.setAccessible(true); return field.getLong(session);
                    });
                    check(injectCacheFailure(handle), "cache failure admitted during pending subtitle request");
                    long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "fallback must cancel old subtitle request");
                    networkControl(base, "text-unblock");
                    await(session, "subtitle after fallback replaces pending request", state ->
                        state.getPhase() == PlaybackPhase.PAUSED && Math.abs(state.getPositionMs() - 220000) < 200 &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                    networkControl(base, "mark-reopen");
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-fallback");
                    return;
                }
                if ("concurrent-stop".equals(mode)) {
                    accepted(main(() -> session.command(NativeSession.STOP, 0, 0, -1)), "stop during old subtitle request");
                    await(session, "stopped without subtitle", state -> state.getPhase() == PlaybackPhase.IDLE &&
                        state.getSubtitleTracks().isEmpty() && cue(state).isEmpty());
                    long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "stop must cancel old subtitle request");
                    networkControl(base, "text-unblock");
                    long observeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (System.nanoTime() < observeDeadline) {
                        PlaybackSnapshot state = session.getState().getValue();
                        check(state.getPhase() == PlaybackPhase.IDLE && cue(state).isEmpty(), "old subtitle revived after stop");
                        Thread.sleep(40);
                    }
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-stop");
                    return;
                }
                if ("concurrent-local".equals(mode)) {
                    long oldGeneration = session.getState().getValue().getGeneration();
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(probeDirectory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                        accepted(main(() -> session.load(fd, null, false, options)), "replace network source with different local file");
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < deadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "local replacement must cancel old request");
                    networkControl(base, "text-unblock");
                    PlaybackSnapshot local = await(session, "local source prepared", state -> {
                        check(state.getGeneration() != oldGeneration && cue(state).isEmpty(), "old network subtitle leaked into local source");
                        return state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2 &&
                            state.getSelectedSubtitleTrackIndex() == null;
                    });
                    accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "seek local source");
                    await(session, "local frame", state -> Math.abs(state.getPositionMs() - 2400) < 200);
                    SubtitleTrack localFirst = local.getSubtitleTracks().get(0);
                    accepted(main(() -> session.selectSubtitle(localFirst)), "select local subtitle");
                    await(session, "local subtitle", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                        "观察相邻中心色".equals(cue(state)));
                    long frame = capturedFrame(session);
                    check(frame >= 2_000_000_000L && frame < 3_500_000_000L, "local actual frame differs: " + frame);
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-local");
                    return;
                }
                if ("concurrent-source".equals(mode)) {
                    long oldGeneration = session.getState().getValue().getGeneration();
                    accepted(main(() -> session.load(null, base + "/scrub.mp4", false, options)), "replace source during old subtitle request");
                    long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "source replacement must cancel old request");
                    networkControl(base, "text-unblock");
                    PlaybackSnapshot next = await(session, "new source prepared without old subtitle", state -> {
                        check(state.getGeneration() != oldGeneration && cue(state).isEmpty(), "old subtitle leaked into replacement source");
                        return state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2 &&
                            state.getSelectedSubtitleTrackIndex() == null;
                    });
                    accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek replacement source");
                    await(session, "replacement source frame", state -> Math.abs(state.getPositionMs() - 10000) < 200);
                    SubtitleTrack newSecond = next.getSubtitleTracks().get(1);
                    accepted(main(() -> session.selectSubtitle(newSecond)), "select replacement subtitle");
                    await(session, "replacement subtitle restored", state -> state.getGeneration() != oldGeneration &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                    long frame = capturedFrame(session);
                    check(frame >= 10_000_000_000L && frame < 10_500_000_000L,
                        "replacement source actual frame must match target: " + frame);
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-source");
                    return;
                }
                if ("concurrent-seek".equals(mode)) {
                    accepted(main(() -> session.command(NativeSession.SEEK, 6000, 1, -1)), "replace pending subtitle seek");
                    await(session, "replacement blank frame", state -> Math.abs(state.getPositionMs() - 6000) < 200 && cue(state).isEmpty());
                    long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "replacement seek must cancel old request");
                    networkControl(base, "text-unblock");
                    long observeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (System.nanoTime() < observeDeadline) {
                        check(cue(session.getState().getValue()).isEmpty(), "old cue must not appear at replacement blank frame");
                        Thread.sleep(40);
                    }
                    accepted(main(() -> session.command(NativeSession.SEEK, 10000, 1, -1)), "seek after replacement");
                    await(session, "current cue after replacement seek", state -> Math.abs(state.getPositionMs() - 10000) < 200 &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                    long frame = capturedFrame(session);
                    check(frame >= 10_000_000_000L && frame < 10_500_000_000L,
                        "replacement seek actual frame must match target: " + frame);
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-seek");
                    return;
                }
                if ("concurrent-switch".equals(mode)) {
                    SubtitleTrack first = prepared.getSubtitleTracks().get(0);
                    accepted(main(() -> session.selectSubtitle(first)), "switch while old subtitle request is blocked");
                    long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                    check("1".equals(networkControl(base, "text-long-cancelled")), "switch must cancel old request");
                    networkControl(base, "text-unblock");
                    await(session, "first subtitle restored after switch", state -> {
                        check(!"Second long".equals(cue(state)), "old track must not reappear after accepted switch");
                        return Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                            state.getPendingSubtitleTrack() == null && "First long".equals(cue(state));
                    });
                    long frame = capturedFrame(session);
                    check(frame >= 220_000_000_000L && frame < 220_500_000_000L,
                        "track switch actual frame must match target: " + frame);
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-switch");
                    return;
                }
                accepted(main(() -> session.selectSubtitle(null)), "disable while old subtitle request is blocked");
                await(session, "subtitle disabled during blocked request", state -> state.getPendingSubtitleTrack() == null &&
                    state.getSelectedSubtitleTrackIndex() == null && cue(state).isEmpty());
                long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                check("1".equals(networkControl(base, "text-long-cancelled")), "disable must cancel old request");
                networkControl(base, "text-unblock");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play with subtitles disabled");
                long observeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < observeDeadline) {
                    PlaybackSnapshot state = session.getState().getValue();
                    check(state.getSelectedSubtitleTrackIndex() == null && cue(state).isEmpty(),
                        "disabled subtitles must not return from an old request: " + state);
                    Thread.sleep(40);
                }
                accepted(main(() -> session.selectSubtitle(second)), "reselect subtitle after disabling");
                await(session, "subtitle restored after reselect", state -> Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                    state.getPendingSubtitleTrack() == null && "Second long".equals(cue(state)));
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=concurrent-disable");
                return;
            }
            if ("whole".equals(mode) || "whole-release".equals(mode) || "whole-release-trace-check".equals(mode) || "whole-release-stalled".equals(mode) || "whole-release-early".equals(mode) || "whole-release-text-stalled".equals(mode) || "whole-trace".equals(mode)) {
                System.out.println("WHOLE_TEST stage=seek-end");
                accepted(main(() -> session.command(NativeSession.SEEK, 598000, 1, -1)), "seek near whole-video end");
                await(session, "second-track subtitle near end", state ->
                    Math.abs(state.getPositionMs() - 598000) < 200 && "Second long".equals(cue(state)));
                if ("whole-release-stalled".equals(mode) || "whole-release-early".equals(mode)) networkControl(base, "loop-stall");
                if ("whole-release-text-stalled".equals(mode)) networkControl(base, "text-block");
                System.out.println("WHOLE_TEST stage=enable");
                accepted(main(() -> session.command(NativeSession.LOOP, 0, 1, -1)), "whole-video loop");
                if ("whole-release-text-stalled".equals(mode)) {
                    await(session, "whole loop retains end position", state -> state.getLoop() != null &&
                        Math.abs(state.getPositionMs() - 598000) < 200);
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    while (!"1".equals(networkControl(base, "text-long-pending")) && System.nanoTime() < until) Thread.sleep(20);
                    check("1".equals(networkControl(base, "text-long-pending")), "loop subtitle request must be blocked before release");
                } else {
                    await(session, "whole loop retains end position and subtitle", state -> state.getLoop() != null &&
                        Math.abs(state.getPositionMs() - 598000) < 200 && "Second long".equals(cue(state)));
                }
                if ("whole-release-stalled".equals(mode)) {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    while (!"1".equals(networkControl(base, "loop-pending")) && System.nanoTime() < until) Thread.sleep(20);
                    check("1".equals(networkControl(base, "loop-pending")), "next loop network response must be blocked");
                }
                if ("whole-release".equals(mode) || "whole-release-trace-check".equals(mode) || "whole-release-stalled".equals(mode) || "whole-release-early".equals(mode) || "whole-release-text-stalled".equals(mode)) {
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
                    return; // finally must release the paused graph with a queued segment.
                }
                if ("whole-trace".equals(mode)) {
                    System.load(new File(probeDirectory, "libsubtitle_thread_trace.so").getAbsolutePath());
                    boolean captured = dumpThreads(probeDirectory.getAbsolutePath());
                    System.out.println("NETWORK_THREAD_TRACE_CONTROL=" + captured);
                    check(captured, "thread trace control must succeed");
                    System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=whole-trace");
                    return;
                }
                System.out.println("WHOLE_TEST stage=play");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play whole-video loop");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                boolean wrapped = false, sawNext = false;
                while (System.nanoTime() < deadline) {
                    PlaybackSnapshot state = session.getState().getValue();
                    check(state.getPhase() != PlaybackPhase.FAILED, "whole-video loop failed: " + state.getFailure());
                    if (state.getPositionMs() < 1500) {
                        long outputFrame = capturedFrame(session);
                        if (outputFrame < 1_500_000_000L) {
                            wrapped = true;
                            PlaybackSnapshot actual = session.getState().getValue();
                            check(cue(actual).isEmpty(), "old end-of-video subtitle appeared on a start-of-video frame: " +
                                outputFrame + " cue=" + cue(actual));
                        }
                    }
                    if (wrapped && "Second short".equals(cue(state))) { sawNext = true; break; }
                    Thread.sleep(5);
                }
                check(wrapped && sawNext, "whole-video loop must clear the old cue and show the next second-track cue");
                accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause whole-video loop");
                await(session, "whole-video loop paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "seek in whole-video loop");
                await(session, "selected current subtitle after seek in whole-video loop", state ->
                    state.getLoop() != null && state.getLoop().getWholeVideo() &&
                    Math.abs(state.getPositionMs() - 220000) < 200 && "Second long".equals(cue(state)));
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=whole");
                return;
            }
            if ("loop".equals(mode)) {
                accepted(main(() -> session.command(NativeSession.LOOP, 220000, 0, 222000)), "network segment loop");
                await(session, "current cue at loop start", state -> state.getLoop() != null &&
                    Math.abs(state.getPositionMs() - 220000) < 200 && "Second long".equals(cue(state)));
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "play network loop");
                long loopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                boolean reachedEnd = false;
                int wraps = 0;
                while (System.nanoTime() < loopDeadline) {
                    PlaybackSnapshot state = session.getState().getValue();
                    check(state.getPhase() != PlaybackPhase.FAILED, "network loop failed: " + state.getFailure());
                    if (state.getPositionMs() >= 221400) reachedEnd = true;
                    if (reachedEnd && state.getPositionMs() < 221000 && "Second long".equals(cue(state))) {
                        wraps++;
                        reachedEnd = false;
                        if (wraps == 2) break;
                    }
                    Thread.sleep(40);
                }
                check(wraps == 2, "two loop returns must show the current second-track subtitle: " + wraps);
                accepted(main(() -> session.command(NativeSession.PAUSE, 0, 0, -1)), "pause network loop");
                await(session, "network loop paused", state -> state.getPhase() == PlaybackPhase.PAUSED);
                accepted(main(() -> session.command(NativeSession.LOOP, -1, 0, -1)), "disable network loop");
                await(session, "selected current subtitle after leaving network loop", state ->
                    state.getLoop() == null && state.getPositionMs() >= 220000 && state.getPositionMs() < 222000 &&
                    "Second long".equals(cue(state)));
                System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=loop");
                return;
            }
            if ("weak".equals(mode)) networkControl(base, "text-weak");
            if ("surface".equals(mode)) networkControl(base, "text-block");
            if (cacheDirectory != null && "strong".equals(mode)) networkControl(base, "mark-return");
            accepted(main(() -> session.command(NativeSession.SEEK, 220000, 1, -1)), "network distant seek");
            if ("changed".equals(mode)) {
                long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                PlaybackSnapshot failed;
                while ((failed = session.getState().getValue()).getPhase() != PlaybackPhase.FAILED &&
                    System.nanoTime() < failureDeadline) Thread.sleep(20);
                check(failed.getPhase() == PlaybackPhase.FAILED && failed.getFailure() != null &&
                    failed.getFailure().getCode() == com.ai.playback.PlaybackErrorCode.SOURCE_CHANGED,
                    "changed source must stop and report SOURCE_CHANGED: " + failed);
                check(cue(failed).isEmpty(), "changed source must not retain old subtitle");
            } else if ("surface".equals(mode)) {
                long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (!"1".equals(networkControl(base, "text-long-pending")) && System.nanoTime() < pendingDeadline) Thread.sleep(40);
                check("1".equals(networkControl(base, "text-long-pending")), "network current cue request must be blocked");
                accepted(main(() -> session.surface(null)), "detach network Surface");
                await(session, "network Surface detached", state -> state.getAudioTracks().isEmpty());
                long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!"1".equals(networkControl(base, "text-long-cancelled")) && System.nanoTime() < cancelDeadline) Thread.sleep(40);
                check("1".equals(networkControl(base, "text-long-cancelled")), "detaching must cancel blocked subtitle request");
                networkControl(base, "text-unblock");
                accepted(main(() -> session.surface(output.getSurface())), "reattach network Surface");
                await(session, "network current cue after Surface reattachment", state -> {
                    String value = cue(state);
                    check(value.isEmpty() || "Second long".equals(value), "wrong cue after network Surface reattachment: " + value);
                    return Math.abs(state.getPositionMs() - 220000) < 200 &&
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(value);
                });
                check(currentNotice(session) == null, "confirmed restored subtitle must clear the unknown notice");
            } else if ("strong".equals(mode)) {
                await(session, "strong network current cue", state -> Math.abs(state.getPositionMs() - 220000) < 200 &&
                    Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) && "Second long".equals(cue(state)));
                check(currentNotice(session) == null, "confirmed strong subtitle must not show an unknown notice");
                if (cacheDirectory != null) {
                    long frame = capturedFrame(session);
                    check(frame >= 219_900_000_000L && frame < 220_300_000_000L,
                        "cache seek actual frame must match target: " + frame);
                    networkControl(base, "mark-reopen");
                    SubtitleTrack first = prepared.getSubtitleTracks().get(0);
                    accepted(main(() -> session.selectSubtitle(first)), "switch cached seek to first track");
                    await(session, "first track after cached seek", state ->
                        Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                        state.getPendingSubtitleTrack() == null && "First long".equals(cue(state)));
                    accepted(main(() -> session.selectSubtitle(second)), "switch cached seek back to second track");
                    await(session, "second track after cached seek", state ->
                        Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                        state.getPendingSubtitleTrack() == null && "Second long".equals(cue(state)));
                    frame = capturedFrame(session);
                    check(frame >= 219_900_000_000L && frame < 220_300_000_000L,
                        "cached track switches must preserve actual frame: " + frame);
                }
            } else {
                long noticeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                Object notice;
                while ((notice = currentNotice(session)) == null && System.nanoTime() < noticeDeadline) Thread.sleep(20);
                check(notice != null, "unrecoverable network current cue must report unknown");
                long frame = (Long) notice.getClass().getMethod("getFramePositionNs").invoke(notice);
                int track = (Integer) notice.getClass().getMethod("getTrackIndex").invoke(notice);
                check(frame >= 220_000_000_000L && frame < 221_000_000_000L && track == 1,
                    "unknown notice must identify the selected track and output frame");
                check(cue(session.getState().getValue()).isEmpty(), "unrecoverable source must not show an old current cue");
                accepted(main(() -> session.command(NativeSession.PLAY, 0, 0, -1)), "resume network playback");
                long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!"Second next".equals(cue(session.getState().getValue())) && System.nanoTime() < nextDeadline) {
                    check(!"First next".equals(cue(session.getState().getValue())), "wrong track after weak seek");
                    Thread.sleep(40);
                }
                check("Second next".equals(cue(session.getState().getValue())), "later selected-track subtitle missing");
                long clearDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (currentNotice(session) != null && System.nanoTime() < clearDeadline) Thread.sleep(20);
                check(currentNotice(session) == null, "later subtitle must clear unknown notice");
            }
            System.out.println("KOTLIN_NETWORK_SUBTITLE result=PASS mode=" + mode);
        } catch (Exception | AssertionError firstFailure) {
            System.err.println("NETWORK_PROBE_FIRST_FAILURE");
            firstFailure.printStackTrace();
            throw firstFailure;
        } finally {
            seekAudioMarker = null;
            seekAudioWhiteLabel = null;
            seekAudioRecording = null;
            System.out.println("NETWORK_RELEASE_STARTED");
            main(() -> { session.close(); return null; });
            try {
                await(session, "network release", state -> state.getPhase() == PlaybackPhase.RELEASED);
            } catch (AssertionError releaseFailure) {
                System.err.println("NETWORK_RELEASE_TIMEOUT capturing native stack");
                try {
                    if (mode.startsWith("whole-release") || mode.startsWith("external-cache-") || mode.startsWith("audio-cache-") ||
                        "recording-cache".equals(mode) || "fallback-release".equals(mode)) {
                        System.load(new File(probeDirectory, "libsubtitle_thread_trace.so").getAbsolutePath());
                        System.err.println("NETWORK_RELEASE_THREAD_TRACE=" + dumpThreads(probeDirectory.getAbsolutePath()));
                    }
                } catch (Throwable traceFailure) { traceFailure.printStackTrace(); }
                throw releaseFailure;
            }
            System.out.println("NETWORK_RELEASE_CONFIRMED");
            if (mode.startsWith("cache-ranges") || "cache-reuse".equals(mode) ||
                "cached-ignored-video-range".equals(mode)) awaitCacheDescriptorsReleased("close");
            output.close(); if (replacement != null) replacement.close(); images.quitSafely(); images.join(5000);
        }
    }

    private static void verify(File directory, NativeSession session) throws Exception {
        HandlerThread images = new HandlerThread("kotlin-subtitle-images");
        images.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        output.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireLatestImage()) { /* drain test-only GPU output */ }
        }, new Handler(images.getLooper()));
        try {
            accepted(main(() -> session.surface(output.getSurface())), "surface");
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles.mkv"),
                    ParcelFileDescriptor.MODE_READ_ONLY)) {
                PlaybackOptions options = new PlaybackOptions(DecoderMode.HARDWARE_ONLY, VideoEffect.NONE, false, 0);
                accepted(main(() -> session.load(fd, null, false, options)), "load");
            }
            PlaybackSnapshot prepared = await(session, "paused media and two tracks", state ->
                state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2);
            SubtitleTrack first = prepared.getSubtitleTracks().get(0);
            SubtitleTrack second = prepared.getSubtitleTracks().get(1);
            accepted(main(() -> session.selectSubtitle(first)), "first subtitle track");
            await(session, "first track selected", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                state.getPendingSubtitleTrack() == null);
            accepted(main(() -> session.command(NativeSession.SEEK, 1000, 1, -1)), "first seek");
            waitCue(session, "白色十字 🧩\n第二行");

            accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "replace seek");
            boolean surfaceControl = "1".equals(System.getenv("PLAYBACK_TEST_KOTLIN_SURFACE_CONTROL"));
            if (!surfaceControl) injectStale(session, 1, 1); // old timeline, same source and track
            waitCue(session, "观察相邻中心色");

            accepted(main(() -> session.selectSubtitle(second)), "second subtitle track");
            boolean pendingSurface = "1".equals(System.getenv("PLAYBACK_TEST_SURFACE_HOLD_SELECTION"));
            if (pendingSurface) {
                await(session, "second selection held", state -> state.getPendingSubtitleTrack() != null);
                await(session, "audio catalog before pending detach", state -> !state.getAudioTracks().isEmpty());
                accepted(main(() -> session.surface(null)), "detach during selection");
                await(session, "interrupted selection", state -> state.getAudioTracks().isEmpty() &&
                    state.getPendingSubtitleTrack() == null && state.getSelectedSubtitleTrackIndex() == null &&
                    state.getSubtitleCue() == null);
                accepted(main(() -> session.surface(output.getSurface())), "reattach after interrupted selection");
                await(session, "prepared after interrupted selection", state -> !state.getAudioTracks().isEmpty() &&
                    state.getPhase() == PlaybackPhase.PAUSED && state.getSubtitleTracks().size() == 2);
                accepted(main(() -> session.selectSubtitle(second)), "select second after interruption");
                System.out.println("KOTLIN_SUBTITLE_SURFACE_PENDING result=PASS");
            }
            await(session, "second track selected", state -> Integer.valueOf(1).equals(state.getSelectedSubtitleTrackIndex()) &&
                state.getPendingSubtitleTrack() == null);
            waitCue(session, "Match the side centres");
            if (!surfaceControl) injectStale(session, 2, 1); // current timeline, previous track selection
            check("Match the side centres".equals(cue(session.getState().getValue())), "valid second-track cue changed");

            if (!surfaceControl && !pendingSurface) {
                notice(session, 1, 2, 1, 1, 2_400_000_000L);
                check(currentNotice(session) == null, "old timeline produced a notice");
                notice(session, 2, 1, 1, 1, 2_400_000_000L);
                check(currentNotice(session) == null, "old selection produced a notice");
                notice(session, 2, 2, 1, 1, 2_400_000_000L);
                Object current = currentNotice(session);
                check(current != null && Integer.valueOf(1).equals(current.getClass().getMethod("getTrackIndex").invoke(current)) &&
                    Long.valueOf(2_400_000_000L).equals(current.getClass().getMethod("getFramePositionNs").invoke(current)),
                    "current notice was not delivered");
                notice(session, 1, 2, 1, 0, -1);
                check(currentNotice(session) != null, "old clear removed the current notice");
                notice(session, 2, 2, 1, 0, -1);
                check(currentNotice(session) == null, "current notice did not clear");
                System.out.println("KOTLIN_SUBTITLE_NOTICE_IDENTITY result=PASS");
            }

            long cueEpoch = pendingSurface ? 4 : 2;
            if ("1".equals(System.getenv("PLAYBACK_TEST_KOTLIN_SURFACE_REBIND"))) {
                await(session, "audio catalog before detach", state -> !state.getAudioTracks().isEmpty());
                accepted(main(() -> session.surface(null)), "detach Surface");
                await(session, "actual Surface detach", state -> state.getAudioTracks().isEmpty());
                accepted(main(() -> session.surface(output.getSurface())), "reattach Surface");
                cueEpoch = 4;
                await(session, "correct second-track subtitle after reattachment", state -> {
                    String value = cue(state);
                    check(value.isEmpty() || "Match the side centres".equals(value), "wrong subtitle during reattachment: " + value);
                    return !state.getAudioTracks().isEmpty() && "Match the side centres".equals(value);
                });
                System.out.println("KOTLIN_SUBTITLE_SURFACE_REBIND result=PASS");
            }
            clearCurrent(session, cueEpoch, pendingSurface ? 3 : 2);
            accepted(main(() -> session.command(NativeSession.SEEK, 2400, 1, -1)), "same-position seek");
            waitCue(session, "Match the side centres");
            check(session.getState().getValue().getPhase() == PlaybackPhase.PAUSED, "seek changed pause intent");

            String srt = "1\n00:00:02,000 --> 00:00:03,500\nExternal current\n\n";
            SrtSubtitle external = SrtSubtitle.Companion.read(
                new ByteArrayInputStream(srt.getBytes(StandardCharsets.UTF_8)), "External");
            accepted(main(() -> session.addSubtitle(external, 1)), "external subtitle");
            await(session, "external track selected", state -> Integer.valueOf(64).equals(state.getSelectedSubtitleTrackIndex()) &&
                state.getPendingSubtitleTrack() == null);
            waitCue(session, "External current");
            if ("1".equals(System.getenv("PLAYBACK_TEST_KOTLIN_SURFACE_REBIND"))) {
                accepted(main(() -> session.surface(null)), "detach with external subtitle");
                await(session, "external detach", state -> state.getAudioTracks().isEmpty());
                accepted(main(() -> session.surface(output.getSurface())), "reattach with external subtitle");
                await(session, "external subtitle after reattachment", state -> {
                    String value = cue(state);
                    check(value.isEmpty() || "External current".equals(value), "wrong subtitle after external reattachment: " + value);
                    return !state.getAudioTracks().isEmpty() && Integer.valueOf(64).equals(state.getSelectedSubtitleTrackIndex()) &&
                        "External current".equals(value);
                });
            }
            accepted(main(() -> session.selectSubtitle(first)), "return to first embedded track");
            await(session, "first track restored", state -> Integer.valueOf(0).equals(state.getSelectedSubtitleTrackIndex()) &&
                state.getPendingSubtitleTrack() == null);
            waitCue(session, "观察相邻中心色");
            accepted(main(() -> session.selectSubtitle(null)), "disable subtitles");
            await(session, "subtitles disabled", state -> state.getSelectedSubtitleTrackIndex() == null &&
                state.getPendingSubtitleTrack() == null && state.getSubtitleCue() == null);
            if ("1".equals(System.getenv("PLAYBACK_TEST_KOTLIN_SURFACE_REBIND"))) {
                accepted(main(() -> session.surface(null)), "detach with subtitles disabled");
                await(session, "disabled detach", state -> state.getAudioTracks().isEmpty());
                accepted(main(() -> session.surface(output.getSurface())), "reattach with subtitles disabled");
                await(session, "disabled reattachment", state -> {
                    check(state.getSelectedSubtitleTrackIndex() == null && state.getSubtitleCue() == null,
                        "disabled subtitles reappeared");
                    return !state.getAudioTracks().isEmpty();
                });
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                while (System.nanoTime() < until) {
                    check(session.getState().getValue().getSubtitleCue() == null, "disabled subtitle appeared after reattachment");
                    Thread.sleep(20);
                }
            }
            System.out.println("KOTLIN_SUBTITLE_IDENTITY result=PASS");
        } finally {
            main(() -> { session.close(); return null; });
            await(session, "release", state -> state.getPhase() == PlaybackPhase.RELEASED);
            output.close();
            images.quitSafely();
            images.join(5000);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("test directory required");
        System.out.println("KOTLIN_PROBE_PID=" + android.os.Process.myPid());
        File directory = new File(args[0]);
        probeDirectory = directory;
        String recoveryEventPath = System.getenv("PLAYBACK_TEST_RECOVERY_EVENT_FILE");
        if (recoveryEventPath != null) {
            File recoveryEventFile = new File(recoveryEventPath);
            check(recoveryEventFile.getParentFile().getCanonicalFile().equals(directory.getCanonicalFile()) &&
                !recoveryEventFile.exists(), "recovery event file must be new and belong to this run");
        }
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return KotlinSubtitleIdentityProbe.class.getClassLoader(); }
        };
        System.load(new File(directory, "libc++_shared.so").getAbsolutePath());
        System.load(new File(directory, "libgstreamer_android.so").getAbsolutePath());
        System.load(new File(directory, "libplayback_native.so").getAbsolutePath());
        String networkMode = System.getenv("PLAYBACK_TEST_KOTLIN_NETWORK_MODE");
        if (System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY") != null || System.getenv("PLAYBACK_TEST_SURFACE_RECOVERY_PLAY_BEFORE") != null || "cache-ranges-tight-audio".equals(networkMode) || "fallback".equals(networkMode) || "fallback-weak".equals(networkMode) || "concurrent-fallback".equals(networkMode) || (networkMode != null && networkMode.startsWith("fallback-pending-subtitle")) || "fallback-pending-audio".equals(networkMode) || "fallback-stop".equals(networkMode) || "fallback-seek".equals(networkMode) || "fallback-source".equals(networkMode) || "fallback-local".equals(networkMode) || "fallback-switch".equals(networkMode) || "fallback-disable".equals(networkMode) || "fallback-release".equals(networkMode))
            System.load(new File(directory, "libkotlin_cache_probe.so").getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        Looper.prepareMainLooper();
        main = new Handler(Looper.getMainLooper());
        NativeSession session = new NativeSession();
        new Thread(() -> {
            try {
                String network = System.getenv("PLAYBACK_TEST_KOTLIN_NETWORK_BASE");
                if (network == null) verify(directory, session);
                else verifyNetwork(session, network, System.getenv("PLAYBACK_TEST_KOTLIN_NETWORK_MODE"));
                System.exit(0);
            }
            catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
        }, "kotlin-subtitle-verifier").start();
        Looper.loop();
    }
}
