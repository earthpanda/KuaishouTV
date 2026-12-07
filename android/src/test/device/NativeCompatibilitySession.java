package com.ai.playback.internal;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/** Same production JNI/AAudio/GPU as the app, with only the test output muted.
 * Fixed format, error and resource assertions; no automatic retries or budget relaxation. */
public final class NativeCompatibilitySession {
    private static native boolean dumpThreads(String directory);
    private static final int PREPARING = 1, PLAYING = 2, PAUSED = 3, ENDED = 5;
    private static final int CYCLES = 24;
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static boolean textStatus(NativeSession s, int expected, long minFrame, long maxFrame) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            long[] event = s.testTextStatusEvents.poll(100, TimeUnit.MILLISECONDS);
            if (event != null && event[0] == 1 && event[1] == expected && event[2] >= minFrame && event[2] < maxFrame)
                return true;
        }
        return false;
    }

    private static String recordingEncoder() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            boolean hardware = Build.VERSION.SDK_INT >= 29 ? info.isHardwareAccelerated() :
                info.getName().startsWith("OMX.") && !info.getName().startsWith("OMX.google.") &&
                    !info.getName().toLowerCase(java.util.Locale.ROOT).contains(".sw.");
            if (!hardware) continue;
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase("video/avc")) continue;
                try {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    for (int format : caps.colorFormats)
                        if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface &&
                            caps.getVideoCapabilities().isSizeSupported(320, 240)) return info.getName();
                } catch (IllegalArgumentException ignored) { }
            }
        }
        throw new AssertionError("hardware H.264 surface encoder unavailable");
    }

    private static String awaitRecording(com.ai.playback.PlaybackRecording recording, long lease, int phase) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            String status = recording.nativePoll(lease);
            int actual = Integer.parseInt(status.split("\\t", -1)[0]);
            if (actual == phase) return status;
            if (actual >= 3) throw new AssertionError("unexpected recording state: " + status);
            Thread.sleep(40);
        }
        throw new AssertionError("recording deadline phase=" + phase + ": " + recording.nativePoll(lease));
    }

    private static void recordFallbackAudio(NativeSession s, long h, String directory) throws Exception {
        // This begins after recovery; active recording during fallback is a separate case.
        command(s, h, 6, 0, 0.1, -1);
        command(s, h, 10, 0, 0, -1);
        com.ai.playback.PlaybackRecording recording = new com.ai.playback.PlaybackRecording();
        long lease;
        File result = new File(directory, "cache-audio-fallback-output.mp4");
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(result,
                ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
            lease = s.nativeStartRecording(h, 1, fd.getFd(), 320, 240, recordingEncoder());
        }
        check(lease != 0, "post-fallback recording admitted");
        try {
            awaitRecording(recording, lease, 1);
            Thread.sleep(3000);
            check(s.nativeFinishRecording(h, lease, false), "post-fallback recording finish admitted");
            String completed = awaitRecording(recording, lease, 3);
            check(Long.parseLong(completed.split("\\t", -1)[4]) > 30, "post-fallback recording has video");
            System.out.println("NETWORK_CACHE_AUDIO_RECORDING result=PASS");
        } finally {
            recording.nativeDispose(lease);
            command(s, h, 10, 1, 0, -1);
        }
    }

    private static byte[] fallbackSubtitles() throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
        out.writeInt(2);
        for (int i = 0; i < 2; i++) {
            byte[] text = (i == 0 ? "Before fallback" : "After fallback").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.writeLong((i == 0 ? 8000L : 15000L) * 1000000L);
            out.writeLong((i == 0 ? 15000L : 60000L) * 1000000L);
            out.writeInt(text.length); out.write(text);
        }
        out.close(); return bytes.toByteArray();
    }

    private static void awaitFallbackSubtitle(NativeSession s, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!expected.equals(s.subtitle) && System.nanoTime() < deadline) {
            errors(s, 1);
            Thread.sleep(40);
        }
        check(expected.equals(s.subtitle), "subtitle expected=" + expected + " actual=" + s.subtitle);
    }

    private static boolean formalNotice(NativeSession s, long status, long startNs, long endNs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            String event = s.subtitleNoticeEvents.poll(50, TimeUnit.MILLISECONDS);
            if (event == null) continue;
            String[] fields = event.split("\\t", -1);
            check(fields.length == 6, "formal notice identity shape: " + event);
            long frame = Long.parseLong(fields[2]);
            if (Long.parseLong(fields[0]) == 1 && Long.parseLong(fields[1]) == status &&
                frame >= startNs && frame < endNs && Integer.parseInt(fields[5]) == 1) return true;
        }
        return false;
    }

    private static final class Output implements AutoCloseable {
        final HandlerThread worker = new HandlerThread("compat-gpu-check");
        final ImageReader reader = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        final AtomicInteger images = new AtomicInteger(), nonblack = new AtomicInteger();
        private long monitorStartNs, firstImageNs, lastImageNs, maxGapNs;
        private int monitoredImages;
        private boolean monitoring;
        Output() {
            worker.start();
            reader.setOnImageAvailableListener(source -> {
                try (Image image = source.acquireLatestImage()) {
                    if (image == null) return;
                    Image.Plane p = image.getPlanes()[0];
                    ByteBuffer b = p.getBuffer();
                    boolean visible = false;
                    for (int y = 16; y < 80 && !visible; y += 8) for (int x = 16; x < 112; x += 8) {
                        int offset = y * p.getRowStride() + x * p.getPixelStride();
                        if ((b.get(offset) & 255) > 20 || (b.get(offset + 1) & 255) > 20 ||
                            (b.get(offset + 2) & 255) > 20) { visible = true; break; }
                    }
                    if (visible) nonblack.incrementAndGet();
                    images.incrementAndGet();
                    synchronized (this) {
                        if (monitoring) {
                            long now = System.nanoTime();
                            if (firstImageNs == 0) firstImageNs = now;
                            if (lastImageNs != 0) maxGapNs = Math.max(maxGapNs, now - lastImageNs);
                            lastImageNs = now;
                            ++monitoredImages;
                        }
                    }
                }
            }, new Handler(worker.getLooper()));
        }
        synchronized void startMonitor() {
            monitorStartNs = System.nanoTime();
            firstImageNs = lastImageNs = maxGapNs = 0;
            monitoredImages = 0;
            monitoring = true;
        }
        synchronized String stopMonitor() {
            monitoring = false;
            return "frames=" + monitoredImages + " first_ms=" + (firstImageNs == 0 ? -1 :
                TimeUnit.NANOSECONDS.toMillis(firstImageNs - monitorStartNs)) +
                " max_gap_ms=" + TimeUnit.NANOSECONDS.toMillis(maxGapNs);
        }
        void pictureAfter(int before) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (nonblack.get() <= before && System.nanoTime() < deadline) Thread.sleep(10);
            check(nonblack.get() > before, "new nonblack GPU output required");
        }
        public void close() throws Exception {
            reader.setOnImageAvailableListener(null, null);
            worker.quitSafely(); worker.join(2000);
            check(!worker.isAlive(), "test image consumer exits");
            reader.close();
        }
    }

    private static void command(NativeSession s, long h, int kind, long value, double scalar, long end) {
        check(s.nativeCommand(h, kind, value, scalar, end), "command admitted " + kind);
    }
    private static long open(NativeSession s, long h, long generation, File file, int mode, int effect, boolean play) throws Exception {
        long started = System.nanoTime();
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
            check(s.nativeLoad(h, generation, fd.getFd(), null, false, mode, effect, play, 0), "fd load admitted " + file.getName());
        }
        return started;
    }
    private static long create(NativeSession s, Output output) {
        long h = s.nativeCreate();
        check(h != 0 && s.nativeSurface(h, output.reader.getSurface()), "create and attach production output");
        command(s, h, 10, 1, 0, -1);
        return h;
    }
    private static void release(NativeSession s, long h, long generation) throws Exception {
        s.nativeRelease(h);
        s.await(10, 0, generation);
    }
    private static void errors(NativeSession s, long generation) {
        long[] e;
        while ((e = s.events.poll()) != null) {
            if (e[0] == generation) check(e[1] != 8 && e[1] != 9, "unexpected error/rejection " + e[2]);
        }
        // Keep verifier allocations bounded when measuring the native process.
        s.observed.clear(); s.audioCatalogs.clear(); s.subtitleCatalogs.clear(); s.subtitleHistory.clear();
    }
    private static void format(NativeSession s, long generation, int mode, String[] row) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        String wire = "";
        String[] values = new String[0];
        // tick() can publish the current source before caps negotiation completes.
        // Wait for populated dimensions, then compare their actual values below.
        while (System.nanoTime() < deadline) {
            wire = s.mediaFormat;
            values = wire.split("\t", -1);
            if (s.decoderGeneration == generation && s.mediaGeneration == generation && values.length == 14 &&
                Integer.parseInt(values[0]) > 0 && Integer.parseInt(values[1]) > 0) break;
            Thread.sleep(10);
        }
        check(s.decoderGeneration == generation && s.mediaGeneration == generation, "current source decoder and format required");
        check(values.length == 14 && Integer.parseInt(values[0]) == Integer.parseInt(row[3]) &&
            Integer.parseInt(values[1]) == Integer.parseInt(row[4]) && Integer.parseInt(values[6]) == Integer.parseInt(row[5]) &&
            Integer.parseInt(values[9]) == 1 && Integer.parseInt(values[10]) == Integer.parseInt(row[6]),
            "ffprobe dimensions/rotation/stream counts match native: " + wire);
        boolean found = false;
        for (String line : s.decoders.split("\n")) {
            String[] d = line.split("\t");
            // Production wire is name, hardware, video (NativeEvents uses the same order).
            if (d.length != 3 || !d[2].equals("1")) continue;
            found = true;
            if (mode == 1) check(d[1].equals("1"), "HARDWARE_ONLY actually uses a hardware video decoder");
            if (mode == 2) check(d[1].equals("0"), "SOFTWARE_ONLY actually uses a software video decoder");
        }
        check(found, "actual video decoder reported");
        System.out.println("COMPAT_FORMAT name=" + row[0] + " values=" + wire.replace('\t', '|'));
    }
    private static long seek(NativeSession s, long h, long gen, long id, long target) throws Exception {
        command(s, h, 13, 0, 0, id);
        scrub(s, gen, id, 1);
        command(s, h, 15, target, 0, id);
        long actual = scrub(s, gen, id, 3);
        check(Math.abs(actual - target * 1_000_000L) < 90_000_000L, "actual GPU preroll must match seek target " + target + " / " + actual);
        return actual;
    }
    private static long seekDirect(NativeSession s, long h, long target, long captureId) throws Exception {
        command(s, h, 4, target, 1, -1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (System.nanoTime() < deadline) {
            errors(s, 1);
            check(s.nativeCapture(h, 1, captureId), "direct seek capture admitted");
            NativeSession.Capture frame = s.captures.poll(1, TimeUnit.SECONDS);
            if (frame != null && Math.abs(frame.position - target * 1_000_000L) < 90_000_000L)
                return frame.position;
            Thread.sleep(40);
        }
        throw new AssertionError("direct seek did not display target frame " + target);
    }
    private static long scrub(NativeSession s, long gen, long id, int status) throws Exception {
        return scrubResult(s, gen, id, status)[1];
    }
    private static long[] scrubResult(NativeSession s, long gen, long id, int status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (System.nanoTime() < deadline) {
            errors(s, gen);
            String line = s.scrubEvents.poll(20, TimeUnit.MILLISECONDS);
            if (line == null) continue;
            String[] f = line.split("\t");
            if (Long.parseLong(f[0]) == gen && Long.parseLong(f[2]) == id && Integer.parseInt(f[1]) == status)
                return new long[] { f.length > 3 ? Long.parseLong(f[3]) : -1,
                    f.length > 4 ? Long.parseLong(f[4]) : -1 };
        }
        throw new AssertionError("scrub deadline id=" + id + " status=" + status);
    }

    private static long[] buffered(NativeSession s, long generation, long epoch) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (System.nanoTime() < deadline) {
            errors(s, generation);
            String line = s.bufferedRanges.poll(30, TimeUnit.MILLISECONDS);
            if (line == null) continue;
            String[] fields = line.split("\t");
            if (fields.length == 4 && Long.parseLong(fields[0]) == generation && Long.parseLong(fields[3]) == epoch) {
                long start = Long.parseLong(fields[1]), end = Long.parseLong(fields[2]);
                if (start >= 0 && end > start) return new long[]{ start, end };
            }
        }
        throw new AssertionError("no confirmed buffered range for epoch " + epoch);
    }

    private static void matrix(String directory, Output output) throws Exception {
        int index = 0;
        for (String line : Files.readAllLines(new File(directory, "fixtures/matrix.tsv").toPath())) {
            String[] row = line.split("\t");
            System.out.println("COMPAT_CASE_START name=" + row[0]);
            int mode = Integer.parseInt(row[2]);
            NativeSession s = new NativeSession();
            long h = create(s, output);
            long started = System.nanoTime();
            try {
                int before = output.nonblack.get();
                open(s, h, 1, new File(directory, "fixtures/" + row[1]), mode, index++ % 2, false);
                s.await(1, PAUSED, 1);
                output.pictureAfter(before);
                format(s, 1, mode, row);
                s.await(4, 1, 1); // Real seekability query, not a setup sleep.
                long target = Long.parseLong(row[7]);
                long actual = seek(s, h, 1, 1, target);
                command(s, h, 1, 0, 0, -1);
                s.await(1, PLAYING, 1);
                before = output.nonblack.get();
                output.pictureAfter(before);
                command(s, h, 5, 0, 2, -1);
                s.await(5, 2000, 1);
                before = output.nonblack.get();
                Thread.sleep(180);
                output.pictureAfter(before);
                errors(s, 1);
                command(s, h, 3, 0, 0, -1);
                s.await(1, 0, 1);
                System.out.println("COMPAT_CASE name=" + row[0] + " mode=" + mode + " frame_ns=" + actual +
                    " elapsed_ms=" + (System.nanoTime() - started) / 1_000_000 + " result=PASS");
            } finally { release(s, h, 1); }
            NativeResourceProbe.settled(directory);
        }
    }

    private static void failure(String directory, Output output, String file, int expected, boolean allowEnd) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        long generation = 1;
        try {
            open(s, h, 1, new File(directory, "fixtures/" + file), 0, 0, true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            int result = -1;
            while (System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e == null || e[0] != 1) continue;
                if (e[1] == 8) { result = (int)e[2]; break; }
                if (allowEnd && e[1] == 1 && e[2] == ENDED) { result = -2; break; }
                check(e[1] != 9, "bad input must terminate rather than reject unrelated commands");
            }
            check(result == expected || (allowEnd && (result == -2 || result == 1 || result == 2)),
                "expected terminal result for " + file + ": " + result);
            int before = output.nonblack.get();
            generation = 2;
            open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
            s.await(1, PAUSED, 2);
            output.pictureAfter(before);
            errors(s, 2);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 2);
            System.out.println("COMPAT_FAILURE file=" + file + " terminal=" + result + " recovered=1 result=PASS");
        } finally { release(s, h, generation); }
        NativeResourceProbe.settled(directory);
    }

    private static void blockedInput(String directory, Output output, boolean close) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        boolean released = false;
        try {
            check(s.nativeLoad(h, 1, pipe[0].getFd(), null, false, 0, 0, true, 0), "pipe load admitted");
            pipe[0].close(); // Writer stays open and deliberately supplies no bytes.
            s.await(1, PREPARING, 1);
            Thread.sleep(150); // Let typefind enter its real blocking read.
            long started = System.nanoTime();
            if (close) { release(s, h, 1); released = true; }
            else {
                command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                int before = output.nonblack.get();
                open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                s.await(1, PAUSED, 2); output.pictureAfter(before);
                release(s, h, 2); released = true;
            }
            check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3), "blocked input stop/release is bounded");
            System.out.println("COMPAT_BLOCKED release=" + close + " elapsed_ms=" +
                (System.nanoTime() - started) / 1_000_000 + " result=PASS");
        } finally {
            pipe[0].close(); pipe[1].close();
            if (!released) s.nativeRelease(h);
        }
        NativeResourceProbe.settled(directory);
    }

    private static void videoRequired(String directory, Output output, String file, boolean allowUnsupported) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        try {
            int before = output.nonblack.get();
            open(s, h, 1, new File(directory, "fixtures/" + file), 1, 0, false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            String result = "";
            boolean paused = false;
            while (System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e != null && e[0] == 1) {
                    check(e[1] != 9, "video support check must not reject unrelated commands");
                    if (e[1] == 8) {
                        check(allowUnsupported && e[2] == 1, "only explicit unsupported video is allowed: " + e[2]);
                        result = "unsupported"; break;
                    }
                    if (e[1] == 1 && e[2] == PAUSED) paused = true;
                }
                if (paused && s.decoderGeneration == 1 && s.decoders.contains("\t1\t1\n") && output.nonblack.get() > before) {
                    result = "video"; break;
                }
            }
            check(!result.isEmpty(), "undecodable video must not silently prepare as audio-only: " + file);
            if (result.equals("video")) {
                command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
                before = output.nonblack.get(); Thread.sleep(180);
                output.pictureAfter(before); errors(s, 1);
            }
            // The same session must remain usable after either success or terminal failure.
            generation = 2;
            before = output.nonblack.get();
            open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
            s.await(1, PAUSED, 2); output.pictureAfter(before); errors(s, 2);
            System.out.println("COMPAT_VIDEO_REQUIRED file=" + file + " outcome=" + result + " recovered=1 result=PASS");
        } finally { release(s, h, generation); }
        NativeResourceProbe.settled(directory);
    }

    private static void audioOnly(String directory, Output output) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            open(s, h, 1, new File(directory, "fixtures/audio.m4a"), 1, 0, false);
            s.await(1, PAUSED, 1);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            String[] fields = new String[0];
            while (System.nanoTime() < deadline) {
                fields = s.mediaFormat.split("\t", -1);
                if (s.mediaGeneration == 1 && fields.length == 14 && fields[7].equals("48000")) break;
                Thread.sleep(10);
            }
            check(fields.length == 14 && fields[7].equals("48000") && fields[9].equals("0") && fields[10].equals("1"),
                "valid audio-only input still negotiates without a missing-video failure");
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1);
            errors(s, 1);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
            System.out.println("COMPAT_AUDIO_ONLY result=PASS");
        } finally { release(s, h, 1); }
        NativeResourceProbe.settled(directory);
    }

    private static void cycle(String directory, Output output, int index) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        long generation = 1;
        try {
            int before = output.nonblack.get();
            open(s, h, 1, new File(directory, "fixtures/h264.mp4"), index % 3, index % 2, false);
            s.await(1, PAUSED, 1); output.pictureAfter(before);
            s.await(4, 1, 1);
            seek(s, h, 1, 1, 1000);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            command(s, h, 5, 0, index % 2 == 0 ? 2 : 0.5, -1);
            s.await(5, index % 2 == 0 ? 2000 : 500, 1);
            before = output.nonblack.get(); output.pictureAfter(before);
            // Replace a live source directly, rather than always stopping first.
            generation = 2;
            open(s, h, 2, new File(directory, "fixtures/silent.mp4"), 1, 0, false);
            s.await(1, PAUSED, 2);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 2);
        } finally { release(s, h, generation); }
    }

    private static void stateFailure(String directory, Output output) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        try {
            // Only the isolated JNI verifier bypasses the public HTTPS URI validation.
            // filesrc fails synchronously from start(), with a real RESOURCE/OPEN_READ error.
            String uri = new File(directory, "missing-input.mp4").toURI().toString();
            check(s.nativeLoad(h, 1, -1, uri, false, 0, 0, true, 0), "missing URI load admitted");
            int terminals = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (terminals == 0 && System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e == null || e[0] != 1) continue;
                check(e[1] != 9, "no rejected command during synchronous failure");
                if (e[1] == 8) {
                    System.out.println("COMPAT_SYNC_FAILURE code=" + e[2]);
                    check(e[2] == 0, "synchronous source failure must be SOURCE_IO, got " + e[2]);
                    ++terminals;
                }
            }
            check(terminals == 1, "one terminal source error required");
            Thread.sleep(120);
            long[] e;
            while ((e = s.events.poll()) != null)
                check(e[0] != 1 || e[1] != 8, "no duplicate terminal error");
            generation = 2;
            int before = output.nonblack.get();
            open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
            s.await(1, PAUSED, 2); output.pictureAfter(before); errors(s, 2);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 2);
            before = output.nonblack.get(); output.pictureAfter(before); errors(s, 2);
            System.out.println("COMPAT_SYNC_FAILURE terminal=1 recovered=1 result=PASS");
        } finally { release(s, h, generation); }
    }

    private static void controls(String directory, Output output) throws Exception {
        for (String file : new String[]{"h264.mp4", "silent.mp4"}) {
            NativeSession s = new NativeSession();
            long h = create(s, output);
            try {
                int before = output.nonblack.get();
                open(s, h, 1, new File(directory, "fixtures/" + file), 1, 0, false);
                s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
                seek(s, h, 1, 1, 1000);
                command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
                for (double rate : new double[]{2, 1, 0.5, 2, 1}) {
                    command(s, h, 5, 0, rate, -1); s.await(5, (long)(rate * 1000), 1);
                    before = output.nonblack.get(); output.pictureAfter(before); errors(s, 1);
                }
                command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                System.out.println("COMPAT_CONTROLS file=" + file + " paused_seek_play_rates=5 result=PASS");
            } finally { release(s, h, 1); }
        }
    }

    private static void networkFailure(String directory, Output output, String uri, String label) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        try {
            check(s.nativeLoad(h, 1, -1, uri, false, 1, 0, true, 0), "network failure load admitted");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            boolean failed = false;
            while (!failed && System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e == null || e[0] != 1) continue;
                check(e[1] != 9, "network source must not reject unrelated controls");
                if (e[1] == 8) { check(e[2] == 0, "network failure must be SOURCE_IO: " + label + " code=" + e[2]); failed = true; }
            }
            check(failed, "bounded network source failure required: " + label);
            generation = 2;
            int before = output.nonblack.get();
            open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
            s.await(1, PAUSED, 2); output.pictureAfter(before); errors(s, 2);
            System.out.println("NETWORK_FAILURE name=" + label + " recovered_local=1 result=PASS");
        } finally { release(s, h, generation); }
    }

    private static void networkIoTimeout(Output output, String base) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            long started = System.nanoTime();
            check(s.nativeLoad(h, 1, -1, base + "/timeout.mp4", false, 1, 0, true, 0), "stalled source load admitted");
            long deadline = started + TimeUnit.SECONDS.toNanos(30);
            boolean failed = false;
            while (!failed && System.nanoTime() < deadline) {
                long[] event = s.events.poll(50, TimeUnit.MILLISECONDS);
                if (event != null && event[0] == 1 && event[1] == 8) {
                    check(event[2] == 0, "stalled I/O must report SOURCE_IO: " + event[2]);
                    failed = true;
                }
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            check(failed && elapsed >= 10_000 && elapsed < 30_000,
                "source must fail a sustained blocked read with the configured I/O timeout: " + elapsed);
            System.out.println("NETWORK_IO_TIMEOUT elapsed_ms=" + elapsed + " source_io=1 result=PASS");
        } finally { release(s, h, 1); }
    }

    private static void networkVideo(Output output, String base, String label) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/media.mp4", false, 1, 0, false, 0), "network load admitted");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            // Seekability and the decoder catalog are separate callbacks. The
            // first can wake this verifier before the same tick publishes caps.
            s.await(6, 0, 1);
            check(s.decoders.contains("\t1\t1\n"), "network video uses hardware decoder");
            seek(s, h, 1, 1, 1000);
            command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1);
            command(s, h, 11, 500, 0, 2500); s.await(14, 500, 1);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            long previous = -1, deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            int wraps = 0;
            StringBuilder positions = new StringBuilder(); // bounded six-second diagnostic window
            while (wraps < 2 && System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e == null || e[0] != 1) continue;
                check(e[1] != 8 && e[1] != 9, "network loop error/rejection " + e[2]);
                if (e[1] == 2) {
                    if (positions.length() < 512) positions.append(e[2]).append(',');
                    if (previous >= 0 && e[2] + 250 < previous) ++wraps;
                    previous = e[2];
                }
            }
            check(wraps == 2, "network A-B at 2x crosses two boundaries; positions=" + positions);
            command(s, h, 2, 0, 0, -1); s.await(1, PAUSED, 1);
            command(s, h, 9, 1, 0, -1); s.await(11, 1, 1);
            before = output.nonblack.get();
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1); output.pictureAfter(before); errors(s, 1);
            System.out.println("NETWORK_VIDEO name=" + label + " seek=1000 loop_wraps=" + wraps + " hardware=1 effect=1 result=PASS");
        } finally { release(s, h, 1); }
    }

    private static void networkCancel(String directory, Output output, String base, int action) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        boolean released = false;
        try {
            check(s.nativeLoad(h, 1, -1, base + "/blocked.mp4", false, 1, 0, true, 0), "blocked network load");
            s.await(1, PREPARING, 1);
            // PREPARING is emitted before the source connects. Wait for the server
            // to observe this specific blocked request before timing cancellation.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            int requests = 0;
            while (requests < action + 1 && System.nanoTime() < deadline) {
                java.net.HttpURLConnection control = (java.net.HttpURLConnection)
                    new java.net.URL(base + "/control/blocked-count").openConnection();
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(control.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII))) {
                    requests = Integer.parseInt(reader.readLine());
                } finally { control.disconnect(); }
                if (requests < action + 1) Thread.sleep(20);
            }
            check(requests == action + 1, "blocked HTTP request must start before cancellation: " + action);
            long started = System.nanoTime();
            if (action == 2) { release(s, h, 1); released = true; }
            else {
                if (action == 0) { command(s, h, 3, 0, 0, -1); s.await(1, 0, 1); }
                generation = 2;
                int before = output.nonblack.get();
                open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                s.await(1, PAUSED, 2); output.pictureAfter(before); errors(s, 2);
                Thread.sleep(100); errors(s, 2);
            }
            check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3), "network stop/switch/release must cancel blocking read");
            System.out.println("NETWORK_CANCEL action=" + action + " elapsed_ms=" + (System.nanoTime()-started)/1_000_000 + " result=PASS");
        } finally { if (!released) release(s, h, generation); }
    }

    private static void network(String directory, Output output) throws Exception {
        String base = System.getenv("PLAYBACK_NETWORK_BASE"), tls = System.getenv("PLAYBACK_NETWORK_TLS_BASE");
        String badTls = System.getenv("PLAYBACK_NETWORK_BAD_TLS_BASE");
        check(base != null && tls != null && badTls != null, "explicit isolated network servers required");
        networkVideo(output, base, "http-range");
        networkVideo(output, tls, "https-trusted-test-ca");
        for (String path : new String[]{"missing.mp4", "redirect.mp4", "cut.mp4"})
            networkFailure(directory, output, base + "/" + path, path);
        networkFailure(directory, output, badTls + "/media.mp4", "untrusted-cert");
        networkFailure(directory, output, tls.replace("localhost", "127.0.0.1") + "/media.mp4", "wrong-hostname");
        networkIoTimeout(output, base);
        for (int action = 0; action < 3; ++action) networkCancel(directory, output, base, action);
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/slow.mp4", false, 1, 0, true, 0), "slow load admitted");
            s.await(1, PREPARING, 1);
            command(s, h, 2, 0, 0, -1);
            s.await(1, PAUSED, 1); output.pictureAfter(before);
            Thread.sleep(250);
            long[] e;
            while ((e = s.events.poll()) != null) if (e[0] == 1)
                check(e[1] != 8 && e[1] != 9 && !(e[1] == 1 && e[2] == PLAYING), "buffer completion must preserve pause intent");
            System.out.println("NETWORK_PAUSE_AFTER_BUFFER result=PASS");
        } finally { release(s, h, 1); }
    }

    private static void networkControl(String base, String action) throws Exception {
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection)
            new java.net.URL(base + "/control/" + action).openConnection();
        try { check(connection.getResponseCode() == 200, "network control " + action); }
        finally { connection.disconnect(); }
    }
    private static boolean textRequestPending(String base) throws Exception {
        return textControlFlag(base, "text-pending");
    }
    private static boolean textControlFlag(String base, String action) throws Exception {
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection)
            new java.net.URL(base + "/control/" + action).openConnection();
        connection.setConnectTimeout(2000); connection.setReadTimeout(2000);
        try { return connection.getResponseCode() == 200 && connection.getInputStream().read() == '1'; }
        finally { connection.disconnect(); }
    }

    private static void networkScrub(Output output, String base) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            check(s.nativeSurfaceWithEpoch(h, output.reader.getSurface(), 1), "surface with buffer epoch admitted");
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "scrub network load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            long[] initialBuffer = buffered(s, 1, 0);
            check(initialBuffer[0] < 100 && initialBuffer[1] > initialBuffer[0] && initialBuffer[1] < 5000,
                "initial network range uses actual media time: " + java.util.Arrays.toString(initialBuffer));
            networkControl(base, "slow");
            command(s, h, 13, 0, 0, 41); scrub(s, 1, 41, 1);
            command(s, h, 14, 2000, 0, 41);
            Thread.sleep(500);
            command(s, h, 15, 8000, 0, 41);
            Thread.sleep(200);
            command(s, h, 13, 0, 0, 42); scrub(s, 1, 42, 1);
            long started = System.nanoTime();
            command(s, h, 15, 10000, 0, 42);
            Thread.sleep(6200);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            errors(s, 1);
            boolean settling = false;
            String event;
            while ((event = s.scrubEvents.poll()) != null) {
                String[] fields = event.split("\t");
                if (Long.parseLong(fields[0]) == 1 && Long.parseLong(fields[2]) == 42) {
                    int status = Integer.parseInt(fields[1]);
                    check(status != 3 && status != 4, "slow target must remain pending: " + event);
                    settling |= status == 2;
                }
            }
            check(settling && elapsed >= 6000, "slow target waits beyond five seconds: " + elapsed);
            networkControl(base, "fast");
            before = output.nonblack.get();
            long actual = scrub(s, 1, 42, 3);
            check(Math.abs(actual - 10_000_000_000L) < 90_000_000L, "same target eventually reaches its frame: " + actual);
            output.pictureAfter(before);
            networkControl(base, "slow");
            check(s.nativeTimelineCommand(h, 13, 0, 0, 43, 10), "begin epoch 10"); scrub(s, 1, 43, 1);
            check(s.nativeTimelineCommand(h, 15, 15000, 0, 43, 11), "end epoch 11");
            Thread.sleep(6200);
            errors(s, 1);
            while ((event = s.scrubEvents.poll()) != null) {
                String[] fields = event.split("\t");
                if (Long.parseLong(fields[0]) == 1 && Long.parseLong(fields[2]) == 43)
                    check(Integer.parseInt(fields[1]) != 3 && Integer.parseInt(fields[1]) != 4,
                        "old operation still pending before replacement: " + event);
            }
            check(s.nativeTimelineCommand(h, 13, 0, 0, 44, 12), "replace epoch 12"); scrub(s, 1, 44, 1);
            check(s.nativeTimelineCommand(h, 15, 4000, 0, 44, 13), "commit epoch 13");
            networkControl(base, "fast");
            long replacement = scrub(s, 1, 44, 3);
            check(Math.abs(replacement - 4_000_000_000L) < 90_000_000L, "replacement reaches new frame: " + replacement);
            long[] newBuffer = buffered(s, 1, 13);
            check(newBuffer[0] >= 3900 && newBuffer[0] <= 4100 && newBuffer[1] > newBuffer[0] && newBuffer[1] < 8000,
                "replacement range comes from the new target: " + java.util.Arrays.toString(newBuffer));
            System.out.println("NETWORK_BUFFER initial=" + java.util.Arrays.toString(initialBuffer) +
                " after_seek=" + java.util.Arrays.toString(newBuffer) + " epoch=13 result=PASS");
            errors(s, 1);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
            System.out.println("NETWORK_SCRUB waited_ms=" + elapsed + " frame_ns=" + actual +
                " next_frame_ns=" + replacement + " replace_gesture=1 resume=1 stop=1 result=PASS");
        } finally { release(s, h, 1); }

        // In a separate session the target never receives bytes. The source's
        // I/O timeout must become a SOURCE_IO error while scrub is still active.
        s = new NativeSession();
        h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "stall fixture load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            networkControl(base, "stall");
            command(s, h, 13, 0, 0, 45); scrub(s, 1, 45, 1);
            long started = System.nanoTime();
            command(s, h, 15, 25000, 0, 45);
            long deadline = started + TimeUnit.SECONDS.toNanos(30);
            boolean failed = false;
            while (!failed && System.nanoTime() < deadline) {
                long[] next = s.events.poll(50, TimeUnit.MILLISECONDS);
                if (next != null && next[0] == 1 && next[1] == 8) {
                    check(next[2] == 0, "stalled seek must report SOURCE_IO: " + next[2]);
                    failed = true;
                }
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            check(failed && elapsed >= 10_000 && elapsed < 30_000,
                "stalled seek reports bounded source I/O failure: " + elapsed);
            System.out.println("NETWORK_SCRUB_IO_TIMEOUT elapsed_ms=" + elapsed + " source_io=1 result=PASS");
        } finally {
            networkControl(base, "unstall");
            release(s, h, 1);
        }
    }

    private static void networkLoopControl(Output output, String base) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "network loop control load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            Thread.sleep(7000);
            seek(s, h, 1, 121, 10000);
            boolean rateControl = "1".equals(System.getenv("PLAYBACK_TEST_LOOP_RATE_CONTROL"));
            if (rateControl) { command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1); }
            if ("1".equals(System.getenv("PLAYBACK_TEST_DEMUX_TRACE")))
                check(s.nativeTestDemuxTrace(h), "enable late demux diagnostic after index is ready");
            command(s, h, 11, 10000, 0, 13000); s.await(14, 10000, 1);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            long previous = -1, deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
            int wraps = 0;
            StringBuilder positions = new StringBuilder();
            while (wraps < 2 && System.nanoTime() < deadline) {
                long[] e = s.events.poll(20, TimeUnit.MILLISECONDS);
                if (e == null || e[0] != 1) continue;
                check(e[1] != 8 && e[1] != 9, "network loop control error " + e[2]);
                if (e[1] == 2) {
                    if (positions.length() < 512) positions.append(e[2]).append(',');
                    if (previous >= 0 && e[2] + 250 < previous) ++wraps;
                    previous = e[2];
                }
            }
            if (wraps != 2) {
                // Keep the original nine-second assertion. Observe the same run
                // afterwards to distinguish a delayed loop from a stalled one.
                int lateWraps = wraps;
                long extraUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                StringBuilder extra = new StringBuilder();
                while (lateWraps < 2 && System.nanoTime() < extraUntil) {
                    long[] event = s.events.poll(20, TimeUnit.MILLISECONDS);
                    if (event == null || event[0] != 1 || event[1] != 2) continue;
                    if (extra.length() < 256) extra.append(event[2]).append(',');
                    if (previous >= 0 && event[2] + 250 < previous) ++lateWraps;
                    previous = event[2];
                }
                System.err.println("NETWORK_LOOP_LATE_DIAGNOSTIC wraps=" + lateWraps + " positions=" + extra);
            }
            check(wraps == 2, "network loop without cache must cross two boundaries: " + positions);
            if (rateControl) {
                check(s.nativeCapture(h, 1, 129), "capture control 2x start");
                NativeSession.Capture fastFirst = s.captures.poll(2, TimeUnit.SECONDS);
                long fastStarted = System.nanoTime();
                Thread.sleep(400);
                check(s.nativeCapture(h, 1, 130), "capture control 2x end");
                NativeSession.Capture fastLast = s.captures.poll(2, TimeUnit.SECONDS);
                long fastElapsed = System.nanoTime() - fastStarted;
                check(fastFirst != null && fastLast != null && fastFirst.position >= 10_000_000_000L &&
                    fastFirst.position < 13_000_000_000L && fastLast.position >= 10_000_000_000L &&
                    fastLast.position < 13_000_000_000L, "control 2x samples inside interval");
                double fastMeasured = (double) ((fastLast.position - fastFirst.position + 3_000_000_000L) %
                    3_000_000_000L) / fastElapsed;
                check(fastMeasured >= 1.25 && fastMeasured <= 2.75, "control 2x video rate=" + fastMeasured);
                command(s, h, 5, 0, 1, -1); s.await(5, 1000, 1);
                check(s.nativeCapture(h, 1, 131), "capture control rate start");
                NativeSession.Capture first = s.captures.poll(2, TimeUnit.SECONDS);
                long startNs = System.nanoTime();
                Thread.sleep(500);
                check(s.nativeCapture(h, 1, 132), "capture control rate end");
                NativeSession.Capture last = s.captures.poll(2, TimeUnit.SECONDS);
                long elapsedNs = System.nanoTime() - startNs;
                check(first != null && last != null && first.position >= 10_000_000_000L &&
                    first.position < 13_000_000_000L && last.position >= 10_000_000_000L &&
                    last.position < 13_000_000_000L, "control rate samples inside interval");
                long mediaNs = (last.position - first.position + 3_000_000_000L) % 3_000_000_000L;
                double measured = (double) mediaNs / elapsedNs;
                System.out.println("NETWORK_LOOP_CONTROL_RATE first_ns=" + first.position + " last_ns=" +
                    last.position + " elapsed_ns=" + elapsedNs + " measured=" + measured);
                check(measured >= 0.5 && measured <= 1.5, "control 1x video rate=" + measured);
            }
            System.out.println("NETWORK_LOOP_CONTROL wraps=" + wraps + " result=PASS");
        } finally { release(s, h, 1); }
    }

    private static boolean testRangeContains(String event, long targetMs) {
        String[] parts = event.split("\t", 2);
        if (parts.length != 2 || !"1".equals(parts[0])) return false;
        for (String span : parts[1].split(";")) {
            String[] ends = span.split(":");
            if (ends.length != 2) continue;
            long start = Long.parseLong(ends[0]), end = Long.parseLong(ends[1]);
            if (start <= targetMs && targetMs < end) return true;
        }
        return false;
    }

    private static String awaitTestRanges(NativeSession s, long firstMs, long secondMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        String latest = "";
        while (System.nanoTime() < deadline) {
            String event = s.testMediaRangeEvents.poll(100, TimeUnit.MILLISECONDS);
            if (event == null) continue;
            latest = event;
            if (testRangeContains(event, firstMs) &&
                (secondMs < 0 || testRangeContains(event, secondMs))) {
                System.out.println("NETWORK_CACHE_MEDIA_RANGES " + event + " result=PASS");
                return event;
            }
        }
        throw new AssertionError("expected cache ranges for " + firstMs + "," + secondMs + ": " + latest);
    }

    private static void awaitTestEviction(NativeSession s, long evictedMs, long currentMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String latest = "";
        boolean cleared = false;
        while (System.nanoTime() < deadline) {
            String event = s.testMediaRangeEvents.poll(100, TimeUnit.MILLISECONDS);
            if (event == null) continue;
            latest = event;
            if (event.equals("1\t")) cleared = true;
            if (cleared && !testRangeContains(event, evictedMs) && testRangeContains(event, currentMs)) {
                System.out.println("NETWORK_CACHE_MEDIA_EVICTION " + event + " result=PASS");
                return;
            }
        }
        throw new AssertionError("old range did not disappear after eviction: " + latest);
    }

    private static void checkNoDroppedCacheObservations(NativeSession s) throws Exception {
        NativeSession.CacheWriteStats latest = s.testCacheWriteStats.poll(2, TimeUnit.SECONDS);
        NativeSession.CacheWriteStats next;
        while ((next = s.testCacheWriteStats.poll()) != null) latest = next;
        check(latest != null && latest.generation == 1 && latest.count == 0 && latest.bytes == 0,
            "cached write observations dropped: " + (latest == null ? "missing" :
                latest.count + " writes / " + latest.bytes + " bytes; oversized,full,allocation=" + latest.reasons));
        System.out.println("NETWORK_CACHE_WRITE_STATS dropped=0 bytes=0 result=PASS");
    }

    private static void networkSessionCache(String directory, Output output, String base) throws Exception {
        check(base != null, "explicit cache test server required");
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "cached network load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            boolean openGop = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_OPEN"));
            boolean unsupportedAudio = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_UNSUPPORTED_AUDIO"));
            if ("1".equals(System.getenv("PLAYBACK_TEST_MEDIA_INDEX"))) {
                long[] index = s.testMediaIndexEvents.poll(6, TimeUnit.SECONDS);
                check(index != null && index[0] == 1 && index[1] == (openGop || unsupportedAudio ? 600 : 6000) &&
                    index[2] == (unsupportedAudio ? 863 : openGop ? 939 : 28126),
                    "production player demux index matches verified source counts");
                System.out.println("NETWORK_CACHE_MEDIA_INDEX video=" + index[1] + " audio=" + index[2] + " result=PASS");
            }
            String interrupt = System.getenv("PLAYBACK_TEST_INDEX_INTERRUPT");
            if ("1".equals(System.getenv("PLAYBACK_TEST_ORIGIN_CHANGED"))) {
                cacheEvents(s, 0);
                Thread.sleep(7000);
                awaitTestRanges(s, 10000, -1);
                if ("1".equals(System.getenv("PLAYBACK_TEST_ORIGIN_CHANGED_PLAYING"))) {
                    command(s, h, 1, 0, 0, -1);
                    s.await(1, PLAYING, 1);
                }
                s.testMediaRangeEvents.clear();
                s.testRangeErrorTrace.clear();
                s.events.clear();
                command(s, h, 4, 220000, 1, -1);
                String failure = s.testErrors.poll(10, TimeUnit.SECONDS);
                check("1\t16\tsource_changed_reopen_required".equals(failure),
                    "changed origin must produce the specific terminal error: " + failure);
                check(!s.testCacheFallbackStarted && !s.testCacheFallbackDone,
                    "changed origin must not reload a different version");
                Thread.sleep(1500);
                String trace;
                boolean cleared = false, sawFailure = false;
                while ((trace = s.testRangeErrorTrace.poll()) != null) {
                    if (trace.equals("1\trange\t")) cleared = true;
                    else if (trace.equals("1\terror\t16\tsource_changed_reopen_required")) {
                        check(cleared && !sawFailure, "old ranges must be cleared before the terminal error");
                        sawFailure = true;
                    } else if (sawFailure && trace.startsWith("1\trange\t")) {
                        throw new AssertionError("old cached ranges published after error: " + trace);
                    }
                }
                check(sawFailure, "ordered changed-source event missing");
                long[] event;
                int terminalErrors = 0;
                while ((event = s.events.poll()) != null) {
                    if (event[0] != 1) continue;
                    if (event[1] == 8) {
                        check(event[2] == 16 && ++terminalErrors == 1, "one changed-source error expected");
                    } else if (event[1] == 9) {
                        throw new AssertionError("unexpected command rejection: " + event[2]);
                    } else if (terminalErrors != 0) {
                        check(event[1] != 1 || event[2] != PLAYING, "changed origin must not resume playback");
                    }
                }
                check(terminalErrors == 1, "terminal changed-source event missing");
                networkControl(base, "mark-reopen");
                int reopenBefore = output.nonblack.get();
                check(s.nativeLoad(h, 2, -1, base + "/scrub.mp4", false, 1, 0, false, 0),
                    "explicit reopen of changed source admitted");
                generation = 2;
                s.await(1, PAUSED, 2);
                output.pictureAfter(reopenBefore);
                errors(s, 2);
                System.out.println("NETWORK_CACHE_ORIGIN_REOPEN result=PASS");
                System.out.println("NETWORK_CACHE_ORIGIN_CHANGED result=PASS");
            } else if (interrupt != null) {
                Long held = s.testProjectionHeldEvents.poll(6, TimeUnit.SECONDS);
                check(held != null && held == 1, "projection worker reached the test gate");
                cacheEvents(s, 0);
                if ("1".equals(System.getenv("PLAYBACK_TEST_INDEX_OVERFLOW"))) {
                    boolean resumeAfterOverflow = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_OVERFLOW_RESUME"));
                    Thread.sleep(resumeAfterOverflow ? 6000 : 3000);
                    if (resumeAfterOverflow) networkControl(base, "stall");
                    NativeSession.CacheWriteStats stats = s.testCacheWriteStats.poll(2, TimeUnit.SECONDS);
                    NativeSession.CacheWriteStats next;
                    while ((next = s.testCacheWriteStats.poll()) != null) stats = next;
                    String[] reasons = stats == null ? new String[0] : stats.reasons.split(",");
                    System.out.println("NETWORK_INDEX_OVERFLOW_OBSERVATION stats=" +
                        (stats == null ? "missing" : stats.count + "/" + stats.bytes) + " reasons=" +
                        (stats == null ? "missing" : stats.reasons));
                    check(stats != null && stats.generation == 1 && stats.count > 0 && stats.bytes > 0 &&
                          reasons.length == 3 && Long.parseLong(reasons[1]) > 0,
                          "bounded queue did not report capacity drops");
                    check(s.testMediaRangeEvents.stream().noneMatch(event -> event.startsWith("1\t") && !event.equals("1\t")),
                          "held incomplete observations must not publish ranges");
                    System.out.println("NETWORK_INDEX_OVERFLOW result=PASS dropped=" + stats.count +
                        " bytes=" + stats.bytes + " reasons=" + stats.reasons);
                }
                boolean overflowResume = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_OVERFLOW_RESUME"));
                if (overflowResume) {
                    check(s.nativeTestCacheContinue(h), "release the projection worker");
                    if ("1".equals(System.getenv("PLAYBACK_TEST_OVERFLOW_FALLBACK"))) {
                        Thread.sleep(1500);
                        check(s.testMediaRangeEvents.stream().noneMatch(event -> testRangeContains(event, 10000)),
                            "unknown cached target must not be advertised before observation");
                        networkControl(base, "mark-return");
                        seek(s, h, 1, 104, 10000);
                        awaitTestRanges(s, 10000, -1);
                        System.out.println("NETWORK_INDEX_FALLBACK_CACHED_SEEK result=PASS target_ms=10000");
                    } else {
                        awaitTestRanges(s, 10000, -1);
                        System.out.println("NETWORK_INDEX_BACKFILL_UNWATCHED result=PASS target_ms=10000");
                    }
                    networkControl(base, "unstall");
                    seek(s, h, 1, 105, 220000);
                    awaitTestRanges(s, 220000, -1);
                    s.testMediaRangeEvents.clear();
                }
                if ("stop".equals(interrupt)) {
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                } else {
                    int beforeNew = output.nonblack.get();
                    open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                    generation = 2;
                    s.await(1, PAUSED, 2); output.pictureAfter(beforeNew);
                }
                Thread.sleep(300);
                check(s.testMediaRangeEvents.stream().noneMatch(event -> event.startsWith("1\t") &&
                    (!overflowResume || !event.equals("1\t"))),
                    "cancelled old index must not publish a range");
                errors(s, generation);
                if (overflowResume) System.out.println("NETWORK_INDEX_OVERFLOW_RESUME result=PASS");
                System.out.println("NETWORK_INDEX_INTERRUPT " + interrupt + " result=PASS");
            } else if (unsupportedAudio) {
                Thread.sleep(3000);
                long a = seek(s, h, 1, 101, 2000);
                long b = seek(s, h, 1, 102, 4000);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
                while (System.nanoTime() < deadline) {
                    String range = s.testMediaRangeEvents.poll(100, TimeUnit.MILLISECONDS);
                    if (range != null) check(!range.startsWith("1\t") || range.equals("1\t"),
                        "unsupported audio must not advertise a cached range: " + range);
                }
                errors(s, 1);
                cacheEvents(s, 0);
                command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                System.out.println("NETWORK_INDEX_UNSUPPORTED_AUDIO result=PASS a_ns=" + a + " b_ns=" + b);
            } else if (openGop) {
                Thread.sleep(3000);
                String first = awaitTestRanges(s, 1000, -1);
                if ("1".equals(System.getenv("PLAYBACK_TEST_CACHE_ONLY_ACCESS")))
                    System.out.println("NETWORK_INDEX_UNWATCHED result=PASS target_ms=1000");
                check(!testRangeContains(first, 2000) && !testRangeContains(first, 4000),
                    "non-IDR sync samples must not establish cached ranges");
                s.testMediaRangeEvents.clear();
                long a = seek(s, h, 1, 101, 2000);
                long b = seek(s, h, 1, 102, 4000);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500);
                while (System.nanoTime() < deadline) {
                    String range = s.testMediaRangeEvents.poll(100, TimeUnit.MILLISECONDS);
                    if (range != null) check(!testRangeContains(range, 2000) && !testRangeContains(range, 4000),
                        "open-GOP non-IDR was advertised: " + range);
                }
                errors(s, 1);
                cacheEvents(s, 0);
                command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                System.out.println("NETWORK_INDEX_OPEN_GOP result=PASS a_ns=" + a + " b_ns=" + b);
            } else {
                Thread.sleep(7000); // Let the controlled server fill the A region while paused.
                boolean eviction = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_EVICT"));
                long targetA = eviction ? 20000 : 10000;
                if ("1".equals(System.getenv("PLAYBACK_TEST_CACHE_ONLY_ACCESS"))) {
                    check(!eviction, "unwatched test uses normal cache budget");
                    awaitTestRanges(s, targetA, -1);
                    checkNoDroppedCacheObservations(s);
                    System.out.println("NETWORK_INDEX_UNWATCHED result=PASS target_ms=" + targetA);
                }
                long a = seek(s, h, 1, 101, targetA);
                if ("1".equals(System.getenv("PLAYBACK_TEST_MEDIA_INDEX"))) awaitTestRanges(s, targetA, -1);
                long b = seek(s, h, 1, 102, 220000);
                if ("1".equals(System.getenv("PLAYBACK_TEST_MEDIA_INDEX"))) awaitTestRanges(s, targetA, 220000);
                if ("1".equals(System.getenv("PLAYBACK_TEST_CACHE_ONLY_ACCESS"))) {
                    Thread.sleep(600);
                    checkNoDroppedCacheObservations(s);
                }
                if (eviction) {
                    s.testCoverageInvalidationEvents.clear();
                    s.testMediaRangeEvents.clear();
                    seek(s, h, 1, 104, 400000);
                    Long invalidated = s.testCoverageInvalidationEvents.poll(10, TimeUnit.SECONDS);
                    check(invalidated != null && invalidated == 1, "cache eviction wakes range invalidation");
                    awaitTestEviction(s, targetA, 400000);
                }
                networkControl(base, "mark-return");
                long returned = seek(s, h, 1, 103, targetA);
                errors(s, 1);
                cacheEvents(s, 0);
                command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                System.out.println("NETWORK_SESSION_CACHE a_ns=" + a + " b_ns=" + b +
                    " returned_ns=" + returned + " paused=1 stop=1 result=PASS");
            }
        } finally {
            // Preserve an earlier assertion when the expected terminal error is
            // still waiting in the generic event queue during cleanup.
            if ("1".equals(System.getenv("PLAYBACK_TEST_ORIGIN_CHANGED")))
                s.events.removeIf(event -> event[0] == 1 && event[1] == 8 && event[2] == 16);
            release(s, h, generation);
        }
        if ("1".equals(System.getenv("PLAYBACK_TEST_MEDIA_INDEX"))) {
            NativeResourceProbe resources = NativeResourceProbe.settled(directory);
            check(resources.indexWorkers == 0 && resources.temporaryCacheFds == 0,
                "index worker and temporary cache file released");
            System.out.println("NETWORK_CACHE_MEDIA_RESOURCES " + resources.json() + " result=PASS");
        }
    }

    private static void networkInitialCacheFallback(Output output, String base) throws Exception {
        check(base != null, "explicit fallback test server required");
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "fallback network load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            errors(s, 1);
            long actual = seek(s, h, 1, 111, 10000);
            errors(s, 1);
            cacheEvents(s, 1);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
            System.out.println("NETWORK_CACHE_INITIAL_FALLBACK frame_ns=" + actual + " paused=1 stop=1 result=PASS");
        } finally { release(s, h, 1); }
    }

    private static void networkDenseTextPlayback(Output output, String base) throws Exception {
        check(base != null, "explicit dense subtitle server required");
        NativeSession s = new NativeSession();
        long h = create(s, output);
        long generation = 1;
        output.startMonitor();
        try {
            long started = System.nanoTime();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, true, 0), "dense subtitle load admitted");
            s.await(1, PLAYING, 1);
            long playingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if ("1".equals(System.getenv("PLAYBACK_TEST_DENSE_TEXT_SELECT"))) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                String catalog = null;
                while (System.nanoTime() < deadline) {
                    String next = s.latestSubtitleCatalog;
                    if (next != null && next.startsWith("1\t0\t") && next.contains("\n1\t")) { catalog = next; break; }
                    Thread.sleep(40);
                }
                check(catalog != null, "dense fixture must expose both subtitle tracks: " + s.latestSubtitleCatalog);
                check(s.nativeSelectSubtitle(h, 1, 193, 1), "dense second subtitle selection admitted");
                check(s.await(20, 193, 1)[3] == 1, "dense second subtitle selection confirmed");
                s.testDenseSubtitleWatch = true;
                System.out.println("NETWORK_DENSE_TEXT_SELECTED result=PASS");
            }
            String startup = output.stopMonitor();
            output.startMonitor();
            int frames = output.nonblack.get();
            Thread.sleep(5000);
            errors(s, 1);
            int advanced = output.nonblack.get() - frames;
            check(advanced >= 25, "dense subtitle playback must produce frames during five seconds; got " + advanced);
            if (s.testDenseSubtitleWatch) {
                check(s.testDenseSubtitleCount > 0, "selected dense subtitle must emit actual text");
                check(!s.testDenseWrongSubtitle, "dense playback must not emit the wrong subtitle track");
                System.out.println("NETWORK_DENSE_TEXT_CUES count=" + s.testDenseSubtitleCount + " result=PASS");
            }
            System.out.println("NETWORK_DENSE_TEXT_PLAYBACK result=PASS playing_ms=" + playingMs +
                " advanced=" + advanced + " startup={" + startup + "} playing={" + output.stopMonitor() + "}");
            if ("1".equals(System.getenv("PLAYBACK_TEST_DENSE_TEXT_EARLY_SEEK"))) {
                command(s, h, 2, 0, 0, -1); s.await(1, PAUSED, 1);
                s.testTextStatusEvents.clear();
                long actual = seekDirect(s, h, 220000, 195);
                boolean unknown = textStatus(s, 1, 220_000_000_000L, 220_100_000_000L);
                check(unknown, "unfinished index must report unknown against the actual target frame");
                check("".equals(s.subtitle), "unfinished index must not keep the old subtitle at the new frame");
                command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (s.subtitle.isEmpty() && System.nanoTime() < deadline) {
                    errors(s, 1); Thread.sleep(20);
                }
                check(s.subtitle.startsWith("Track 2 cue ") && !s.testDenseWrongSubtitle,
                    "later subtitle after an unknown result must use the selected track: " + s.subtitle);
                check(s.nativeCapture(h, 1, 196), "capture resumed frame after unknown subtitle");
                NativeSession.Capture resumed = s.captures.poll(3, TimeUnit.SECONDS);
                check(resumed != null && resumed.generation == 1 && resumed.position >= 220_000_000_000L &&
                    resumed.position < 230_000_000_000L, "later selected subtitle must accompany resumed target video");
                check(textStatus(s, 0, 220_000_000_000L, 230_000_000_000L),
                    "later subtitle must clear the unknown status");
                System.out.println("NETWORK_DENSE_TEXT_EARLY_SEEK result=PASS frame_ns=" + actual);
            }
            if ("1".equals(System.getenv("PLAYBACK_TEST_DENSE_TEXT_LONG_RESTORE"))) {
                command(s, h, 2, 0, 0, -1); s.await(1, PAUSED, 1);
                s.testTextStatusEvents.clear();
                long actual = seekDirect(s, h, 220000, 197);
                check(textStatus(s, 1, 220_000_000_000L, 220_100_000_000L),
                    "unfinished dense index must report unknown at the target frame");
                check("".equals(s.subtitle), "old subtitle must be cleared before deferred restoration");
                check(s.nativeTestContinueTextIndex(h), "release diagnostic subtitle index gate");
                command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
                long startedWaiting = System.nanoTime();
                long deadline = startedWaiting + TimeUnit.SECONDS.toNanos(100);
                while (!"Track 2 long".equals(s.subtitle) && System.nanoTime() < deadline) {
                    errors(s, 1); Thread.sleep(40);
                }
                check("Track 2 long".equals(s.subtitle) && !s.testDenseWrongSubtitle,
                    "selected spanning subtitle must restore after index completion: " + s.subtitle);
                check(s.nativeCapture(h, 1, 198), "capture frame with restored spanning subtitle");
                NativeSession.Capture restored = s.captures.poll(3, TimeUnit.SECONDS);
                check(restored != null && restored.generation == 1 && restored.position >= 220_000_000_000L &&
                    restored.position < 500_000_000_000L, "restored spanning subtitle must match the output frame");
                check(textStatus(s, 0, 220_000_000_000L, 500_000_000_000L),
                    "restored spanning subtitle must clear unknown status");
                System.out.println("NETWORK_DENSE_TEXT_LONG_RESTORE result=PASS frame_ns=" + actual +
                    " restored_frame_ns=" + restored.position + " wait_ms=" +
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedWaiting));
            }
            if ("1".equals(System.getenv("PLAYBACK_TEST_DENSE_TEXT_SWITCH"))) {
                s.testDenseSubtitleWatch = false;
                check(s.nativeLoad(h, 2, -1, base + "/h264.mp4", false, 1, 0, true, 0), "replacement source admitted");
                generation = 2;
                s.await(1, PLAYING, 2);
                s.testDenseAfterSwitch = true;
                int afterPlaying = output.nonblack.get();
                output.pictureAfter(afterPlaying);
                check(s.nativeCapture(h, 2, 194), "replacement frame capture admitted");
                NativeSession.Capture replacement = s.captures.poll(3, TimeUnit.SECONDS);
                check(replacement != null && replacement.generation == 2 && replacement.id == 194 &&
                    replacement.position >= 0 && replacement.rgba != null, "replacement source has an actual current-generation frame");
                Thread.sleep(1500);
                errors(s, 2);
                // A source with no subtitle track need not emit a generation-2
                // cue: teardown may have cleared the last cue under generation 1.
                check("".equals(s.subtitle), "replacement source must not keep old subtitles, generation=" + s.subtitleGeneration + " text=" + s.subtitle);
                check(!s.testDenseOldEvent, "old subtitle or index event must not arrive after replacement starts playing");
                System.out.println("NETWORK_DENSE_TEXT_SWITCH result=PASS");
            }
            command(s, h, 3, 0, 0, -1); s.await(1, 0, generation);
        } finally {
            output.stopMonitor();
            release(s, h, generation);
        }
    }

    private static void networkMidCacheFallback(String directory, Output output, String base) throws Exception {
        check(base != null, "explicit mid-play fallback server required");
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        boolean released = false;
        Throwable firstFailure = null;
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "mid fallback network load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            Thread.sleep(7000);
            long a = seek(s, h, 1, 121, 10000);
            boolean indexFallback = "1".equals(System.getenv("PLAYBACK_TEST_INDEX_FALLBACK"));
            if (indexFallback) {
                long[] index = s.testMediaIndexEvents.poll(6, TimeUnit.SECONDS);
                check(index != null && index[0] == 1 && index[1] == 6000 && index[2] == 28126,
                    "source index available before fallback");
                awaitTestRanges(s, 10000, -1);
                s.testMediaRangeEvents.clear();
            }
            final boolean replace = "1".equals(System.getenv("PLAYBACK_TEST_CACHE_RECOVERY_HOLD"));
            String interruption = System.getenv("PLAYBACK_TEST_CACHE_INTERRUPT");
            if ("play-fail".equals(interruption) || "play-rate-stop".equals(interruption) ||
                "play-rate-load".equals(interruption) || "play-rate-pause".equals(interruption) || "play-after-seek-fail".equals(interruption) ||
                "loop-fail".equals(interruption) || "loop-fail-2x".equals(interruption) || "loop-rate-replace".equals(interruption) || "loop-seek".equals(interruption) || "loop-seek-late".equals(interruption)) {
                boolean looping = "loop-fail".equals(interruption) || "loop-fail-2x".equals(interruption) || "loop-rate-replace".equals(interruption) || "loop-seek".equals(interruption) || "loop-seek-late".equals(interruption);
                boolean replaceRate = "loop-rate-replace".equals(interruption);
                boolean doubleRate = "loop-fail-2x".equals(interruption) || replaceRate;
                boolean leaveLoop = "loop-seek".equals(interruption) || "loop-seek-late".equals(interruption);
                boolean lateSeek = "loop-seek-late".equals(interruption);
                if ("play-after-seek-fail".equals(interruption)) {
                    command(s, h, 4, 20000, 1, -1);
                    long seekDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                    long position = -1;
                    while (System.nanoTime() < seekDeadline && Math.abs(position - 20_000_000_000L) >= 90_000_000L) {
                        errors(s, 1);
                        check(s.nativeCapture(h, 1, 125), "capture ordinary seek admitted");
                        NativeSession.Capture frame = s.captures.poll(1, TimeUnit.SECONDS);
                        if (frame != null) position = frame.position;
                        if (Math.abs(position - 20_000_000_000L) >= 90_000_000L) Thread.sleep(40);
                    }
                    check(Math.abs(position - 20_000_000_000L) < 90_000_000L, "ordinary seek frame before playback");
                }
                if (doubleRate && !replaceRate) { command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1); }
                if (looping) { command(s, h, 11, 10000, 0, 13000); s.await(14, 10000, 1); }
                command(s, h, 1, 0, 0, -1);
                try { s.await(1, PLAYING, 1); }
                catch (AssertionError original) {
                    if ("1".equals(System.getenv("PLAYBACK_TEST_OBSERVE_LATE_PLAYING")) &&
                        original.getMessage().startsWith("native event deadline:")) {
                        long started = System.nanoTime();
                        try {
                            s.awaitFor(1, PLAYING, 1, 30);
                            System.out.println("LATE_PLAYING observed_ms=" +
                                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                        } catch (AssertionError late) {
                            System.out.println("LATE_PLAYING not_observed reason=" + late.getMessage());
                        }
                    }
                    throw original; // Preserve the original six-second assertion.
                }
                boolean audioFallback = "1".equals(System.getenv("PLAYBACK_TEST_AUDIO_FALLBACK"));
                boolean subtitleFallback = "1".equals(System.getenv("PLAYBACK_TEST_EXTERNAL_SUBTITLE_FALLBACK"));
                boolean embeddedFallback = "1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_SUBTITLE_FALLBACK"));
                boolean secondSubtitle = "1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_SECOND_TRACK"));
                boolean longSubtitle = "1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_LONG_CUE"));
                if (audioFallback) {
                    check(s.nativeSelectAudio(h, 1, 130, 1), "second audio selection admitted");
                    check(s.await(18, 130, 1)[3] == 1, "second audio selection confirmed");
                    s.audioCatalogs.clear();
                }
                if (subtitleFallback) {
                    check(s.nativeAddSubtitle(h, 1, 135, "Fallback test".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        fallbackSubtitles()), "external subtitle admitted");
                    check(s.await(20, 135, 1)[3] == 64, "external subtitle confirmed");
                    awaitFallbackSubtitle(s, "Before fallback");
                }
                if (embeddedFallback) {
                    String catalog = null;
                    long catalogDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (System.nanoTime() < catalogDeadline) {
                        String next = s.latestSubtitleCatalog;
                        if (next != null && next.startsWith("1\t0\t") && next.contains("\n1\t")) { catalog = next; break; }
                        Thread.sleep(100);
                    }
                    check(catalog != null, "two embedded subtitle tracks required before selection; latest=" + s.latestSubtitleCatalog);
                    boolean surfaceExternal = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_EXTERNAL"));
                    int initialTrack = secondSubtitle ? 1 : 0;
                    if (!surfaceExternal) {
                        CountDownLatch selectionFinished = new CountDownLatch(1);
                        AtomicBoolean traceStarted = new AtomicBoolean();
                        Thread pendingTrace = null;
                        if ("1".equals(System.getenv("PLAYBACK_TEST_SUBTITLE_THREAD_TRACE"))) {
                            System.load(new File(directory, "libsubtitle_thread_trace.so").getAbsolutePath());
                            pendingTrace = new Thread(() -> {
                                try {
                                    if (!selectionFinished.await(2, TimeUnit.SECONDS) && traceStarted.compareAndSet(false, true))
                                        System.err.println("SUBTITLE_PENDING_THREAD_TRACE=" + dumpThreads(directory));
                                } catch (Throwable traceFailure) {
                                    System.err.println("SUBTITLE_PENDING_THREAD_TRACE_ERROR=" + traceFailure);
                                }
                            }, "subtitle-pending-trace");
                            pendingTrace.setDaemon(true);
                            pendingTrace.start();
                        }
                        System.out.println("SUBTITLE_SELECT_REQUEST id=135 track=" + initialTrack + " elapsed_ns=" + System.nanoTime());
                        long[] selection;
                        try {
                            check(s.nativeSelectSubtitle(h, 1, 135, initialTrack), "embedded subtitle selection admitted");
                            selection = s.await(20, 135, 1);
                        }
                        catch (AssertionError failure) {
                            if ("1".equals(System.getenv("PLAYBACK_TEST_SUBTITLE_THREAD_TRACE")) && traceStarted.compareAndSet(false, true)) {
                                try {
                                    System.load(new File(directory, "libsubtitle_thread_trace.so").getAbsolutePath());
                                    System.err.println("SUBTITLE_TIMEOUT_THREAD_TRACE=" + dumpThreads(directory));
                                } catch (Throwable traceFailure) {
                                    System.err.println("SUBTITLE_TIMEOUT_THREAD_TRACE_ERROR=" + traceFailure);
                                }
                            }
                            throw failure;
                        }
                        finally {
                            selectionFinished.countDown();
                            if (pendingTrace != null) pendingTrace.join(5000);
                        }
                        check(selection[3] == initialTrack, "embedded subtitle selection confirmed, actual=" + selection[3]);
                    }
                    String formalText = System.getenv("PLAYBACK_TEST_FORMAL_TEXT");
                    if (formalText != null) {
                        awaitFallbackSubtitle(s, "Second long");
                        System.out.println("NETWORK_LONG_CUE_SECOND_TRACK result=PASS");
                        if ("baseline".equals(formalText)) {
                            System.out.println("NETWORK_FORMAL_TEXT baseline result=PASS");
                            return;
                        }
                        s.subtitleNoticeEvents.clear();
                        seekDirect(s, h, 6000, 193);
                        awaitFallbackSubtitle(s, "");
                        check(formalNotice(s, 0, 6_000_000_000L, 7_000_000_000L),
                            "strong-origin gap confirmed before changing source identity");
                        System.out.println("NETWORK_FORMAL_GAP_CONFIRMED result=PASS");
                        s.subtitleNoticeEvents.clear();
                        String formalInterrupt = System.getenv("PLAYBACK_TEST_FORMAL_INTERRUPT");
                        if (formalInterrupt != null) {
                            networkControl(base, "text-block");
                            try {
                                seekDirect(s, h, 220000, 194);
                                long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                                while (!textControlFlag(base, "text-long-pending") && System.nanoTime() < pendingDeadline) {
                                    errors(s, 1); Thread.sleep(40);
                                }
                                check(textControlFlag(base, "text-long-pending"), "formal subtitle response is blocked");
                                long started = System.nanoTime();
                                s.subtitleHistory.clear();
                                if ("rejected".equals(formalInterrupt)) {
                                    check(s.nativeSelectSubtitle(h, 1, 196, 63), "invalid subtitle selection enqueued");
                                    check(s.await(20, 196, 1)[3] == -2, "invalid subtitle selection rejected");
                                    check(textControlFlag(base, "text-long-pending"), "rejected selection must retain the valid request");
                                    networkControl(base, "text-unblock");
                                    awaitFallbackSubtitle(s, "Second long");
                                    check(formalNotice(s, 0, 220_000_000_000L, 221_000_000_000L),
                                        "valid current subtitle clears notice after rejected selection");
                                    System.out.println("NETWORK_FORMAL_INTERRUPT rejected result=PASS");
                                    System.out.println("NETWORK_FORMAL_TEXT strong result=PASS interrupted=1");
                                    System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS formal_interrupt=1");
                                    return;
                                }
                                if ("release".equals(formalInterrupt)) {
                                    release(s, h, generation); released = true;
                                } else if ("stop".equals(formalInterrupt)) {
                                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                                } else if ("load".equals(formalInterrupt)) {
                                    int beforeNew = output.nonblack.get();
                                    open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                                    generation = 2; s.await(1, PAUSED, generation); output.pictureAfter(beforeNew);
                                } else if ("seek".equals(formalInterrupt)) {
                                    seekDirect(s, h, 4000, 195);
                                } else throw new AssertionError("unknown formal interruption: " + formalInterrupt);
                                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                                if ("stop".equals(formalInterrupt)) check(elapsed < 3000, "stop waited for blocked subtitle: " + elapsed);
                                long cancelledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                                while (!textControlFlag(base, "text-long-cancelled") && System.nanoTime() < cancelledDeadline)
                                    Thread.sleep(40);
                                check(textControlFlag(base, "text-long-cancelled"), "formal interruption cancels old text connection");
                                networkControl(base, "text-unblock");
                                if ("seek".equals(formalInterrupt)) awaitFallbackSubtitle(s, "Second short");
                                else check("".equals(s.subtitle), "interrupted playback must not show the old subtitle");
                                Thread.sleep(300);
                                for (String event : s.subtitleHistory)
                                    check(!event.contains("Second long"), "obsolete subtitle reached the interrupted session");
                                System.out.println("NETWORK_FORMAL_INTERRUPT " + formalInterrupt + " result=PASS elapsed_ms=" + elapsed);
                                System.out.println("NETWORK_FORMAL_TEXT strong result=PASS interrupted=1");
                                System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS formal_interrupt=1");
                                return;
                            } finally { networkControl(base, "text-unblock"); }
                        }
                        if ("weak".equals(formalText)) networkControl(base, "text-weak");
                        long frame = seekDirect(s, h, 220000, 194);
                        if ("weak".equals(formalText)) {
                            check(formalNotice(s, 1, 220_000_000_000L, 221_000_000_000L),
                                "untrusted current subtitle reports a notice for the actual frame");
                            check("".equals(s.subtitle), "weak origin must not restore stale subtitle");
                            command(s, h, 1, 0, 0, -1);
                            awaitFallbackSubtitle(s, "Second next");
                            check(formalNotice(s, 0, 225_000_000_000L, 235_000_000_000L),
                                "later actual subtitle clears the notice");
                        } else {
                            awaitFallbackSubtitle(s, "Second long");
                            check(formalNotice(s, 0, 220_000_000_000L, 221_000_000_000L),
                                "confirmed current subtitle clears any notice");
                        }
                        System.out.println("NETWORK_FORMAL_TEXT " + formalText + " result=PASS frame=" + frame);
                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS formal=1");
                        return;
                    }
                    if ("1".equals(System.getenv("PLAYBACK_TEST_TEXT_ORIGIN"))) {
                        long[] origin = s.testTextOriginEvents.poll(6, TimeUnit.SECONDS);
                        long expectedTotal = Long.parseLong(System.getenv().getOrDefault("PLAYBACK_TEST_TEXT_EXPECTED_TOTAL", "37960302"));
                        check(origin != null && origin[0] == 1 && origin[1] == expectedTotal,
                            "source identity uses actual main-pipeline HTTP response");
                        System.out.println("NETWORK_TEXT_ORIGIN result=PASS");
                    }
                    if (!surfaceExternal && "1".equals(System.getenv("PLAYBACK_TEST_TEXT_INDEX_CAPTURE"))) {
                        long[] index = s.testTextIndexEvents.poll(6, TimeUnit.SECONDS);
                        long expectedOffset = Long.parseLong(System.getenv().getOrDefault("PLAYBACK_TEST_TEXT_EXPECTED_OFFSET", secondSubtitle ? "793008" : "792996"));
                        long expectedSize = Long.parseLong(System.getenv().getOrDefault("PLAYBACK_TEST_TEXT_EXPECTED_SIZE", secondSubtitle ? "13" : "12"));
                        check(index != null && index[0] == 1 &&
                            index[1] == expectedOffset && index[2] == expectedSize,
                            "selected stream text index matches independent long-cue reference");
                        System.out.println("NETWORK_TEXT_INDEX_SELECTED result=PASS");
                    }
                    if ("1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_SELECTION_CONTROL"))) {
                        boolean externalControl = surfaceExternal;
                        long cueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                        while (!externalControl && !"Second long".equals(s.subtitle) && System.nanoTime() < cueDeadline) {
                            check(!"First long".equals(s.subtitle), "first subtitle must not appear after second selection");
                            errors(s, 1);
                            Thread.sleep(40);
                        }
                        check(s.nativeCapture(h, 1, 139), "capture frame for long cue selection admitted");
                        NativeSession.Capture selectionFrame = s.captures.poll(3, TimeUnit.SECONDS);
                        check(selectionFrame != null && selectionFrame.position >= 8_000_000_000L,
                            "video actually reached long cue; frame=" + (selectionFrame == null ? "missing" : selectionFrame.position));
                        if (!externalControl) {
                            check("Second long".equals(s.subtitle), "second long cue appears on the actual video frame at " + selectionFrame.position);
                            System.out.println("NETWORK_LONG_CUE_SECOND_TRACK result=PASS");
                        }
                        if ("1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_AFTER_SEEK"))) {
                            if ("1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_EXTERNAL"))) {
                                command(s, h, 2, 0, 0, -1);
                                check(s.nativeAddSubtitle(h, 1, 161, "External".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                    fallbackSubtitles()), "external subtitle admitted");
                                check(s.await(20, 161, 1)[3] == 64, "external subtitle confirmed");
                                check(s.nativeSelectSubtitle(h, 1, 162, 64), "reselect external subtitle admitted");
                                check(s.await(20, 162, 1)[3] == 64, "external subtitle reselected");
                                awaitFallbackSubtitle(s, "Before fallback");
                                check(s.nativeCapture(h, 1, 163), "capture external subtitle before reattachment");
                                NativeSession.Capture beforeFrame = s.captures.poll(3, TimeUnit.SECONDS);
                                check(beforeFrame != null && beforeFrame.position >= 8_000_000_000L && beforeFrame.position < 15_000_000_000L,
                                    "external subtitle starts on its actual frame");
                                int beforeExternalOutput = output.nonblack.get();
                                s.events.clear();
                                check(s.nativeSurface(h, null), "detach external output admitted");
                                s.await(17, -1, 1); // Surface handling publishes the cleared audio catalog after detachment.
                                check(s.nativeSurface(h, output.reader.getSurface()), "reattach external output admitted");
                                try { output.pictureAfter(beforeExternalOutput); }
                                catch (AssertionError original) {
                                    if ("1".equals(System.getenv("PLAYBACK_TEST_OBSERVE_LATE_SURFACE"))) {
                                        long started = System.nanoTime();
                                        long deadline = started + TimeUnit.SECONDS.toNanos(20);
                                        while (output.nonblack.get() <= beforeExternalOutput && System.nanoTime() < deadline)
                                            Thread.sleep(40);
                                        System.out.println("LATE_SURFACE observed=" + (output.nonblack.get() > beforeExternalOutput) +
                                            " after_original_deadline_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                                    }
                                    throw original; // Keep the original output deadline and failure.
                                }
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                                boolean actualFrameControl = "1".equals(System.getenv("PLAYBACK_TEST_EXTERNAL_ACTUAL_FRAME"));
                                NativeSession.Capture afterFrame = null;
                                while (System.nanoTime() < deadline) {
                                    errors(s, 1);
                                    check(s.nativeCapture(h, 1, 164), "capture external subtitle after reattachment");
                                    afterFrame = s.captures.poll(1, TimeUnit.SECONDS);
                                    if (afterFrame != null && (actualFrameControl ?
                                        afterFrame.position >= 8_000_000_000L && afterFrame.position < 15_000_000_000L :
                                        Math.abs(afterFrame.position - beforeFrame.position) < 90_000_000L)) break;
                                    Thread.sleep(40);
                                }
                                check(afterFrame != null && (actualFrameControl ?
                                      afterFrame.position >= 8_000_000_000L && afterFrame.position < 15_000_000_000L :
                                      Math.abs(afterFrame.position - beforeFrame.position) < 90_000_000L),
                                    "external subtitle reattachment retains the video frame: before=" + beforeFrame.position +
                                    " after=" + (afterFrame == null ? "missing" : afterFrame.position + " / " + afterFrame.detail));
                                awaitFallbackSubtitle(s, "Before fallback");
                                if (actualFrameControl) System.out.println("NETWORK_TEXT_EXTERNAL_ACTUAL_FRAME before=" + beforeFrame.position +
                                    " after=" + afterFrame.position + " (exact retention not asserted)");
                                System.out.println("NETWORK_TEXT_SURFACE_EXTERNAL result=PASS");
                                System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS external_surface=1");
                                return;
                            }
                            if ("1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_AT_START"))) {
                                command(s, h, 2, 0, 0, -1);
                                seekDirect(s, h, 0, 159);
                                awaitFallbackSubtitle(s, "");
                                s.testWrongSubtitleObserved = false;
                                s.testWatchWrongSubtitle = true;
                                int beforeStartOutput = output.nonblack.get();
                                s.events.clear();
                                check(s.nativeSurface(h, null), "detach output at start admitted");
                                s.await(17, -1, 1);
                                check(s.nativeSurface(h, output.reader.getSurface()), "reattach output at start admitted");
                                output.pictureAfter(beforeStartOutput);
                                command(s, h, 1, 0, 0, -1);
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                                while (!"Second short".equals(s.subtitle) && System.nanoTime() < deadline) {
                                    errors(s, 1); Thread.sleep(40);
                                }
                                check("Second short".equals(s.subtitle) && !s.testWrongSubtitleObserved,
                                    "reattachment at start must retain second-track subtitles: " + s.subtitle);
                                check(s.nativeCapture(h, 1, 160), "capture selected subtitle at start");
                                NativeSession.Capture frame = s.captures.poll(3, TimeUnit.SECONDS);
                                check(frame != null && frame.position >= 3_000_000_000L && frame.position < 5_000_000_000L,
                                    "selected subtitle after start must match video frame");
                                System.out.println("NETWORK_TEXT_SURFACE_START result=PASS");
                                System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS surface_at_start=1");
                                return;
                            }
                            if ("1".equals(System.getenv("PLAYBACK_TEST_TEXT_WEAK_AFTER_SELECTION")))
                                networkControl(base, "text-weak");
                            boolean playingSeek = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_PLAYING_SEEK"));
                            // A buffering pipeline can already be PAUSED and therefore emit
                            // no new PAUSED transition; FIFO orders this before the scrub.
                            if (!playingSeek) command(s, h, 2, 0, 0, -1);
                            boolean direct = "1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_DIRECT_SEEK"));
                            boolean shortCue = "1".equals(System.getenv("PLAYBACK_TEST_SHORT_CUE"));
                            boolean baselineNext = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BASELINE_NEXT"));
                            if ("1".equals(System.getenv("PLAYBACK_TEST_BOUNDED_SPARSE_CONTROL")) &&
                                "1".equals(System.getenv("PLAYBACK_TEST_SELECTOR_TRACE_LATE")))
                                check(s.nativeTestDemuxTrace(h), "enable selector diagnostics before bounded seek");
                            if (direct) seekDirect(s, h, baselineNext ? 6000 : shortCue ? 4000 : 3000, 143);
                            else seek(s, h, 1, 143, baselineNext ? 6000 : shortCue ? 4000 : 3000);
                            if (shortCue && !baselineNext) {
                                awaitFallbackSubtitle(s, "Second short");
                                boolean blankStatus = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BLANK_STATUS"));
                                if (blankStatus) s.testTextStatusEvents.clear();
                                if (direct) seekDirect(s, h, 6000, 146); else seek(s, h, 1, 146, 6000);
                                if (blankStatus) {
                                    check(textStatus(s, 0, 6_000_000_000L, 7_000_000_000L),
                                        "empty tx3g sample must resolve status at the actual frame");
                                    System.out.println("NETWORK_BLANK_TEXT_STATUS result=PASS");
                                }
                            }
                            awaitFallbackSubtitle(s, "");
                            long beforeCue = s.subtitleEvents;
                            s.testWrongSubtitleObserved = false;
                            s.testWatchWrongSubtitle = true;
                            boolean rejectedSelection = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_REJECTED_SELECTION"));
                            boolean replaceBlocked = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BLOCKED_REPLACE"));
                            boolean loadBlocked = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BLOCKED_LOAD"));
                            boolean releaseBlocked = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BLOCKED_RELEASE"));
                            boolean invalidatedOrigin = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_INVALIDATE_ORIGIN"));
                            boolean surfaceDetach = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_DETACH"));
                            boolean surfaceWeak = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_WEAK"));
                            boolean surfaceNext = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_NEXT"));
                            boolean surfaceUnconfirmed = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_NO_CONFIRM"));
                            if (rejectedSelection || replaceBlocked || loadBlocked || releaseBlocked || invalidatedOrigin || surfaceDetach || "1".equals(System.getenv("PLAYBACK_TEST_TEXT_BLOCKED_CANCEL"))) {
                                networkControl(base, "text-block");
                                try {
                                    seekDirect(s, h, 220000, 144);
                                    long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                                    while (!((surfaceDetach || loadBlocked || releaseBlocked) ? textControlFlag(base, "text-long-pending") : textRequestPending(base)) && System.nanoTime() < pendingDeadline) {
                                        errors(s, 1); Thread.sleep(40);
                                    }
                                    check((surfaceDetach || loadBlocked || releaseBlocked) ? textControlFlag(base, "text-long-pending") : textRequestPending(base),
                                        "independent text response is blocked");
                                    if (releaseBlocked) {
                                        long started = System.nanoTime();
                                        release(s, h, generation);
                                        released = true;
                                        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                                        long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                                        while (!textControlFlag(base, "text-long-cancelled") && System.nanoTime() < cancelDeadline)
                                            Thread.sleep(40);
                                        check(textControlFlag(base, "text-long-cancelled"), "released session cancels the text connection");
                                        check("".equals(s.subtitle), "released source must clear its subtitle");
                                        System.out.println("NETWORK_TEXT_BLOCKED_RELEASE result=PASS elapsed_ms=" + elapsed);
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS blocked_release=1");
                                        return;
                                    }
                                    if (loadBlocked) {
                                        s.subtitleHistory.clear();
                                        int beforeNew = output.nonblack.get();
                                        open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                                        generation = 2;
                                        s.await(1, PAUSED, generation); output.pictureAfter(beforeNew);
                                        long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                                        while (!textControlFlag(base, "text-long-cancelled") && System.nanoTime() < cancelDeadline)
                                            Thread.sleep(40);
                                        check(textControlFlag(base, "text-long-cancelled"), "source replacement cancels old text connection");
                                        networkControl(base, "text-unblock");
                                        Thread.sleep(1000); errors(s, generation);
                                        for (String event : s.subtitleHistory)
                                            check(event.endsWith("\t"), "old subtitle reached the new source: " + event);
                                        check("".equals(s.subtitle), "new source must not display the old cue");
                                        System.out.println("NETWORK_TEXT_BLOCKED_LOAD result=PASS");
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS blocked_load=1");
                                        return;
                                    }
                                    if (surfaceDetach) {
                                        if (surfaceWeak || surfaceUnconfirmed) {
                                            s.testTextStatusEvents.clear();
                                        }
                                        if (surfaceWeak) {
                                            networkControl(base, "text-weak");
                                        }
                                        check(s.nativeSurface(h, null), "detach output admitted");
                                        long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                                        while (!textControlFlag(base, "text-long-cancelled") && System.nanoTime() < cancelDeadline) {
                                            errors(s, 1); Thread.sleep(40);
                                        }
                                        check(textControlFlag(base, "text-long-cancelled"),
                                            "detaching output must cancel the pending subtitle request");
                                        networkControl(base, "text-unblock");
                                        Thread.sleep(300);
                                        check("".equals(s.subtitle) && !s.testWrongSubtitleObserved,
                                            "detached output must not receive an old subtitle");
                                        boolean rejectedDetachedSeek = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_SURFACE_REJECTED_SEEK"));
                                        if (rejectedDetachedSeek) {
                                            s.events.clear();
                                            command(s, h, 4, 6000, 1, -1);
                                            boolean rejected = false;
                                            long rejectionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                                            while (System.nanoTime() < rejectionDeadline) {
                                                long[] event = s.events.poll(50, TimeUnit.MILLISECONDS);
                                                if (event == null) continue;
                                                if (event[1] == 9 && event[2] == 6) { rejected = true; break; }
                                                check(event[1] != 8 && event[1] != 9, "unexpected event during detached seek: " + event[2]);
                                            }
                                            check(rejected, "seek while detached must be rejected before reattachment");
                                        }
                                        int beforeReattach = output.nonblack.get();
                                        check(s.nativeSurface(h, output.reader.getSurface()), "reattach output admitted");
                                        output.pictureAfter(beforeReattach);
                                        // The first reattached image may precede the asynchronous restore seek.
                                        // Apply the same target-frame deadline and tolerance as seekDirect.
                                        long frameDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                                        NativeSession.Capture restoredFrame = null;
                                        while (System.nanoTime() < frameDeadline) {
                                            errors(s, 1);
                                            check(s.nativeCapture(h, 1, 156), "capture after output reattachment admitted");
                                            restoredFrame = s.captures.poll(1, TimeUnit.SECONDS);
                                            if (restoredFrame != null && Math.abs(restoredFrame.position - 220_000_000_000L) < 90_000_000L) break;
                                            Thread.sleep(40);
                                        }
                                        check(restoredFrame != null && Math.abs(restoredFrame.position - 220_000_000_000L) < 90_000_000L,
                                            "reattachment must restore the current video position: " +
                                            (restoredFrame == null ? "missing" : restoredFrame.position + " / " + restoredFrame.detail));
                                        if (surfaceUnconfirmed) {
                                            check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L),
                                                "unconfirmed reattached track must report unknown at the output frame");
                                            check("".equals(s.subtitle) && !s.testWrongSubtitleObserved,
                                                "unconfirmed reattached track must not emit stale subtitles");
                                            check(s.nativeSelectSubtitle(h, 1, 158, -1), "disable unconfirmed subtitle admitted");
                                            check(s.await(20, 158, 1)[3] == -1, "disable unconfirmed subtitle confirmed");
                                            check(textStatus(s, 0, -1, 0), "disabling an unconfirmed subtitle clears unknown");
                                            System.out.println("NETWORK_TEXT_SURFACE_UNCONFIRMED result=PASS");
                                        } else if (surfaceWeak) {
                                            check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L),
                                                "weak reattachment must report the current subtitle as unknown");
                                            check("".equals(s.subtitle), "weak reattachment must not display old text");
                                        } else awaitFallbackSubtitle(s, "Second long");
                                        if (rejectedDetachedSeek) System.out.println("NETWORK_TEXT_SURFACE_REJECTED_SEEK result=PASS");
                                        if (surfaceWeak || surfaceNext) {
                                            command(s, h, 1, 0, 0, -1);
                                            long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                                            while (!"Second next".equals(s.subtitle) && System.nanoTime() < nextDeadline) {
                                                errors(s, 1); Thread.sleep(40);
                                            }
                                            check("Second next".equals(s.subtitle), "selected next subtitle after weak reattachment");
                                            check(s.nativeCapture(h, 1, 157), "capture next subtitle after reattachment");
                                            NativeSession.Capture nextFrame = s.captures.poll(3, TimeUnit.SECONDS);
                                            check(nextFrame != null && nextFrame.position >= 225_000_000_000L && nextFrame.position < 235_000_000_000L,
                                                "later subtitle must match its actual output frame");
                                            if (surfaceWeak) {
                                                check(textStatus(s, 0, 225_000_000_000L, 235_000_000_000L),
                                                    "later subtitle clears the unknown status");
                                                System.out.println("NETWORK_TEXT_SURFACE_WEAK result=PASS");
                                            } else System.out.println("NETWORK_TEXT_SURFACE_NEXT result=PASS");
                                        }
                                        check(!s.testWrongSubtitleObserved, "reattachment must keep the selected subtitle track");
                                        System.out.println("NETWORK_TEXT_SURFACE_DETACH result=PASS");
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS surface_detach=1");
                                        return;
                                    }
                                    if (invalidatedOrigin) {
                                        s.testTextStatusEvents.clear();
                                        check(s.nativeTestInvalidateTextOrigin(h), "origin invalidation admitted");
                                        check(s.testTextInvalidatedEvents.poll(3, TimeUnit.SECONDS) != null,
                                            "origin invalidation reached control thread");
                                        networkControl(base, "text-unblock");
                                        Thread.sleep(1000); errors(s, 1);
                                        check("".equals(s.subtitle), "invalidated origin must not inject the pending cue: " + s.subtitle);
                                        check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L),
                                            "invalidated origin must report the current cue as unknown");
                                        System.out.println("NETWORK_TEXT_ORIGIN_INVALIDATED result=PASS");
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS origin_invalidated=1");
                                        return;
                                    }
                                    if (replaceBlocked) {
                                        // The optional short-cue fixture has text at 3–5s;
                                        // use its independently verified 5–8s blank interval.
                                        seekDirect(s, h, shortCue ? 6000 : 3000, 148);
                                        networkControl(base, "text-unblock");
                                        Thread.sleep(500); errors(s, 1);
                                        check("".equals(s.subtitle) && !s.testWrongSubtitleObserved,
                                            "old cue must not appear after replacing its seek with a gap");
                                        seekDirect(s, h, 220000, 149);
                                        awaitFallbackSubtitle(s, "Second long");
                                        check(!s.testWrongSubtitleObserved, "replacement must retain selected subtitle track");
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS blocked_replace=1");
                                        return;
                                    }
                                    if (rejectedSelection) {
                                        check(s.nativeSelectSubtitle(h, 1, 147, 63), "invalid subtitle selection enqueued");
                                        check(s.await(20, 147, 1)[3] == -2, "invalid subtitle selection rejected");
                                        check(textRequestPending(base), "rejected selection must not cancel pending cue");
                                        networkControl(base, "text-unblock");
                                        awaitFallbackSubtitle(s, "Second long");
                                        check(!s.testWrongSubtitleObserved, "rejected selection must not show another track");
                                        System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS rejected_selection=1");
                                        return;
                                    }
                                    long stopStart = System.nanoTime();
                                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
                                    check(elapsedMs < 3000, "stop must not wait for stalled text response: " + elapsedMs);
                                    Thread.sleep(300);
                                    check("".equals(s.subtitle) && !s.testWrongSubtitleObserved,
                                        "stopped playback must not display a late subtitle");
                                    System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS blocked_cancel_ms=" + elapsedMs);
                                    return;
                                } finally { networkControl(base, "text-unblock"); }
                            }
                            boolean textStatus = "1".equals(System.getenv("PLAYBACK_TEST_TEXT_STATUS"));
                            if (textStatus) s.testTextStatusEvents.clear();
                            long actual = direct ? seekDirect(s, h, 220000, 144) : seek(s, h, 1, 144, 220000);
                            boolean uncacheable = "1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_WEAK_ORIGIN")) ||
                                "1".equals(System.getenv("PLAYBACK_TEST_TEXT_WEAK_AFTER_SELECTION")) ||
                                ("1".equals(System.getenv("PLAYBACK_TEST_BOUNDED_SPARSE_CONTROL")) &&
                                 !"1".equals(System.getenv("PLAYBACK_TEST_TEXT_DIRECT_RESTORE")) &&
                                 !"1".equals(System.getenv("PLAYBACK_TEST_TEXT_SCRUB_RESTORE"))) ||
                                "1".equals(System.getenv("PLAYBACK_TEST_TEXT_RESPONSE_CHANGED")) ||
                                ("1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_RANGE_IGNORED")) &&
                                 !"1".equals(System.getenv("PLAYBACK_TEST_TEXT_LINEAR")));
                            if (uncacheable) {
                                Thread.sleep(1000); errors(s, 1);
                                check("".equals(s.subtitle), "untrusted source must not restore a stale subtitle");
                                if (textStatus) {
                                    check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L),
                                        "weak-origin current subtitle must be reported as unknown at the actual frame");
                                }
                            } else {
                                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                                while ((s.subtitleEvents <= beforeCue || !"Second long".equals(s.subtitle)) &&
                                       System.nanoTime() < until) { errors(s, 1); Thread.sleep(40); }
                                check(s.subtitleEvents > beforeCue && "Second long".equals(s.subtitle),
                                    "new second-track current cue after seek at actual frame=" + actual + " subtitle=" + s.subtitle);
                            }
                            check(!s.testWrongSubtitleObserved, "first track must not appear during selected-track seek");
                            Thread.sleep(400);
                            check(s.nativeCapture(h, 1, 145), "capture after paused seek admitted");
                            NativeSession.Capture held = s.captures.poll(3, TimeUnit.SECONDS);
                            if (playingSeek) {
                                check(held != null && held.position > actual && held.position < actual + 2_000_000_000L,
                                    "playing seek must keep advancing after the target frame");
                            } else {
                                check(held != null && Math.abs(held.position - actual) < 90_000_000L,
                                    "paused seek must hold the target frame");
                            }
                            if ("1".equals(System.getenv("PLAYBACK_TEST_TEXT_NEXT_CUE"))) {
                                check(uncacheable && !playingSeek, "next cue control requires paused weak-origin seek");
                                command(s, h, 1, 0, 0, -1);
                                long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                                while (!"Second next".equals(s.subtitle) && System.nanoTime() < nextDeadline) {
                                    check(!"First next".equals(s.subtitle), "later cue must use the selected track");
                                    errors(s, 1);
                                    Thread.sleep(40);
                                }
                                check("Second next".equals(s.subtitle), "later selected-track cue must appear after weak-origin seek: " + s.subtitle);
                                check(s.nativeCapture(h, 1, 150), "capture next cue frame admitted");
                                NativeSession.Capture nextFrame = s.captures.poll(3, TimeUnit.SECONDS);
                                check(nextFrame != null && nextFrame.position >= 225_000_000_000L && nextFrame.position < 235_000_000_000L,
                                    "later subtitle must correspond to actual video frame");
                                if (textStatus) {
                                    check(textStatus(s, 0, 225_000_000_000L, 235_000_000_000L),
                                        "unknown status must clear when the next subtitle is visible");
                                    if (!baselineNext) {
                                    command(s, h, 2, 0, 0, -1);
                                    s.testTextStatusEvents.clear();
                                    seekDirect(s, h, 240000, 155); awaitFallbackSubtitle(s, "");
                                    check(textStatus(s, 0, 240_000_000_000L, 241_000_000_000L),
                                        "known empty interval must be reported as resolved at its actual frame");
                                    Thread.sleep(200);
                                    long[] emptyStatus;
                                    while ((emptyStatus = s.testTextStatusEvents.poll()) != null)
                                        check(emptyStatus[1] != 1 || emptyStatus[2] < 240_000_000_000L || emptyStatus[2] >= 241_000_000_000L,
                                            "known empty interval must not report unknown");
                                    seekDirect(s, h, 220000, 151);
                                    check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L), "second unknown status");
                                    seekDirect(s, h, 4000, 152); awaitFallbackSubtitle(s, "Second short");
                                    check(textStatus(s, 0, 4_000_000_000L, 5_000_000_000L),
                                        "new seek with a visible cue must clear the old unknown status");
                                    s.testTextStatusEvents.clear();
                                    seekDirect(s, h, 220000, 153);
                                    check(textStatus(s, 1, 220_000_000_000L, 221_000_000_000L), "unknown before disabling subtitles");
                                    check(s.nativeSelectSubtitle(h, 1, 154, -1), "disable subtitle admitted");
                                    check(s.await(20, 154, 1)[3] == -1, "disable subtitle confirmed");
                                    check(textStatus(s, 0, -1, 0), "disabling subtitles must clear the unknown status");
                                    }
                                    System.out.println("NETWORK_WEAK_ORIGIN_STATUS result=PASS");
                                }
                                System.out.println("NETWORK_WEAK_ORIGIN_NEXT_CUE result=PASS frame_ns=" + nextFrame.position);
                            }
                            s.testWatchWrongSubtitle = false;
                            System.out.println("NETWORK_LONG_CUE_AFTER_SEEK result=PASS frame_ns=" + actual +
                                " negative_control=" + uncacheable + " direct=" + direct + " playing=" + playingSeek);
                        }
                        return;
                    }
                    boolean longVideoControl = "1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_VIDEO_CONTROL"));
                    if (longVideoControl) {
                        check(longSubtitle, "video-only control requires long subtitle fixture");
                        seek(s, h, 1, 136, 220000);
                        System.out.println("NETWORK_LONG_CUE_VIDEO_ONLY result=PASS subtitle_not_checked=1");
                        return;
                    }
                    awaitFallbackSubtitle(s, longSubtitle ? (secondSubtitle ? "Second long" : "First long") : secondSubtitle ? "Second before" : "First before");
                    if ("1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_NO_FAULT_CONTROL"))) {
                        seek(s, h, 1, 136, longSubtitle ? 220000 : 16000);
                        awaitFallbackSubtitle(s, longSubtitle ? (secondSubtitle ? "Second long" : "First long") :
                            (secondSubtitle ? "Second after" : "First after"));
                        int switchedTrack = secondSubtitle ? 0 : 1;
                        System.out.println("SUBTITLE_SELECT_REQUEST id=137 track=" + switchedTrack + " elapsed_ns=" + System.nanoTime());
                        check(s.nativeSelectSubtitle(h, 1, 137, switchedTrack), "control subtitle switch admitted");
                        check(s.await(20, 137, 1)[3] == switchedTrack, "control subtitle switch confirmed");
                        awaitFallbackSubtitle(s, longSubtitle ? (secondSubtitle ? "First long" : "Second long") :
                            (secondSubtitle ? "First after" : "Second after"));
                        System.out.println("NETWORK_CACHE_EMBEDDED_NO_FAULT result=PASS");
                        return;
                    }
                }
                Thread.sleep(2200);
                check(s.nativeCapture(h, 1, 126), "capture pre-failure frame admitted");
                NativeSession.Capture beforeFailure = s.captures.poll(2, TimeUnit.SECONDS);
                check(beforeFailure != null && beforeFailure.position >= 0, "current frame before injected cache failure");
                boolean weakFormalFallback = "1".equals(System.getenv("PLAYBACK_TEST_FORMAL_FALLBACK_WEAK"));
                if ("1".equals(System.getenv("PLAYBACK_TEST_FORMAL_FALLBACK"))) {
                    networkControl(base, "mark-return");
                    if (weakFormalFallback) networkControl(base, "text-weak");
                }
                check(s.nativeTestCacheFail(h), "inject test-only cache failure");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                while (!s.testCacheFallbackStarted && System.nanoTime() < deadline) { errors(s, 1); Thread.sleep(10); }
                check(s.testCacheFallbackStarted, "playback fallback reached test gate");
                long subtitleEventsAtRecovery = s.subtitleEvents;
                if (embeddedFallback && secondSubtitle) s.testWatchWrongSubtitle = true;
                NativeSession.AudioCatalog beforeRecoveryCatalog = s.latestAudioCatalog;
                if ("play-rate-pause".equals(interruption)) {
                    int playingBefore = s.testPlayingEvents;
                    s.testRateEvents.clear();
                    command(s, h, 5, 0, 2, -1);
                    long[] queuedRate = s.testPendingRateEvents.poll(3, TimeUnit.SECONDS);
                    check(queuedRate != null && queuedRate[0] == 1 && queuedRate[1] == 2000,
                        "rate queued before pause");
                    command(s, h, 2, 0, 0, -1);
                    Thread.sleep(100);
                    errors(s, 1);
                    check(s.testRateEvents.isEmpty(), "rate must wait during held recovery");
                    check(s.nativeTestCacheContinue(h), "continue paused rate recovery");
                    cacheEvents(s, 9);
                    s.await(1, PAUSED, 1);
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    long[] rate = null;
                    while (rate == null && System.nanoTime() < until)
                        rate = s.testRateEvents.poll(50, TimeUnit.MILLISECONDS);
                    check(rate != null && rate[0] == 1 && rate[1] == 2000, "paused recovery must apply latest rate");
                    Thread.sleep(300);
                    check(s.testPlayingEvents == playingBefore, "pending rate must not resume a paused player");
                    errors(s, 1);
                    if (audioFallback) {
                        command(s, h, 1, 0, 0, -1);
                        s.await(1, PLAYING, 1);
                        long trackDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        boolean restored = false;
                        while (System.nanoTime() < trackDeadline && !restored) {
                            NativeSession.AudioCatalog catalog = s.latestAudioCatalog;
                            restored = catalog != null && catalog != beforeRecoveryCatalog &&
                                catalog.generation == 1 && catalog.selected == 1;
                            if (!restored) Thread.sleep(100);
                        }
                        check(restored, "second audio track must resume after paused recovery");
                        recordFallbackAudio(s, h, directory);
                        System.out.println("NETWORK_CACHE_AUDIO_PAUSE result=PASS");
                    }
                    System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS");
                    return;
                }
                if ("play-rate-stop".equals(interruption) || "play-rate-load".equals(interruption)) {
                    s.testRateEvents.clear();
                    command(s, h, 5, 0, 2, -1);
                    long[] queuedRate = s.testPendingRateEvents.poll(3, TimeUnit.SECONDS);
                    check(queuedRate != null && queuedRate[0] == 1 && queuedRate[1] == 2000,
                        "rate queued before stop or new source");
                    errors(s, 1);
                    check(s.testRateEvents.isEmpty(), "rate must remain pending during held recovery");
                    if ("play-rate-stop".equals(interruption)) {
                        command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    } else {
                        int beforeNew = output.nonblack.get();
                        open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                        generation = 2;
                        s.await(1, PAUSED, 2); output.pictureAfter(beforeNew);
                    }
                    Thread.sleep(300);
                    check(s.testRateEvents.stream().noneMatch(rate -> rate[0] == 1),
                        "stop or new source must cancel the old pending rate");
                    errors(s, generation);
                    check(!s.testCacheFallbackDone, "cancelled recovery must not complete");
                    System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS");
                    return;
                }
                if (replaceRate) {
                    s.testRateEvents.clear();
                    command(s, h, 5, 0, 0.5, -1);
                    long[] firstRate = s.testPendingRateEvents.poll(3, TimeUnit.SECONDS);
                    check(firstRate != null && firstRate[0] == 1 && firstRate[1] == 500,
                        "first rate was queued by control thread");
                    check(s.testRateEvents.isEmpty(), "first rate must remain pending at the recovery gate");
                    command(s, h, 5, 0, 2, -1);
                    long[] newestRate = s.testPendingRateEvents.poll(3, TimeUnit.SECONDS);
                    check(newestRate != null && newestRate[0] == 1 && newestRate[1] == 2000,
                        "latest rate replaced the first pending request");
                    long[] pending;
                    while ((pending = s.events.poll()) != null)
                        if (pending[0] == 1) check(pending[1] != 8 && pending[1] != 9 && pending[1] != 5,
                            "recovery must not apply or reject a rate while held");
                }
                if (lateSeek) {
                    check(s.nativeTestCacheContinue(h), "release recovery until loop seek dispatch");
                    long loopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                    while (!s.testCacheLoopSeekDispatched && System.nanoTime() < loopDeadline) { errors(s, 1); Thread.sleep(10); }
                    check(s.testCacheLoopSeekDispatched, "loop seek dispatched before replacement");
                }
                if (leaveLoop) { command(s, h, 4, 40000, 1, -1); s.await(14, -1, 1); }
                long releasedRecoveryAt = System.nanoTime();
                check(s.nativeTestCacheContinue(h), "release playback recovery gate");
                try {
                    if ("1".equals(System.getenv("PLAYBACK_TEST_AUDIO_SLOW_WAIT")))
                        slowCacheEvents(s, 9, releasedRecoveryAt);
                    else cacheEvents(s, 9); // Test-injected StorageIo; no physical I/O failure claimed.
                } catch (AssertionError original) {
                    // Preserve the original failure; only observe whether the
                    // already-running recovery finishes shortly afterwards.
                    Thread.sleep(4000);
                    System.err.println("CACHE_FALLBACK_LATE_DIAGNOSTIC done=" + s.testCacheFallbackDone);
                    throw original;
                }
                if (replaceRate) s.await(5, 2000, 1);
                if (!audioFallback && !subtitleFallback && !embeddedFallback) s.await(1, PLAYING, 1);
                if (audioFallback || subtitleFallback || embeddedFallback) {
                    // A pre-failure PLAYING event may still be in the common queue.
                    // Require a new transition after the fallback-done callback.
                    long playingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    while (s.testPlayingEvents <= s.testPlayingEventsAtCacheFallbackDone && System.nanoTime() < playingDeadline) {
                        errors(s, 1);
                        Thread.sleep(10);
                    }
                    check(s.testPlayingEventsAtCacheFallbackDone >= 0 &&
                        s.testPlayingEvents > s.testPlayingEventsAtCacheFallbackDone,
                        "playback must resume after cache fallback");
                }
                if (audioFallback) {
                    long trackDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    boolean restored = false;
                    while (System.nanoTime() < trackDeadline && !restored) {
                        NativeSession.AudioCatalog catalog = s.latestAudioCatalog;
                        restored = catalog != null && catalog != beforeRecoveryCatalog &&
                            catalog.generation == 1 && catalog.selected == 1;
                        if (!restored) Thread.sleep(100);
                    }
                    check(restored, "selected second audio track restored after fallback");
                    System.out.println("NETWORK_CACHE_AUDIO_FALLBACK result=PASS");
                }
                check(s.nativeCapture(h, 1, 127), "capture recovered playback frame admitted");
                NativeSession.Capture afterFailure = s.captures.poll(2, TimeUnit.SECONDS);
                check(afterFailure != null && (leaveLoop ? afterFailure.position >= 40_000_000_000L && afterFailure.position < 43_000_000_000L :
                    looping ? afterFailure.position >= 10_000_000_000L && afterFailure.position < 13_000_000_000L :
                    afterFailure.position >= beforeFailure.position - 500_000_000L && afterFailure.position < beforeFailure.position + 3_000_000_000L),
                    "playback resumes near its latest frame, not an old seek");
                if (embeddedFallback || subtitleFallback) {
                    boolean longFallback = "1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_FALLBACK"));
                    String expected = embeddedFallback ? (longFallback ? "Second long" : secondSubtitle ? "Second before" : "First before") : "Before fallback";
                    check(afterFailure.position >= 8_000_000_000L && afterFailure.position < (longFallback ? 600_000_000_000L : 14_000_000_000L),
                        "recovered frame remains inside the first subtitle with sufficient observation margin");
                    if (weakFormalFallback) {
                        check(formalNotice(s, 1, Math.max(0, afterFailure.position - 1_000_000_000L),
                                afterFailure.position + 2_000_000_000L),
                            "weak fallback must report unknown for the recovered output frame");
                        check("".equals(s.subtitle), "weak fallback must not display the previous current cue");
                    } else {
                        long cueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                        while ((s.subtitleGeneration != 1 || s.subtitleEvents <= subtitleEventsAtRecovery || !expected.equals(s.subtitle)) &&
                                System.nanoTime() < cueDeadline) { errors(s, 1); Thread.sleep(10); }
                        check(s.subtitleGeneration == 1 && s.subtitleEvents > subtitleEventsAtRecovery && expected.equals(s.subtitle),
                            "recovery must automatically show the current subtitle: expected=" + expected + " actual=" + s.subtitle);
                    }
                    if (secondSubtitle) {
                        check(!s.testWrongSubtitleObserved, "recovery must not briefly show the default subtitle track");
                        s.testWatchWrongSubtitle = false;
                    }
                    if ("1".equals(System.getenv("PLAYBACK_TEST_FORMAL_FALLBACK")) && !weakFormalFallback)
                        networkControl(base, "mark-reopen");
                    if (!weakFormalFallback) System.out.println("NETWORK_CACHE_SUBTITLE_CURRENT_CUE result=PASS");
                }
                Thread.sleep(600);
                check(s.nativeCapture(h, 1, 128), "capture advancing playback frame admitted");
                NativeSession.Capture advanced = s.captures.poll(2, TimeUnit.SECONDS);
                System.out.println("NETWORK_CACHE_RECOVERY_FRAMES before_ns=" + beforeFailure.position +
                    " after_ns=" + (afterFailure == null ? -1 : afterFailure.position) +
                    " advanced_ns=" + (advanced == null ? -1 : advanced.position));
                if (audioFallback && (advanced == null || advanced.position <= afterFailure.position)) {
                    // Diagnostic only: preserve the original 600 ms assertion below.
                    Thread.sleep(4000);
                    if (s.nativeCapture(h, 1, 134)) {
                        NativeSession.Capture late = s.captures.poll(2, TimeUnit.SECONDS);
                        System.err.println("NETWORK_CACHE_RECOVERY_LATE_FRAME position_ns=" +
                            (late == null ? -1 : late.position));
                    }
                }
                boolean advancedAfterRecovery = advanced != null && (advanced.position > afterFailure.position ||
                    looping && !leaveLoop && advanced.position >= 10_000_000_000L && advanced.position + 500_000_000L < afterFailure.position);
                boolean selectorTrace = "1".equals(System.getenv("PLAYBACK_TEST_SELECTOR_TRACE_LATE"));
                if (!selectorTrace) check(advancedAfterRecovery, "playback advances after cache recovery");
                if (weakFormalFallback) {
                    long nextDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    while (!"Second next".equals(s.subtitle) && System.nanoTime() < nextDeadline) {
                        check(!"First next".equals(s.subtitle), "weak fallback must retain the selected track");
                        errors(s, 1); Thread.sleep(40);
                    }
                    check("Second next".equals(s.subtitle), "weak fallback must show the later second-track cue");
                    check(s.nativeCapture(h, 1, 143), "capture weak fallback next cue admitted");
                    NativeSession.Capture next = s.captures.poll(3, TimeUnit.SECONDS);
                    check(next != null && next.position >= 16_000_000_000L && next.position < 26_000_000_000L,
                        "weak fallback next cue must match the displayed frame");
                    check(formalNotice(s, 0, 16_000_000_000L, 26_000_000_000L),
                        "later cue must clear the unknown notice");
                    networkControl(base, "mark-reopen");
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    System.out.println("NETWORK_FORMAL_FALLBACK_WEAK result=PASS");
                    System.out.println("NETWORK_LONG_CUE_FALLBACK result=PASS weak=1");
                    System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS weak=1");
                    return;
                }
                if ("1".equals(System.getenv("PLAYBACK_TEST_LONG_CUE_FALLBACK"))) {
                    check(s.nativeSelectSubtitle(h, 1, 140, 0), "post-fallback first track selection admitted");
                    check(s.await(20, 140, 1)[3] == 0, "post-fallback first track selection confirmed");
                    awaitFallbackSubtitle(s, "First long");
                    check(s.nativeSelectSubtitle(h, 1, 141, 1), "post-fallback second track selection admitted");
                    check(s.await(20, 141, 1)[3] == 1, "post-fallback second track selection confirmed");
                    s.testWrongSubtitleObserved = false;
                    s.testWatchWrongSubtitle = true;
                    awaitFallbackSubtitle(s, "Second long");
                    check(!s.testWrongSubtitleObserved, "old first track must not reappear after second selection");
                    s.testWatchWrongSubtitle = false;
                    check(s.nativeSelectSubtitle(h, 1, 142, -1), "post-fallback subtitle disable admitted");
                    check(s.await(20, 142, 1)[3] == -1, "post-fallback subtitle disable confirmed");
                    awaitFallbackSubtitle(s, "");
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    awaitFallbackSubtitle(s, "");
                    errors(s, 1);
                    System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS before_ns=" + beforeFailure.position +
                        " after_ns=" + afterFailure.position + " advanced_ns=" + advanced.position);
                    System.out.println("NETWORK_LONG_CUE_FALLBACK result=PASS");
                    return;
                }
                if (audioFallback) {
                    recordFallbackAudio(s, h, directory);
                }
                if (subtitleFallback) {
                    seek(s, h, 1, 136, 16000);
                    awaitFallbackSubtitle(s, "After fallback");
                    check(s.nativeSelectSubtitle(h, 1, 137, -1), "post-fallback subtitle disable admitted");
                    check(s.await(20, 137, 1)[3] == -1, "post-fallback subtitle disable confirmed");
                    awaitFallbackSubtitle(s, "");
                    check(s.nativeAddSubtitle(h, 1, 138, "Fallback test".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        fallbackSubtitles()), "post-fallback external subtitle reselection admitted");
                    check(s.await(20, 138, 1)[3] == 64, "post-fallback external subtitle reselection confirmed");
                    awaitFallbackSubtitle(s, "After fallback");
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    awaitFallbackSubtitle(s, "");
                    System.out.println("NETWORK_CACHE_EXTERNAL_SUBTITLE result=PASS");
                }
                if (embeddedFallback) {
                    boolean reselectBefore = "1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_RESELECT_BEFORE_SEEK"));
                    if (reselectBefore) {
                        check(s.nativeSelectSubtitle(h, 1, 139, 0), "diagnostic pre-seek subtitle selection admitted");
                        check(s.await(20, 139, 1)[3] == 0, "diagnostic pre-seek subtitle selection confirmed");
                    }
                    seek(s, h, 1, 136, 16000);
                    if (!reselectBefore && "1".equals(System.getenv("PLAYBACK_TEST_EMBEDDED_RESELECT_CONTROL"))) {
                        check(s.nativeSelectSubtitle(h, 1, 139, 0), "diagnostic embedded reselection admitted");
                        check(s.await(20, 139, 1)[3] == 0, "diagnostic embedded reselection confirmed");
                    }
                    awaitFallbackSubtitle(s, secondSubtitle ? "Second after" : "First after");
                    int switchedTrack = secondSubtitle ? 0 : 1;
                    if ("1".equals(System.getenv("PLAYBACK_TEST_SELECTOR_TRACE_LATE")))
                        check(s.nativeTestDemuxTrace(h), "enable selector diagnostics immediately before switch");
                    check(s.nativeSelectSubtitle(h, 1, 137, switchedTrack), "embedded subtitle switch admitted");
                    check(s.await(20, 137, 1)[3] == switchedTrack, "embedded subtitle switch confirmed");
                    awaitFallbackSubtitle(s, secondSubtitle ? "First after" : "Second after");
                    check(s.nativeSelectSubtitle(h, 1, 138, -1), "embedded subtitle disable admitted");
                    check(s.await(20, 138, 1)[3] == -1, "embedded subtitle disable confirmed");
                    awaitFallbackSubtitle(s, "");
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    awaitFallbackSubtitle(s, "");
                    System.out.println("NETWORK_CACHE_EMBEDDED_SUBTITLE result=PASS");
                }
                if (selectorTrace) check(advancedAfterRecovery, "playback advances after cache recovery");
                if (looping && !leaveLoop) {
                    // Exclude queued pre-recovery position events from the two-wrap assertion.
                    errors(s, 1);
                    long previous = -1, until = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
                    int wraps = 0;
                    StringBuilder positions = new StringBuilder();
                    StringBuilder phases = new StringBuilder();
                    while (wraps < 2 && System.nanoTime() < until) {
                        long[] event = s.events.poll(20, TimeUnit.MILLISECONDS);
                        if (event == null || event[0] != 1) continue;
                        check(event[1] != 8 && event[1] != 9, "loop failed after recovery");
                        if ((event[1] == 1 || event[1] == 3 || event[1] == 14) && phases.length() < 512)
                            phases.append(event[1]).append(':').append(event[2]).append(',');
                        if (event[1] == 2) {
                            if (positions.length() < 512) positions.append(event[2]).append(',');
                            if (previous >= 0 && event[2] + 250 < previous) ++wraps;
                            previous = event[2];
                        }
                    }
                    check(wraps == 2, "interval must continue across two loop boundaries after recovery; wraps=" + wraps + " positions=" + positions + " events=" + phases);
                }
                if (doubleRate) {
                    check(s.nativeCapture(h, 1, 129), "capture 2x rate start");
                    NativeSession.Capture first = s.captures.poll(2, TimeUnit.SECONDS);
                    long startNs = System.nanoTime();
                    Thread.sleep(400);
                    check(s.nativeCapture(h, 1, 130), "capture 2x rate end");
                    NativeSession.Capture last = s.captures.poll(2, TimeUnit.SECONDS);
                    long elapsedNs = System.nanoTime() - startNs;
                    check(first != null && last != null && first.position >= 10_000_000_000L &&
                        first.position < 13_000_000_000L && last.position >= 10_000_000_000L &&
                        last.position < 13_000_000_000L, "2x samples inside interval");
                    long mediaNs = (last.position - first.position + 3_000_000_000L) % 3_000_000_000L;
                    double measured = (double) mediaNs / elapsedNs;
                    check(measured >= 1.25 && measured <= 2.75, "recovered 2x video rate=" + measured);
                    System.out.println("NETWORK_CACHE_RECOVERY_RATE measured=" + measured);
                    command(s, h, 5, 0, 1, -1); s.await(5, 1000, 1);
                    check(s.nativeCapture(h, 1, 131), "capture rate change start");
                    first = s.captures.poll(2, TimeUnit.SECONDS);
                    startNs = System.nanoTime();
                    Thread.sleep(500);
                    check(s.nativeCapture(h, 1, 132), "capture rate change end");
                    last = s.captures.poll(2, TimeUnit.SECONDS);
                    elapsedNs = System.nanoTime() - startNs;
                    check(first != null && last != null && first.position >= 10_000_000_000L &&
                        first.position < 13_000_000_000L && last.position >= 10_000_000_000L &&
                        last.position < 13_000_000_000L, "changed rate samples inside interval");
                    mediaNs = (last.position - first.position + 3_000_000_000L) % 3_000_000_000L;
                    measured = (double) mediaNs / elapsedNs;
                    System.out.println("NETWORK_CACHE_RATE_SAMPLE first_ns=" + first.position + " last_ns=" +
                        last.position + " elapsed_ns=" + elapsedNs + " measured=" + measured);
                    if (measured < 0.5 || measured > 1.5) {
                        Thread.sleep(1500);
                        if (s.nativeCapture(h, 1, 133)) {
                            NativeSession.Capture later = s.captures.poll(2, TimeUnit.SECONDS);
                            System.err.println("NETWORK_CACHE_RATE_LATE position_ns=" +
                                (later == null ? -1 : later.position));
                        }
                    }
                    check(measured >= 0.5 && measured <= 1.5, "post-recovery 1x video rate=" + measured);
                    System.out.println("NETWORK_CACHE_RATE_CHANGED measured=" + measured);
                }
                errors(s, 1);
                System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS before_ns=" + beforeFailure.position +
                    " after_ns=" + afterFailure.position + " advanced_ns=" + advanced.position);
                return;
            }
            if ("seek".equals(interruption) || "seek-replace".equals(interruption) ||
                "seek-play".equals(interruption) || "seek-pause".equals(interruption) || "seek-playing".equals(interruption)) {
                if ("seek-playing".equals(interruption)) {
                    command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
                }
                command(s, h, 4, 220000, 1, -1);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                while (!s.testCacheFallbackStarted && System.nanoTime() < deadline) { errors(s, 1); Thread.sleep(10); }
                check(s.testCacheFallbackStarted, "ordinary seek initiates fallback");
                long expectedNs = 220_000_000_000L;
                if ("seek-replace".equals(interruption)) {
                    command(s, h, 4, 40000, 1, -1);
                    expectedNs = 40_000_000_000L;
                }
                boolean resume = "seek-play".equals(interruption) || "seek-playing".equals(interruption);
                int playingBefore = s.testPlayingEvents;
                if ("seek-play".equals(interruption) || "seek-pause".equals(interruption)) command(s, h, 1, 0, 0, -1);
                if ("seek-pause".equals(interruption)) command(s, h, 2, 0, 0, -1);
                check(s.nativeTestCacheContinue(h), "release recovery after ordinary seek");
                cacheEvents(s, 1); // Weak validator: uncacheable, rather than changed origin.
                if (resume) s.await(1, PLAYING, 1);
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                long actual = -1;
                while (System.nanoTime() < deadline && !(resume ? actual >= expectedNs && actual < expectedNs + 3_000_000_000L : Math.abs(actual - expectedNs) < 90_000_000L)) {
                    errors(s, 1);
                    check(s.nativeCapture(h, 1, 125), "capture recovered frame admitted");
                    NativeSession.Capture frame = s.captures.poll(1, TimeUnit.SECONDS);
                    if (frame != null) actual = frame.position;
                    Thread.sleep(40);
                }
                check(resume ? actual >= expectedNs && actual < expectedNs + 3_000_000_000L : Math.abs(actual - expectedNs) < 90_000_000L,
                    "ordinary seek recovered target frame: " + actual);
                if ("seek-pause".equals(interruption)) {
                    Thread.sleep(300);
                    check(s.testPlayingEvents == playingBefore, "latest pause must not resume playback");
                    long[] event;
                    while ((event = s.events.poll()) != null)
                        if (event[0] == 1) check(event[1] != 8 && event[1] != 9 &&
                            !(event[1] == 1 && event[2] == PLAYING), "latest pause intent must survive recovery");
                }
                System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS");
                return;
            }
            long b;
            if (replace) {
                command(s, h, 13, 0, 0, 122); scrub(s, 1, 122, 1);
                command(s, h, 15, 220000, 0, 122);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                while (!s.testCacheFallbackStarted && System.nanoTime() < deadline) { errors(s, 1); Thread.sleep(10); }
                check(s.testCacheFallbackStarted, "cache fallback reached the deterministic test gate");
                if (interruption != null) {
                    if (interruption.equals("cancel")) {
                        command(s, h, 16, 0, 0, 122);
                        check(s.nativeTestCacheContinue(h), "release recovery after cancellation");
                        scrub(s, 1, 122, 0);
                        cacheEvents(s, 1);
                        seek(s, h, 1, 124, 40000);
                        errors(s, 1);
                    } else if (interruption.equals("stop")) {
                        command(s, h, 3, 0, 0, -1);
                        s.await(1, 0, 1);
                        Thread.sleep(300);
                        errors(s, 1);
                        check(!s.testCacheFallbackDone, "stopped recovery must not finish");
                    } else if (interruption.equals("load")) {
                        int beforeNew = output.nonblack.get();
                        open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                        generation = 2;
                        s.await(1, PAUSED, 2); output.pictureAfter(beforeNew);
                        errors(s, 2);
                        check(!s.testCacheFallbackDone, "old recovery must not finish after load");
                    } else if (interruption.equals("release")) {
                        release(s, h, generation);
                        released = true;
                        check(!s.testCacheFallbackDone, "released recovery must not finish");
                    } else if (interruption.equals("surface")) {
                        s.events.clear();
                        check(s.nativeSurface(h, null), "detach output during recovery");
                        check(s.nativeSurface(h, output.reader.getSurface()), "reattach output during recovery");
                        check(s.nativeTestCacheContinue(h), "release recovery after output replacement");
                        s.await(1, PAUSED, 1);
                        cacheEvents(s, 1);
                        seek(s, h, 1, 124, 40000);
                        errors(s, 1);
                    } else throw new AssertionError("unknown interruption");
                    System.out.println("NETWORK_CACHE_INTERRUPT " + interruption + " result=PASS");
                    return;
                }
                command(s, h, 13, 0, 0, 123); scrub(s, 1, 123, 1);
                command(s, h, 15, 40000, 0, 123);
                check(s.nativeTestCacheContinue(h), "release fallback test gate");
                b = scrub(s, 1, 123, 3);
                check(Math.abs(b - 40_000_000_000L) < 90_000_000L, "newest target survives cache fallback");
            } else b = seek(s, h, 1, 122, 220000);
            errors(s, 1);
            cacheEvents(s, 1);
            Thread.sleep(300);
            if (indexFallback) {
                boolean cleared = false;
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
                while (System.nanoTime() < deadline) {
                    String range = s.testMediaRangeEvents.poll(100, TimeUnit.MILLISECONDS);
                    if (range == null) continue;
                    if (range.equals("1\t")) cleared = true;
                    else if (cleared && range.startsWith("1\t"))
                        throw new AssertionError("stale range after cache fallback: " + range);
                }
                check(cleared, "fallback must withdraw previously reported ranges");
                System.out.println("NETWORK_INDEX_FALLBACK result=PASS");
            }
            long[] event;
            while ((event = s.events.poll()) != null)
                if (event[0] == 1) check(event[1] != 8 && event[1] != 9 &&
                    !(event[1] == 1 && event[2] == PLAYING), "fallback preserves pause");
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
            System.out.println("NETWORK_CACHE_MID_FALLBACK a_ns=" + a + " target_ns=" + b +
                " replaced=" + replace + " paused=1 stop=1 result=PASS");
        } catch (Exception | Error error) {
            firstFailure = error;
            throw error;
        } finally {
            if (!released) {
                try { release(s, h, generation); }
                catch (Exception | Error releaseFailure) {
                    if (firstFailure == null) throw releaseFailure;
                    firstFailure.addSuppressed(releaseFailure);
                }
            }
        }
    }

    private static void cacheEvents(NativeSession s, int failureReason) throws Exception {
        int[] expected = failureReason != 0 ? new int[]{1, 2, 3, 4, 5} : new int[]{1, 2, 3};
        for (int value : expected) {
            String event = s.testCacheEvents.poll(3, TimeUnit.SECONDS);
            check(event != null && event.startsWith("1\t" + value + "\t"),
                  "cache event order expected=" + value + " actual=" + event);
            if (failureReason != 0 && value == 4) check(event.equals("1\t4\t" + failureReason), "unexpected fallback reason: " + event);
        }
        System.out.println("TEST_CACHE_EVENTS " + (failureReason != 0 ? "enabled,source,element,fallback-start,fallback-done" :
            "enabled,source,element") + " result=PASS");
    }

    private static void slowCacheEvents(NativeSession s, int failureReason, long startNs) throws Exception {
        for (int value = 1; value <= 4; value++) {
            String event = s.testCacheEvents.poll(3, TimeUnit.SECONDS);
            check(event != null && event.startsWith("1\t" + value + "\t"),
                "slow cache event order expected=" + value + " actual=" + event);
            if (value == 4) check(event.equals("1\t4\t" + failureReason), "unexpected slow fallback reason: " + event);
        }
        // A bounded verifier deadline is not a playback seek timeout. This is
        // a separate slow-source scenario; the original three-second check remains unchanged.
        long deadline = startNs + TimeUnit.SECONDS.toNanos(20);
        String event = null;
        while (event == null && System.nanoTime() < deadline) {
            errors(s, 1);
            event = s.testCacheEvents.poll(50, TimeUnit.MILLISECONDS);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        check(event != null && event.startsWith("1\t5\t"), "slow recovery did not finish: " + event);
        check(elapsedMs >= 3000, "source was not slow enough to validate waiting: " + elapsedMs);
        System.out.println("NETWORK_CACHE_AUDIO_SLOW_WAIT result=PASS elapsed_ms=" + elapsedMs);
    }

    private static void networkRecordingCacheFallback(String directory, Output output, String base) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        com.ai.playback.PlaybackRecording recording = new com.ai.playback.PlaybackRecording();
        long lease = 0;
        Throwable firstFailure = null;
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, base + "/scrub.mp4", false, 1, 0, false, 0), "recording network load");
            s.await(1, PAUSED, 1); output.pictureAfter(before); s.await(4, 1, 1);
            Thread.sleep(7000);
            seek(s, h, 1, 141, 10000);
            command(s, h, 6, 0, 0.1, -1);
            command(s, h, 10, 0, 0, -1);
            command(s, h, 1, 0, 0, -1); s.await(1, PLAYING, 1);
            File result = new File(directory, "cache-recording-fallback-output.mp4");
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(result,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
                lease = s.nativeStartRecording(h, 1, fd.getFd(), 320, 240, recordingEncoder());
            }
            check(lease != 0, "active recording admitted");
            awaitRecording(recording, lease, 1);
            Thread.sleep(2200);
            long failureMs = Long.parseLong(recording.nativePoll(lease).split("\\t", -1)[1]);
            boolean closeControl = "1".equals(System.getenv("PLAYBACK_TEST_RECORDING_CLOSE_CONTROL"));
            boolean holdControl = "1".equals(System.getenv("PLAYBACK_TEST_RECORDING_HOLD_CONTROL"));
            boolean rebindControl = "1".equals(System.getenv("PLAYBACK_TEST_RECORDING_REBIND_CONTROL"));
            if (closeControl) {
                check(s.nativeFinishRecording(h, lease, false), "control recording finish admitted");
                awaitRecording(recording, lease, 3);
                System.out.println("NETWORK_CACHE_RECORDING_CONTROL_CLOSED");
            }
            if (holdControl || rebindControl) {
                long holdDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean held = false;
                while (!held && System.nanoTime() < holdDeadline) {
                    held = s.nativeTestRecordingHoldFrames(h);
                    if (!held) Thread.sleep(20);
                }
                check(held, "test recorder must release its playback-frame references");
                System.out.println("NETWORK_CACHE_RECORDING_CONTROL_FRAMES_HELD");
            }
            check(s.nativeTestCacheFail(h), "inject cache error during recording");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            while (!s.testCacheFallbackStarted && System.nanoTime() < deadline) { errors(s, 1); Thread.sleep(10); }
            check(s.testCacheFallbackStarted, "recording fallback reached gate");
            check(s.nativeTestCacheContinue(h), "continue recording fallback");
            String interruption = System.getenv("PLAYBACK_TEST_RECORDING_HELD_GATE");
            int playingBeforePause = s.testPlayingEvents;
            if (interruption != null) {
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!s.testCacheRecordingHeld && System.nanoTime() < deadline) { errors(s, 1); Thread.sleep(10); }
                check(s.testCacheRecordingHeld, "recording frame references released before interruption");
                if ("pause".equals(interruption)) {
                    command(s, h, 2, 0, 0, -1);
                    Thread.sleep(100);
                    check(s.nativeTestCacheContinue(h), "continue paused recording handoff");
                } else if ("cancel-recording".equals(interruption)) {
                    check(s.nativeFinishRecording(h, lease, true), "cancel recording during handoff admitted");
                    awaitRecording(recording, lease, 4);
                    check(s.nativeTestCacheContinue(h), "continue handoff after recording cancellation");
                } else if ("stop".equals(interruption)) {
                    command(s, h, 3, 0, 0, -1); s.await(1, 0, 1);
                    awaitRecording(recording, lease, 4);
                    check(!s.testCacheFallbackDone, "stopped recording handoff must not finish");
                    System.out.println("NETWORK_CACHE_RECORDING_INTERRUPT stop result=PASS");
                    System.out.println("NETWORK_CACHE_INTERRUPT play-fail result=PASS");
                    return;
                } else if ("load".equals(interruption)) {
                    int beforeNew = output.nonblack.get();
                    open(s, h, 2, new File(directory, "fixtures/h264.mp4"), 1, 0, false);
                    generation = 2;
                    s.await(1, PAUSED, 2); output.pictureAfter(beforeNew);
                    awaitRecording(recording, lease, 4);
                    check(!s.testCacheFallbackDone, "old recording handoff must not finish after new source");
                    System.out.println("NETWORK_CACHE_RECORDING_INTERRUPT load result=PASS");
                    System.out.println("NETWORK_CACHE_INTERRUPT play-fail result=PASS");
                    return;
                } else throw new AssertionError("unknown recording interruption " + interruption);
            }
            cacheEvents(s, 9);
            if ("pause".equals(interruption)) {
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((s.currentPhaseGeneration != 1 || s.currentPhase != PAUSED) && System.nanoTime() < deadline) {
                    errors(s, 1); Thread.sleep(10);
                }
                check(s.currentPhaseGeneration == 1 && s.currentPhase == PAUSED, "recording recovery remains paused");
                Thread.sleep(300);
                check(s.testPlayingEvents == playingBeforePause, "paused recording recovery must not resume");
                command(s, h, 1, 0, 0, -1);
                System.out.println("NETWORK_CACHE_RECORDING_INTERRUPT pause result=PASS");
            }
            long playingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (s.testPlayingEvents <= s.testPlayingEventsAtCacheFallbackDone && System.nanoTime() < playingDeadline) {
                errors(s, 1); Thread.sleep(10);
            }
            check(s.testPlayingEventsAtCacheFallbackDone >= 0 && s.testPlayingEvents > s.testPlayingEventsAtCacheFallbackDone,
                "playback resumes during recording");
            if ("cancel-recording".equals(interruption)) {
                int resumedFrames = output.nonblack.get();
                output.pictureAfter(resumedFrames);
                check(recording.nativePoll(lease).startsWith("4\t"), "recording remains cancelled after recovery");
                System.out.println("NETWORK_CACHE_RECORDING_INTERRUPT cancel-recording result=PASS");
                System.out.println("NETWORK_CACHE_INTERRUPT play-fail result=PASS");
                return;
            }
            if (rebindControl) {
                check(s.nativeTestRecordingResumeFrames(h), "recording resumes receiving playback frames");
                System.out.println("NETWORK_CACHE_RECORDING_REBIND_CONTROL result=PASS");
            }
            if (closeControl || holdControl) {
                int resumedFrames = output.nonblack.get();
                output.pictureAfter(resumedFrames);
                if (holdControl) {
                    check(s.nativeFinishRecording(h, lease, true), "held diagnostic recording cancel admitted");
                    awaitRecording(recording, lease, 4);
                }
                System.out.println("NETWORK_CACHE_RECORDING_" + (holdControl ? "HOLD" : "CLOSE") + "_CONTROL result=PASS");
                System.out.println("NETWORK_CACHE_INTERRUPT play-fail result=PASS");
                return;
            }
            long resumedMs = Long.parseLong(recording.nativePoll(lease).split("\\t", -1)[1]);
            int resumedFrames = output.nonblack.get();
            output.pictureAfter(resumedFrames);
            Thread.sleep(2200);
            check(s.nativeFinishRecording(h, lease, false), "active recording finish admitted");
            String completed = awaitRecording(recording, lease, 3);
            long durationMs = Long.parseLong(completed.split("\\t", -1)[1]);
            check(Long.parseLong(completed.split("\\t", -1)[4]) > 30, "recorded video has frames");
            check(failureMs >= 1500 && resumedMs > failureMs && durationMs >= resumedMs + 1500,
                "recording spans both sides of the injected fault");
            System.out.println("NETWORK_CACHE_RECORDING_MARKS failure_ms=" + failureMs + " resumed_ms=" + resumedMs + " duration_ms=" + durationMs);
            System.out.println("NETWORK_CACHE_RECORDING_FALLBACK result=PASS");
            System.out.println("NETWORK_CACHE_INTERRUPT play-fail result=PASS");
        } catch (Exception | Error error) {
            firstFailure = error;
            throw error;
        } finally {
            try { release(s, h, generation); }
            catch (Exception | Error releaseFailure) {
                if (firstFailure == null) throw releaseFailure;
                firstFailure.addSuppressed(releaseFailure);
            } finally { if (lease != 0) recording.nativeDispose(lease); }
        }
    }

    public static void run(String directory) throws Exception {
        if ("1".equals(System.getenv("PLAYBACK_TEST_SUBTITLE_THREAD_TRACE_CONTROL"))) {
            System.load(new File(directory, "libsubtitle_thread_trace.so").getAbsolutePath());
            check(dumpThreads(directory), "subtitle thread sampler control");
            System.out.println("SUBTITLE_TIMEOUT_THREAD_TRACE=true control=1");
        }
        String section = System.getenv("PLAYBACK_COMPAT_SECTION");
        if (section == null) section = "all";
        check(section.equals("all") || section.equals("matrix") || section.equals("errors") || section.equals("resources") ||
            section.equals("controls") || section.equals("state-errors") || section.equals("network") ||
            section.equals("network-scrub") || section.equals("network-cache") ||
            section.equals("network-cache-fallback") || section.equals("network-cache-mid") ||
            section.equals("network-cache-latest"), "known test section");
        System.out.println("COMPAT_START pid=" + android.os.Process.myPid() + " cycles=" + CYCLES +
            " fd_budget=4 thread_budget=4 native_budget_mib=16 rss_budget_mib=64");
        try (Output output = new Output()) {
            if (section.equals("network")) {
                if ("1".equals(System.getenv("PLAYBACK_TEST_DENSE_TEXT_PLAYBACK")))
                    networkDenseTextPlayback(output, System.getenv("PLAYBACK_NETWORK_BASE"));
                else network(directory, output);
            }
            if (section.equals("network-scrub")) {
                if ("1".equals(System.getenv("PLAYBACK_TEST_LOOP_CONTROL")))
                    networkLoopControl(output, System.getenv("PLAYBACK_NETWORK_BASE"));
                else networkScrub(output, System.getenv("PLAYBACK_NETWORK_BASE"));
            }
            if (section.equals("network-cache")) networkSessionCache(directory, output, System.getenv("PLAYBACK_NETWORK_BASE"));
            if (section.equals("network-cache-fallback")) networkInitialCacheFallback(output, System.getenv("PLAYBACK_NETWORK_BASE"));
            if (section.equals("network-cache-mid") || section.equals("network-cache-latest")) {
                if ("1".equals(System.getenv("PLAYBACK_TEST_RECORDING_FALLBACK")))
                    networkRecordingCacheFallback(directory, output, System.getenv("PLAYBACK_NETWORK_BASE"));
                else networkMidCacheFallback(directory, output, System.getenv("PLAYBACK_NETWORK_BASE"));
            }
            if (section.equals("all") || section.equals("controls")) controls(directory, output);
            if (section.equals("all") || section.equals("state-errors")) stateFailure(directory, output);
            if (section.equals("all") || section.equals("matrix")) matrix(directory, output);
            if (section.equals("all") || section.equals("errors")) {
                videoRequired(directory, output, "long.mp4", true);
                videoRequired(directory, output, "mixed-video.mkv", false);
                audioOnly(directory, output);
                failure(directory, output, "empty.mp4", 1, false);
                failure(directory, output, "invalid.mp4", 1, false);
                failure(directory, output, ".", 0, false); // Actual read(EISDIR), not simulated Java failure.
                failure(directory, output, "truncated.mp4", 2, true);
                blockedInput(directory, output, false);
                blockedInput(directory, output, true);
            }
            if (section.equals("all") || section.equals("resources")) {
                for (int i = 0; i < 3; ++i) cycle(directory, output, i);
                NativeResourceProbe baseline = NativeResourceProbe.settled(directory);
                System.out.println("COMPAT_RESOURCE baseline=" + baseline.json());
                for (int i = 0; i < CYCLES; ++i) {
                    cycle(directory, output, i);
                    NativeResourceProbe current = NativeResourceProbe.settled(directory);
                    System.out.println("COMPAT_RESOURCE cycle=" + (i + 1) + " values=" + current.json());
                    current.checkBudget(baseline);
                }
            }
        }
        NativeResourceProbe.settled(directory);
        System.out.println("PASS: local compatibility section=" + section);
    }
}
