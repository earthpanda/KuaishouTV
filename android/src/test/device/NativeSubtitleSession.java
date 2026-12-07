package com.ai.playback.internal;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.ByteBuffer;

/** Production JNI + hardware/GL output. Text fixtures/capture are test-only. No App installation. */
public final class NativeSubtitleSession {
    /** Independent oracle encoded in actual output pixels, not SDK progress/cue intervals. */
    private static final class FrameVerifier {
        private static final String[][] TEXT = {
            {"", "白色十字 🧩\n第二行", "观察相邻中心色", "字幕跟随视频时间", "结束字幕"},
            {"", "White cross\nSecond line", "Match the side centres", "Subtitles follow media time", "End cue"}
        };
        private int track = -1, marker = -1, mask = 0, checked = 0;
        private long since = 0;
        private String failure = null;
        synchronized void start(int value) { track = value; marker = -1; mask = checked = 0; failure = null; }
        synchronized void inspect(Image image, NativeSession session) {
            if (track < 0) return;
            Image.Plane plane = image.getPlanes()[0]; ByteBuffer data = plane.getBuffer();
            int offset = (image.getHeight() / 4) * plane.getRowStride() + (image.getWidth() / 2) * plane.getPixelStride();
            int r = data.get(offset) & 255, g = data.get(offset + 1) & 255, b = data.get(offset + 2) & 255;
            int level = (r + g + b) / 3;
            int value = Math.max(0, Math.min(4, Math.round((level - 32) / 48f)));
            if (Math.abs(level - (32 + value * 48)) > 16) {
                failure = "unrecognized output marker RGB=" + r + "," + g + "," + b; return;
            }
            long now = System.nanoTime();
            if (marker != value) { marker = value; since = now; }
            // Allow 100ms at a boundary for native polling / test callback scheduling.
            // Never waive a persistent wrong/early/missing caption in a stable frame.
            if (now - since < TimeUnit.MILLISECONDS.toNanos(100)) return;
            if (!TEXT[track][value].equals(session.subtitle)) {
                if (failure == null) failure = "frame marker=" + value + " track=" + track +
                    " expected=" + TEXT[track][value] + " actual=" + session.subtitle;
                return;
            }
            checked++; mask |= 1 << value;
        }
        synchronized void finish(int requiredMask) throws InterruptedException {
            // cue() can return on the first output frame of the final region.
            // Keep observing until the existing stable-region assertion is met;
            // do not finish before its 100ms boundary window has even elapsed.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (failure == null && (checked <= 10 || (mask & requiredMask) != requiredMask)
                && System.nanoTime() < deadline) wait(20);
            track = -1;
            check(failure == null, "actual output frame/subtitle timing: " + failure);
            check(checked > 10 && (mask & requiredMask) == requiredMask, "all required stable frame/cue regions observed mask=" + mask);
            System.out.println("SUBTITLE_FRAME_TIMING_PASS checked=" + checked + " region_mask=" + mask + " boundary_allowance_ms=100");
        }
    }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void cue(NativeSession session, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            if (expected.equals(session.subtitle)) return;
            long[] event = session.events.poll(20, TimeUnit.MILLISECONDS);
            if (event != null) check(event[1] != 8 && event[1] != 9, "no native failure " + event[2]);
        }
        throw new AssertionError("cue expected=" + expected + " actual=" + session.subtitle);
    }
    private static void command(NativeSession s, long h, int kind, long value, double scalar, long end) {
        check(s.nativeCommand(h, kind, value, scalar, end), "command admitted " + kind);
    }
    private static void select(NativeSession s, long h, long generation, long id, int index) throws Exception {
        check(s.nativeSelectSubtitle(h, generation, id, index), "subtitle selection admitted");
        long[] ack = s.await(20, id, generation);
        check(ack[3] == index, "subtitle selection confirmed index=" + ack[3]);
    }

    private static void cueIdentity(NativeSession s, long generation, long epoch, long selection) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        String expected = generation + "\t" + epoch + "\t" + selection + "\t";
        while (System.nanoTime() < deadline) {
            String event = s.subtitleIdentityEvents.poll(50, TimeUnit.MILLISECONDS);
            if (event != null && event.startsWith(expected)) return;
        }
        throw new AssertionError("missing subtitle identity " + expected);
    }
    private static void seek(NativeSession s, long h, long ms) throws Exception {
        command(s, h, 4, ms, 1, -1); // ACCURATE, still paused
        Thread.sleep(200); // bounded setup; cue() separately checks actual text acknowledgment
    }
    private static byte[] externalDocument(long offsetMs, String... text) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
        long[][] times = {{500,1500}, {2000,3500}, {4000,5500}, {6000,7500}};
        out.writeInt(text.length);
        for (int i = 0; i < text.length; ++i) {
            byte[] utf8 = text[i].getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.writeLong((times[i][0] + offsetMs) * 1000000); out.writeLong((times[i][1] + offsetMs) * 1000000);
            out.writeInt(utf8.length); out.write(utf8);
        }
        out.close(); return bytes.toByteArray();
    }
    public static void run(String directory) throws Exception {
        System.out.println("SUBTITLE_TEST_PID=" + android.os.Process.myPid());
        HandlerThread consumer = new HandlerThread("subtitle-output-verifier"); consumer.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        NativeSession s = new NativeSession();
        FrameVerifier frames = new FrameVerifier();
        AtomicInteger pictures = new AtomicInteger();
        output.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireNextImage()) {
                if (image != null) { pictures.incrementAndGet(); frames.inspect(image, s); }
            }
        }, new Handler(consumer.getLooper()));
        long h = s.nativeCreate(); long generation = 1;
        try {
            check(s.nativeSurface(h, output.getSurface()), "attach GPU");
            command(s, h, 10, 1, 0, -1); // mute, never test through speaker
            if (System.getenv("PLAYBACK_TEST_SHORT_SUBTITLE_FIXTURE") != null) {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "short-subtitles.mp4"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                    check(s.nativeLoad(h, 1, fd.getFd(), null, false, 1, 0, false, 0), "load short subtitle tracks");
                }
                s.await(1, 3, 1);
                long catalogDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                boolean twoTracks = false;
                while (System.nanoTime() < catalogDeadline && !twoTracks) {
                    String catalog = s.subtitleCatalogs.poll(100, TimeUnit.MILLISECONDS);
                    twoTracks = catalog != null && catalog.startsWith("1\t0\t") && catalog.contains("\n1\t");
                }
                check(twoTracks, "two short embedded subtitle tracks must remain selectable");
                select(s, h, 1, 200, 1);
                seek(s, h, 10000); cue(s, "Second current");
                check(s.nativeCapture(h, 1, 201), "capture short subtitle frame admitted");
                NativeSession.Capture current = s.captures.poll(3, TimeUnit.SECONDS);
                check(current != null && current.position >= 10_000_000_000L && current.position < 15_000_000_000L,
                    "current subtitle matches actual output frame");
                seek(s, h, 16000); cue(s, "Second next");
                seek(s, h, 220000); cue(s, "");
                check(s.nativeCapture(h, 1, 202), "capture post-subtitle frame admitted");
                NativeSession.Capture after = s.captures.poll(3, TimeUnit.SECONDS);
                check(after != null && after.position >= 220_000_000_000L && after.position < 221_000_000_000L,
                    "no subtitle after short track ends on actual output frame");
                System.out.println("PASS: short embedded subtitles current/next/empty and video frames");
                return;
            }
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 1, fd.getFd(), null, false, 1, 0, false, 0), "paused hard decode");
            }
            s.await(1, 3, 1);
            if (System.getenv("PLAYBACK_SUBTITLE_LOOP_BASELINE") != null) {
                command(s, h, 11, 500, 0, 3000); s.await(14, 500, 1);
                command(s, h, 1, 0, 0, -1); s.await(1, 2, 1);
                int previous = pictures.get();
                Thread.sleep(4500);
                check(pictures.get() > previous + 90, "MKV hardware loop keeps producing video: " + (pictures.get() - previous));
                System.out.println("PASS: MKV hardware loop without subtitle selection");
                return;
            }
            String catalog = "";
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < deadline) {
                String next = s.subtitleCatalogs.poll(100, TimeUnit.MILLISECONDS);
                if (next != null && next.startsWith("1\t0\t") && next.contains("\n1\t")) { catalog = next; break; }
            }
            check(!catalog.isEmpty(), "two real subtitle tracks");
            boolean chineseTitle = false;
            for (String row : catalog.substring(2).split("\n")) {
                String[] fields = row.split("\t", -1);
                String title = new String(Base64.getDecoder().decode(fields[1]), java.nio.charset.StandardCharsets.UTF_8);
                chineseTitle |= title.contains("中文");
            }
            check(chineseTitle, "UTF-8 title");
            check(s.subtitle.isEmpty(), "subtitles off by default");
            select(s, h, 1, 1, 0);
            Thread.sleep(150);
            check(s.subtitle.isEmpty(), "future cue cannot appear on paused frame zero");
            seek(s, h, 1000); cue(s, "白色十字 🧩\n第二行");
            if (s.testCueWireSupported) {
                check(!s.testCueWireInvalid, "subtitle identity wire must be valid");
                s.subtitleIdentityEvents.clear();
                check(s.nativeTimelineCommand(h, 4, 1000, 1, -1, 10), "identity seek admitted");
                cueIdentity(s, 1, 10, 1);
                s.subtitleIdentityEvents.clear();
                check(s.nativeTimelineCommand(h, 4, 1000, 1, -1, 11), "same-cue identity seek admitted");
                cueIdentity(s, 1, 11, 1);
                cue(s, "白色十字 🧩\n第二行");
                System.out.println("SUBTITLE_CUE_IDENTITY result=PASS");
            }
            String frozen = s.subtitle; Thread.sleep(300);
            check(frozen.equals(s.subtitle), "paused cue stable");
            seek(s, h, 1750); cue(s, ""); // known blank interval
            seek(s, h, 2400); cue(s, "观察相邻中心色");
            select(s, h, 1, 2, -1); cue(s, "");
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 1);
            select(s, h, 1, 3, 1); cue(s, "Match the side centres");
            select(s, h, 1, 7, 0); cue(s, "观察相邻中心色");
            select(s, h, 1, 8, 1); cue(s, "Match the side centres");
            command(s, h, 2, 0, 0, -1); s.await(1, 3, 1);
            // Change rate after the acknowledged pause, before starting another
            // asynchronous seek. A visible preroll cue alone is not ASYNC_DONE.
            command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1);
            seek(s, h, 700); cue(s, "White cross\nSecond line");
            command(s, h, 9, 1, 0, -1); s.await(11, 1, 1); // GPU grayscale unchanged
            command(s, h, 11, 500, 0, 3000); s.await(14, 500, 1);
            frames.start(1);
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 1);
            for (int i = 0; i < 3; ++i) {
                cue(s, "White cross\nSecond line"); cue(s, ""); cue(s, "Match the side centres");
            }
            frames.finish(7); // blank + first/second captions, across actual loop output
            int priorPictures = pictures.get();
            command(s, h, 11, 0, 1, -1); s.await(14, 0, 1); // full-video loop at 2x
            frames.start(1);
            cue(s, "End cue"); cue(s, "White cross\nSecond line");
            frames.finish(1 | 2 | 16);
            check(pictures.get() > priorPictures + 10, "video continues through subtitle loops");
            select(s, h, 1, 4, -1); cue(s, "");
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 1); cue(s, "");
            generation = 2;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles-none.mp4"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 2, fd.getFd(), null, false, 1, 0, false, 0), "source without subtitles");
            }
            s.await(1, 3, 2); cue(s, "");
            check(s.nativeSelectSubtitle(h, 1, 99, 0), "old source request queued for isolation check");
            Thread.sleep(150); check(s.subtitle.isEmpty(), "old source cannot resurrect text");
            generation = 3;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles.mp4"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 3, fd.getFd(), null, false, 1, 0, false, 0), "MP4 embedded tx3g");
            }
            s.await(1, 3, 3);
            select(s, h, 3, 5, 0);
            seek(s, h, 1000); cue(s, "白色十字 🧩\n第二行");
            command(s, h, 11, 0, 1, -1); s.await(14, 0, 3);
            frames.start(0);
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 3);
            cue(s, "白色十字 🧩\n第二行"); cue(s, "观察相邻中心色");
            cue(s, "字幕跟随视频时间"); cue(s, "结束字幕"); cue(s, "");
            cue(s, "白色十字 🧩\n第二行");
            frames.finish(31); // all four captions + actual empty region, including loop wrap
            generation = 4;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles-dense.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 4, fd.getFd(), null, false, 1, 0, false, 0), "dense subtitle source");
            }
            s.await(1, 3, 4);
            select(s, h, 4, 6, 0);
            check(s.subtitle.isEmpty(), "dense future cues cannot appear early");
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 4);
            cue(s, "Dense 01"); cue(s, "Dense 20"); cue(s, "Dense 40");
            int dense = 0;
            for (String item : s.subtitleHistory) if (item.startsWith("4\tDense ")) {
                dense++;
                check(item.equals("4\tDense " + String.format(java.util.Locale.ROOT, "%02d", dense)),
                    "dense cues appear once each in order: " + item);
            }
            check(dense == 40, "all 40 dense captions observed, not only three checkpoints");
            generation = 5;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 5, fd.getFd(), null, false, 1, 0, false, 0), "external source with embedded tracks");
            }
            s.await(1, 3, 5);
            // AAC priming shifts every track in this generated MKV. The imported SRT
            // must refer to the muxed media timeline, like its embedded counterpart.
            long muxOffset = Long.parseLong(new String(java.nio.file.Files.readAllBytes(
                new File(directory, "subtitles.mkv.offset-ms").toPath()), java.nio.charset.StandardCharsets.UTF_8).trim());
            System.out.println("EXTERNAL_FIXTURE_MKV_OFFSET_MS=" + muxOffset);
            byte[] english = externalDocument(muxOffset, "White cross\nSecond line", "Match the side centres", "Subtitles follow media time", "End cue");
            byte[] title = "English.srt".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            check(s.nativeAddSubtitle(h, 5, 101, title, english), "external admitted while paused");
            check(s.await(20, 101, 5)[3] == 64, "external confirmed without playing");
            cue(s, ""); seek(s, h, 1000); cue(s, "White cross\nSecond line");
            Thread.sleep(200); check(s.subtitle.equals("White cross\nSecond line"), "external paused clock stable");
            seek(s, h, 1750); cue(s, ""); seek(s, h, 2400); cue(s, "Match the side centres");
            select(s, h, 5, 102, -1); cue(s, "");
            select(s, h, 5, 103, 64); cue(s, "Match the side centres");
            // Native replacement is transactional even if a caller bypasses the SDK parser.
            check(s.nativeAddSubtitle(h, 5, 104, title, new byte[]{0,0,0,1}), "malformed import admitted for validation");
            check(s.await(20, 104, 5)[3] == -2, "malformed document rejected");
            cue(s, "Match the side centres");
            byte[] chinese = externalDocument(muxOffset, "白色十字 🧩\n第二行", "观察相邻中心色", "字幕跟随视频时间", "结束字幕");
            check(s.nativeAddSubtitle(h, 5, 105, title, chinese), "replace external");
            check(s.await(20, 105, 5)[3] == 64, "replacement confirmed"); cue(s, "观察相邻中心色");
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 5);
            select(s, h, 5, 106, 1); // switching back still uses the existing embedded branch
            command(s, h, 2, 0, 0, -1); s.await(1, 3, 5);
            select(s, h, 5, 107, 64);
            command(s, h, 5, 0, 2, -1); s.await(5, 2000, 5);
            command(s, h, 11, 500, 0, 3000); s.await(14, 500, 5);
            frames.start(0);
            command(s, h, 1, 0, 0, -1); s.await(1, 2, 5);
            for (int i = 0; i < 3; ++i) {
                cue(s, "白色十字 🧩\n第二行"); cue(s, ""); cue(s, "观察相邻中心色");
            }
            frames.finish(7);
            command(s, h, 11, 0, 1, -1); s.await(14, 0, 5);
            frames.start(0); cue(s, "结束字幕"); cue(s, "白色十字 🧩\n第二行"); frames.finish(1 | 2 | 16);
            command(s, h, 3, 0, 0, -1); s.await(1, 0, 5); cue(s, "");
            generation = 6;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "subtitles-none.mp4"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 6, fd.getFd(), null, false, 1, 0, false, 0), "external source cleanup");
            }
            s.await(1, 3, 6);
            check(s.nativeAddSubtitle(h, 5, 108, title, english), "stale external queued for isolation check");
            Thread.sleep(150); check(s.subtitle.isEmpty(), "stale import cannot resurrect external text");
            byte[] mp4English = externalDocument(0, "White cross\nSecond line", "Match the side centres", "Subtitles follow media time", "End cue");
            check(s.nativeAddSubtitle(h, 6, 109, title, mp4English), "external on video without embedded text");
            check(s.await(20, 109, 6)[3] == 64, "external-only catalog confirmed");
            seek(s, h, 1000); cue(s, "White cross\nSecond line");
            command(s, h, 12, 0, 0, -1); s.await(15, 2, 6); cue(s, "White cross\nSecond line");
            command(s, h, 13, 0, 0, 201); s.await(16, 1, 6);
            command(s, h, 15, 2400, 0, 201); s.await(16, 3, 6); cue(s, "Match the side centres");
            check(pictures.get() > 0, "hardware GPU pictures");
            System.out.println("PASS: production JNI external subtitles; import/replace/reject/off/embedded/paused/seek/2x/AB/whole/stop/source isolation");
            System.out.println("PASS: production JNI embedded text subtitles; Chinese/multiline/off/seek/pause/2x/AB/whole/source isolation pictures=" + pictures.get());
        } catch (Throwable failure) {
            // Preserve the triggering assertion if a stalled native context also
            // prevents the cleanup acknowledgement; never report only finally's timeout.
            System.err.println("SUBTITLE_PRIMARY_FAILURE");
            failure.printStackTrace();
            try {
                // This shell-only fixture owns the PID and synthetic media. A
                // bounded native backtrace can identify a stalled GLib/seek task
                // before finally's release deadline terminates the process.
                Process dump = new ProcessBuilder("/system/bin/debuggerd", "-b",
                    Integer.toString(android.os.Process.myPid())).inheritIO().start();
                if (!dump.waitFor(3, TimeUnit.SECONDS)) dump.destroyForcibly();
            } catch (Exception diagnosticFailure) {
                System.err.println("SUBTITLE_FAILURE_BACKTRACE_UNAVAILABLE " + diagnosticFailure);
            }
            throw failure;
        } finally {
            s.nativeRelease(h); s.await(10, 0, generation);
            output.close(); consumer.quitSafely(); consumer.join(2000);
        }
    }
}
