package com.ai.playback.internal;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Production JNI path. Muted AAudio output; ImageReader/worker are isolated test-only fixtures. */
public final class NativeAudioSession {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void command(NativeSession s, long h, int kind, long value, double scalar, long end) {
        check(s.nativeCommand(h, kind, value, scalar, end), "command admitted: " + kind);
    }
    private static int observe(NativeSession s) {
        long[] event;
        while ((event = s.events.poll()) != null) {
            s.observed.add(event);
            check(event[1] != 8 && event[1] != 9, "no native rejection/error: " + event[2]);
        }
        return s.observed.size();
    }
    private static long[] awaitSince(NativeSession s, int since, int kind, long value) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < deadline) {
            observe(s);
            for (int i = since; i < s.observed.size(); ++i) {
                long[] event = s.observed.get(i);
                if (event[0] == 1 && event[1] == kind && event[2] == value) return event;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("new audio test event deadline: kind=" + kind + " value=" + value);
    }
    public static void run(String directory) throws Exception {
        HandlerThread consumer = new HandlerThread("audio-selection-gpu-verifier");
        consumer.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        AtomicInteger pictures = new AtomicInteger();
        AtomicInteger blackPictures = new AtomicInteger();
        output.setOnImageAvailableListener(reader -> {
            try (Image image = reader.acquireNextImage()) {
                if (image == null) return;
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer data = plane.getBuffer();
                boolean nonblack = false;
                for (int y = 12; y < 84 && !nonblack; y += 8) for (int x = 12; x < 116; x += 8) {
                    int p = y * plane.getRowStride() + x * plane.getPixelStride();
                    if ((data.get(p) & 255) > 20 || (data.get(p + 1) & 255) > 20 || (data.get(p + 2) & 255) > 20) {
                        nonblack = true; break;
                    }
                }
                if (!nonblack) blackPictures.incrementAndGet();
                pictures.incrementAndGet();
            }
        }, new Handler(consumer.getLooper()));
        NativeSession s = new NativeSession();
        long h = s.nativeCreate();
        long generation = 1;
        try {
            check(s.nativeSurface(h, output.getSurface()), "GPU surface admitted");
            command(s, h, 10, 1, 0, -1); // Never emits test sound through the speaker.
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "tone.mp4.tracks.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 1, fd.getFd(), null, false, 1, 1, false, 0), "two-track hardware load");
            }
            s.await(1, 3, 1);
            s.await(17, 0, 1);
            String title = Base64.getEncoder().encodeToString("中文原声".getBytes("UTF-8"));
            check(s.audioCatalogs.stream().anyMatch(line -> line.contains(title)), "JNI Chinese catalog preserved");
            int selecting = observe(s);
            check(s.nativeSelectAudioWithEpoch(h, 1, 1, 1, 1), "paused selection with buffer epoch admitted");
            Thread.sleep(250);
            check(s.events.stream().noneMatch(e -> e[1] == 1 && e[2] == 2), "selection does not force playback");
            int resumed = observe(s);
            command(s, h, 1, 0, 0, -1);
            check(awaitSince(s, selecting, 18, 1)[3] == 1, "paused selection confirmed");
            awaitSince(s, resumed, 1, 2);
            command(s, h, 2, 0, 0, -1);
            s.await(1, 3, 1);
            command(s, h, 11, 500, 0, 4500);
            s.await(14, 500, 1);
            // LOOP_CHANGED admits the seek; a PAUSED transition can still be awaiting
            // preroll. Wait for this PLAY request's actual PLAYING before changing rate.
            int playing = observe(s);
            command(s, h, 1, 0, 0, -1);
            awaitSince(s, playing, 1, 2);
            command(s, h, 5, 0, 2, -1);
            s.await(5, 2000, 1);
            int before = pictures.get();
            long nextId = 2;
            for (int index : new int[] {0, 1, 0}) {
                long id = nextId++;
                check(s.nativeSelectAudio(h, 1, id, index), "playing selection admitted");
                check(s.await(18, id, 1)[3] == index, "native selector confirmed");
                Thread.sleep(250);
            }
            check(pictures.get() > before + 5, "hardware/GPU video continues across switches");
            check(blackPictures.get() == 0, "switches and loop do not emit black GPU frames");
            check(s.observed.stream().noneMatch(e -> e[1] == 1 && e[2] == 0), "no stop/reload during switching");
            int pausing = observe(s);
            command(s, h, 2, 0, 0, -1);
            awaitSince(s, pausing, 1, 3);
            check(s.nativeSelectAudio(h, 1, 80, 1), "paused switch before stop admitted");
            command(s, h, 3, 0, 0, -1);
            s.await(1, 0, 1);
            int stopped = observe(s);
            Thread.sleep(200);
            observe(s);
            check(s.observed.subList(stopped, s.observed.size()).stream().noneMatch(e -> e[1] == 18),
                "stop cancels pending selection callbacks");
            generation = 2;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "tone.mp4.single.mp4"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 2, fd.getFd(), null, false, 1, 0, false, 0), "new single-track source");
            }
            s.await(1, 3, 2);
            s.await(17, 0, 2);
            check(s.nativeSelectAudio(h, 1, 90, 1), "stale command admitted then isolated in native");
            Thread.sleep(200);
            check(s.events.stream().noneMatch(e -> e[1] == 18 && e[2] == 90), "old source selection cannot affect new source");
            generation = 3;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, "tone.mp4.tracks.mkv"), ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 3, fd.getFd(), null, false, 1, 0, false, 0), "two-track reload before release");
            }
            s.await(1, 3, 3);
            s.await(17, 0, 3);
            check(s.nativeSelectAudio(h, 3, 100, 1), "pending switch before release admitted");
        } finally {
            s.nativeRelease(h);
            s.await(10, 0, generation);
            output.close();
            consumer.quitSafely();
            consumer.join(2000);
        }
        System.out.println("PASS: production JNI audio selection, Unicode, paused/playing hardware/GPU, nonblack video, rate/loop, stop, stale source and release with pending selection");
    }
}
