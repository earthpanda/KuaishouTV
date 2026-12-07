package com.ai.playback.internal;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Production JNI/hardware/GPU verification; readback and worker threads are test-only. */
public final class NativeScrubSession {
    private static void check(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
    private static void command(NativeSession s, long h, int kind, long value, double scalar, long id) {
        check(s.nativeCommand(h, kind, value, scalar, id), "command admitted: " + kind);
    }
    private static int observe(NativeSession s) {
        long[] event;
        while ((event = s.events.poll()) != null) {
            s.observed.add(event);
            check(event[1] != 8 && event[1] != 9, "no native rejection/error: " + event[2]);
        }
        return s.observed.size();
    }
    private static void awaitObserved(NativeSession s, int since, int kind, long value) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (System.nanoTime() < deadline) {
            observe(s);
            for (int i = since; i < s.observed.size(); ++i) {
                long[] event = s.observed.get(i);
                if (event[0] == 1 && event[1] == kind && event[2] == value) return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("new event deadline: kind=" + kind + " value=" + value);
    }
    private static void staysPaused(NativeSession s, int since) throws Exception {
        Thread.sleep(350);
        observe(s);
        check(s.observed.subList(since, s.observed.size()).stream().noneMatch(
            e -> e[1] == 1 && e[2] == 2), "pause/cancel must not resume playback");
    }
    private static long[] await(NativeSession s, long id, int status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (System.nanoTime() < deadline) {
            String line = s.scrubEvents.poll(20, TimeUnit.MILLISECONDS);
            observe(s);
            if (line == null) continue;
            String[] fields = line.split("\t");
            if (Long.parseLong(fields[0]) != 1 || Long.parseLong(fields[2]) != id || Integer.parseInt(fields[1]) != status) continue;
            return new long[] {fields.length > 3 ? Long.parseLong(fields[3]) : -1,
                fields.length > 4 ? Long.parseLong(fields[4]) : -1};
        }
        throw new AssertionError("scrub deadline id=" + id + " status=" + status);
    }
    private static void picture(LinkedBlockingQueue<Boolean> pictures) throws Exception {
        check(Boolean.TRUE.equals(pictures.poll(3, TimeUnit.SECONDS)), "GPU produced a nonblack preview");
        Boolean next;
        while ((next = pictures.poll()) != null) check(next, "no intervening black output");
    }
    private static void begin(NativeSession s, long handle, long id) throws Exception {
        command(s, handle, 13, 0, 0, id);
        await(s, id, 1);
    }
    private static long finish(NativeSession s, long h, long id, long target) throws Exception {
        command(s, h, 15, target, 0, id);
        long[] result = await(s, id, 3);
        long expected = Math.min(target, 11999) * 1_000_000L;
        check(Math.abs(result[1] - expected) < 90_000_000, "actual GPU preroll near accurate target: " + result[1]);
        System.out.println("native_gpu_scrub=" + id + " target_ms=" + result[0] + " actual_ns=" + result[1]);
        return result[1];
    }
    private static void loopProbe(NativeSession s, long h, LinkedBlockingQueue<Boolean> pictures) throws Exception {
        begin(s, h, 100); finish(s, h, 100, 6000); picture(pictures);
        command(s, h, 11, 0, 1, -1); s.await(14, 0, 1);
        Thread.sleep(200);
        command(s, h, 5, 0, 2, -1); s.await(5, 2000, 1);
        begin(s, h, 101); finish(s, h, 101, 11200); picture(pictures);
        int start = observe(s);
        command(s, h, 1, 0, 0, -1);
        awaitObserved(s, start, 1, 2);
        Thread.sleep(1400);
        observe(s);
        boolean wrapped = false;
        StringBuilder events = new StringBuilder();
        for (long[] event : s.observed.subList(start, s.observed.size())) {
            if (event[1] == 1 || event[1] == 2 || event[1] == 14)
                events.append(event[1]).append(':').append(event[2]).append(',');
            if (event[1] == 2 && event[2] < 4000) wrapped = true;
        }
        System.out.println("SCRUB_LOOP_PROBE events=" + events + " wrapped=" + wrapped);
        check(wrapped, "whole loop still wraps at 2x after dragging");
        picture(pictures);
        System.out.println("PASS: production JNI GPU scrub loop probe");
    }
    public static void run(String directory) throws Exception {
        System.out.println("SCRUB_TEST_PID=" + android.os.Process.myPid());
        HandlerThread consumer = new HandlerThread("scrub-output-verifier");
        consumer.start();
        ImageReader output = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        LinkedBlockingQueue<Boolean> pictures = new LinkedBlockingQueue<>();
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
                pictures.offer(nonblack);
            }
        }, new Handler(consumer.getLooper()));
        NativeSession s = new NativeSession();
        long h = s.nativeCreate();
        try {
            check(s.nativeSurface(h, output.getSurface()), "GPU output attached");
            command(s, h, 10, 1, 0, -1); // Silent real AAudio, not a production mute workaround.
            File source = new File(directory, "tone.mp4.gpu-scrub.mp4");
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)) {
                check(s.nativeLoad(h, 1, fd.getFd(), null, false, 1, 0, false, 0), "hardware-only paused fd load");
            }
            s.await(1, 3, 1);
            picture(pictures);
            Thread.sleep(550); // Wait for initial media/seekability query; no business UI is driven.
            pictures.clear();
            if ("1".equals(System.getenv("PLAYBACK_TEST_LOOP_PROBE"))) {
                loopProbe(s, h, pictures);
                return;
            }
            begin(s, h, 1);
            for (int i = 0; i < 1000; ++i) command(s, h, 14, (i * 997) % 11500, 0, 1);
            finish(s, h, 1, 1373);
            picture(pictures);
            begin(s, h, 2);
            finish(s, h, 2, 12000);
            picture(pictures);
            long id = 3;
            for (double rate : new double[] {0.5, 2, 1}) {
                command(s, h, 5, 0, rate, -1);
                s.await(5, (long)(rate * 1000), 1);
                begin(s, h, id);
                for (int i = 0; i < 30; ++i) {
                    command(s, h, 14, (i * 379) % 11500, 0, id);
                    Thread.sleep(12);
                }
                finish(s, h, id, 5234);
                picture(pictures);
                ++id;
            }
            pictures.clear();
            begin(s, h, 20);
            command(s, h, 14, 8000, 0, 20);
            Thread.sleep(120);
            begin(s, h, 21);
            finish(s, h, 21, 4000);
            picture(pictures);
            command(s, h, 1, 0, 0, -1);
            s.await(1, 2, 1);
            int resumeStart = observe(s);
            begin(s, h, 6);
            finish(s, h, 6, 4000);
            awaitObserved(s, resumeStart, 1, 2); // Completion may arrive in the same callback batch as PLAYING.
            picture(pictures);
            // Native may finish before Java has delivered COMPLETE. A queued cancel for that
            // same operation must still pause; a newer gesture would have a different id.
            int crossedCancel = observe(s);
            command(s, h, 16, 0, 0, 6);
            await(s, 6, 0);
            awaitObserved(s, crossedCancel, 1, 3);
            staysPaused(s, crossedCancel);
            command(s, h, 1, 0, 0, -1);
            s.await(1, 2, 1);
            begin(s, h, 7);
            int pauseStart = observe(s);
            command(s, h, 2, 0, 0, -1); // Models explicit pause/focus loss while dragging.
            finish(s, h, 7, 2500);
            staysPaused(s, pauseStart);
            picture(pictures);
            begin(s, h, 8);
            command(s, h, 14, 8000, 0, 8);
            Thread.sleep(100);
            int cancelStart = observe(s);
            command(s, h, 16, 0, 0, 8);
            await(s, 8, 0);
            staysPaused(s, cancelStart);
            command(s, h, 11, 1000, 0, 3000);
            s.await(14, 1000, 1);
            Thread.sleep(200);
            int abStart = observe(s);
            begin(s, h, 9);
            awaitObserved(s, abStart, 14, -1);
            finish(s, h, 9, 6000);
            picture(pictures);
            command(s, h, 11, 0, 1, -1);
            s.await(14, 0, 1);
            Thread.sleep(200);
            command(s, h, 5, 0, 2, -1);
            s.await(5, 2000, 1);
            begin(s, h, 10);
            String loopTargetOption = System.getenv("PLAYBACK_TEST_LOOP_TARGET_MS");
            long loopTarget = loopTargetOption == null ? 11200 : Long.parseLong(loopTargetOption);
            finish(s, h, 10, loopTarget);
            picture(pictures);
            int wrapStart = observe(s);
            command(s, h, 1, 0, 0, -1);
            awaitObserved(s, wrapStart, 1, 2);
            Thread.sleep(1400);
            boolean wrapped = false;
            observe(s);
            StringBuilder wrapEvents = new StringBuilder();
            for (long[] event : s.observed.subList(wrapStart, s.observed.size())) {
                if ((event[1] == 1 || event[1] == 2 || event[1] == 14) && wrapEvents.length() < 600)
                    wrapEvents.append(event[1]).append(':').append(event[2]).append(',');
                if (event[1] == 2 && event[2] < 4000) wrapped = true;
            }
            System.out.println("SCRUB_LOOP_EVENTS " + wrapEvents);
            if (!wrapped) {
                // Preserve the original 1.4s assertion. Observe separately to distinguish
                // a delayed wrap from a pipeline that remains stuck at the end.
                long diagnosticStart = System.nanoTime();
                long deadline = diagnosticStart + TimeUnit.SECONDS.toNanos(5);
                boolean eventuallyWrapped = false;
                StringBuilder later = new StringBuilder();
                int seen = s.observed.size();
                while (!eventuallyWrapped && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                    observe(s);
                    for (int i = seen; i < s.observed.size(); ++i) {
                        long[] event = s.observed.get(i);
                        if (event[1] == 2) {
                            if (later.length() < 400) later.append(event[2]).append(',');
                            if (event[2] < 4000) eventuallyWrapped = true;
                        }
                    }
                    seen = s.observed.size();
                }
                System.out.println("SCRUB_LOOP_LATE wrapped=" + eventuallyWrapped + " elapsed_ms=" +
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - diagnosticStart) + " positions=" + later);
            }
            check(wrapped, "whole loop still wraps at 2x after dragging");
            picture(pictures);
            // A segment can finish upstream while the final frame is still prerolling.
            // Exercise a near-end target as a separate case without relaxing the original one.
            int pauseNearEnd = observe(s);
            command(s, h, 2, 0, 0, -1);
            awaitObserved(s, pauseNearEnd, 1, 3);
            begin(s, h, 11);
            finish(s, h, 11, 11900);
            picture(pictures);
            int nearEndStart = observe(s);
            command(s, h, 1, 0, 0, -1);
            awaitObserved(s, nearEndStart, 1, 2);
            Thread.sleep(1400);
            observe(s);
            boolean nearEndWrapped = false;
            for (long[] event : s.observed.subList(nearEndStart, s.observed.size())) {
                if (event[1] == 2 && event[2] < 4000) nearEndWrapped = true;
            }
            check(nearEndWrapped, "whole loop wraps after a near-end preroll");
            picture(pictures);
            begin(s, h, 12);
            command(s, h, 14, 9000, 0, 12);
            command(s, h, 3, 0, 0, -1);
            s.await(1, 0, 1);
            s.nativeRelease(h);
            s.await(10, 0, 1);
            h = 0;
            System.out.println("PASS: production JNI GPU scrub, latest/final targets, rates, resume/pause, cancel, A-B exit, whole loop and teardown");
        } finally {
            if (h != 0) s.nativeRelease(h);
            output.close();
            consumer.quitSafely();
            consumer.join(2000);
        }
    }
}
