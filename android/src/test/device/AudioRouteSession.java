package com.ai.playback.internal;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Build;
import java.io.File;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated production JNI/AAudio test. Error injection exists only in a debug native build. */
public final class AudioRouteSession {
    private static final int DISCONNECTED = -899;
    private static final int INTERNAL_ERROR = -896;
    private static native void verifyAudioPositionPolicy();
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        final File directory = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return AudioRouteSession.class.getClassLoader(); }
        };
        for (String library : new String[]{"libc++_shared.so", "libgstreamer_android.so", "libplayback_native.so"})
            System.load(new File(directory, library).getAbsolutePath());
        if (System.getenv("PLAYBACK_TEST_LOG_FILE") != null)
            System.load(new File(directory, "libdevice_test_logging.so").getAbsolutePath());
        System.load(new File(directory, "libaudio_position_test.so").getAbsolutePath());
        verifyAudioPositionPolicy();
        System.out.println("PASS audio_position_policy");
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        Looper.prepareMainLooper();
        new Thread(() -> {
            try {
                if (args.length > 3 && args[3].equals("manual")) runManual(new File(args[1]));
                else if (args.length > 3 && args[3].equals("manual-pause")) runManualPause(new File(args[1]), directory);
                else if (args.length > 3 && args[3].equals("manual-record")) runManualRecording(new File(args[2]), directory);
                else if (args.length > 3 && args[3].equals("recording")) runRecording(new File(args[2]), directory);
                else run(new File(args[1]), new File(args[2]), directory);
                System.exit(0);
            }
            catch (Throwable error) { error.printStackTrace(); System.exit(1); }
        }, "audio-route-test").start();
        Looper.loop();
    }

    private static final class Probe implements AutoCloseable {
        final HandlerThread consumer = new HandlerThread("audio-route-output");
        final AtomicInteger pictures = new AtomicInteger();
        final ImageReader reader;
        final NativeSession session = new NativeSession();
        final long handle;
        long position = -1;
        long phase = -1;
        long failure = -1;
        long rate = 1000;
        boolean assertPaused;

        Probe(File fixture) throws Exception { this(fixture, null, true); }
        Probe(File fixture, String uri) throws Exception { this(fixture, uri, true); }

        Probe(File fixture, String uri, boolean muted) throws Exception { this(fixture, uri, muted, 0.01); }

        Probe(File fixture, String uri, boolean muted, double volume) throws Exception {
            consumer.start();
            reader = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
            reader.setOnImageAvailableListener(source -> {
                try (Image image = source.acquireLatestImage()) {
                    if (image != null) pictures.incrementAndGet();
                }
            }, new Handler(consumer.getLooper()));
            handle = session.nativeCreate();
            check(handle != 0 && session.nativeSurface(handle, reader.getSurface()), "attach surface");
            if (muted) check(session.nativeCommand(handle, 10, 1, 0, -1), "muted test output");
            else check(session.nativeCommand(handle, 6, 0, volume, -1), "quiet player-only volume");
            if (uri == null) {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)) {
                    check(session.nativeLoad(handle, 1, fd.getFd(), null, false, 1, 0, true, 0), "local video load");
                }
            } else {
                check(session.nativeLoad(handle, 1, -1, uri, false, 1, 0, true, 0), "network video load");
            }
            awaitPhase(2);
            awaitAudio(0);
            pump(500);
        }

        void event(long[] event, boolean allowError) {
            if (event[1] == 8 || event[1] == 9) {
                failure = event[2];
                if (!allowError) throw new AssertionError("unexpected error=" + event[2]);
            }
            if (event[1] == 1) {
                phase = event[2];
                if (assertPaused && phase == 2) throw new AssertionError("paused playback restarted itself");
            }
            if (event[1] == 2) position = event[2];
            if (event[1] == 5) rate = event[2];
        }

        void pump(int milliseconds) throws Exception {
            pump(milliseconds, false);
        }

        void pump(int milliseconds, boolean allowError) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
            while (System.nanoTime() < deadline) {
                long[] event = session.events.poll(25, TimeUnit.MILLISECONDS);
                if (event != null) event(event, allowError);
            }
        }

        void awaitPhase(long target) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (phase != target && System.nanoTime() < deadline) pump(40);
            check(phase == target, "phase deadline=" + target + " actual=" + phase);
        }

        long[] request(int error) throws Exception { return request(error, 0); }

        long[] request(int error, int disconnectsAfterOpen) throws Exception {
            check(session.nativeTestAudio(handle, error, disconnectsAfterOpen), "test command queued");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (System.nanoTime() < deadline) {
                String row = session.testAudioEvents.poll(25, TimeUnit.MILLISECONDS);
                if (row != null) {
                    String[] fields = row.split("\\t", -1);
                    long first = Long.parseLong(fields[1]), second = Long.parseLong(fields[2]);
                    if (error != 0) {
                        check(first == -1 && second == 1, "disconnect injected into the active sink");
                        return new long[]{first, second};
                    }
                    check(!fields[3].equals("unavailable"), "audio stream snapshot available");
                    return new long[]{first, second, Long.parseLong(fields[3])};
                }
                pump(20, error == INTERNAL_ERROR || disconnectsAfterOpen >= 3);
            }
            throw new AssertionError("audio test callback deadline");
        }

        long[] awaitAudio(long minimumRecoveries) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            long[] snapshot = null;
            while (System.nanoTime() < deadline) {
                snapshot = request(0);
                if (snapshot[2] >= minimumRecoveries && snapshot[0] > 0 && snapshot[1] > 0) return snapshot;
                pump(80);
            }
            throw new AssertionError("device PCM did not resume after reconnect: " +
                (snapshot == null ? "no snapshot" : java.util.Arrays.toString(snapshot)));
        }

        void pause() throws Exception {
            check(session.nativeCommand(handle, 2, 0, 0, -1), "pause queued");
            awaitPhase(3);
            pump(300);
            assertPaused = true;
        }

        void play() throws Exception {
            assertPaused = false;
            check(session.nativeCommand(handle, 1, 0, 0, -1), "play queued");
            awaitPhase(2);
        }

        void expectOutputFailure() throws Exception {
            if (failure == 3) return;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                long[] event = session.events.poll(50, TimeUnit.MILLISECONDS);
                if (event == null) continue;
                if (event[1] == 8) {
                    check(event[2] == 3, "non-disconnect error must stay OUTPUT_FAILED");
                    return;
                }
                event(event, true);
            }
            throw new AssertionError("expected output failure not reported");
        }

        @Override public void close() throws Exception {
            session.nativeRelease(handle);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            boolean released = false;
            while (System.nanoTime() < deadline) {
                long[] event = session.events.poll(50, TimeUnit.MILLISECONDS);
                if (event != null && event[1] == 10) { released = true; break; }
            }
            reader.setOnImageAvailableListener(null, null);
            reader.close();
            consumer.quitSafely();
            consumer.join(2000);
            check(released, "native release completed");
        }
    }

    /** Loopback server for the real HTTP source, scoped to this one test process. */
    private static final class Server implements AutoCloseable {
        final File file;
        final ServerSocket server;
        final Thread worker;
        volatile boolean stopping;
        volatile Socket active;

        Server(File file) throws Exception {
            this.file = file;
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(1000);
            worker = new Thread(this::serve, "route-test-http");
            worker.start();
        }

        String uri() { return "http://127.0.0.1:" + server.getLocalPort() + "/fixture.mp4"; }

        void serve() {
            while (!stopping) {
                try (Socket client = server.accept()) {
                    active = client;
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String request = in.readLine(), line;
                    long start = 0, end = file.length() - 1;
                    boolean ranged = false;
                    while ((line = in.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("range: bytes=")) {
                            String value = line.substring(line.indexOf('=') + 1).trim();
                            int dash = value.indexOf('-');
                            start = Long.parseLong(value.substring(0, dash));
                            if (dash + 1 < value.length()) end = Math.min(end, Long.parseLong(value.substring(dash + 1)));
                            ranged = true;
                        }
                    }
                    if (request == null) continue;
                    OutputStream out = client.getOutputStream();
                    String header = (ranged ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n") +
                        "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: " + (end - start + 1) +
                        "\r\nConnection: close\r\n" + (ranged ? "Content-Range: bytes " + start + "-" + end + "/" + file.length() + "\r\n" : "") + "\r\n";
                    out.write(header.getBytes(StandardCharsets.US_ASCII));
                    try (RandomAccessFile data = new RandomAccessFile(file, "r")) {
                        data.seek(start);
                        byte[] bytes = new byte[16384];
                        long left = end - start + 1;
                        while (!stopping && left > 0) {
                            int count = data.read(bytes, 0, (int) Math.min(bytes.length, left));
                            if (count < 0) break;
                            out.write(bytes, 0, count);
                            left -= count;
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (Exception error) {
                    if (!stopping) System.out.println("HTTP_CONNECTION_CLOSED " + error.getClass().getSimpleName());
                } finally { active = null; }
            }
        }

        @Override public void close() throws Exception {
            stopping = true;
            server.close();
            Socket socket = active;
            if (socket != null) socket.close();
            worker.join(3000);
            check(!worker.isAlive(), "loopback source exits");
        }
    }

    private static String encoder() {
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
                    boolean surface = false;
                    for (int format : caps.colorFormats)
                        if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) surface = true;
                    if (surface && caps.getVideoCapabilities().isSizeSupported(320, 240)) return info.getName();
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

    private static void run(File fixture, File recordFixture, File directory) throws Exception {
        System.out.println("AUDIO_ROUTE_PID " + android.os.Process.myPid());
        try (Probe p = new Probe(fixture)) {
            long[] before = p.awaitAudio(0);
            long position = p.position;
            int pictures = p.pictures.get();
            p.request(DISCONNECTED);
            long[] recovered = p.awaitAudio(before[2] + 1);
            p.pump(1500);
            check(p.phase == 2 && p.position > position && p.pictures.get() > pictures,
                "video continues and position advances after audio route replacement");
            long[] later = p.request(0);
            check(later[1] > recovered[1], "replacement AAudio stream consumes more PCM");
            System.out.println("PASS playing_reconnect before=" + java.util.Arrays.toString(before) +
                " after=" + java.util.Arrays.toString(later) + " position_ms=" + p.position);

            p.pause();
            long[] paused = p.request(0);
            long pausedPosition = p.position;
            p.request(DISCONNECTED);
            p.pump(1000);
            long[] stillPaused = p.request(0);
            check(p.phase == 3 && stillPaused[2] == paused[2] && p.position == pausedPosition,
                "disconnect while paused does not restart playback or reopen output early");
            p.play();
            long[] afterPause = p.awaitAudio(paused[2] + 1);
            p.pump(1200);
            check(p.phase == 2 && p.position > pausedPosition, "explicit play resumes from paused position");
            System.out.println("PASS paused_reconnect before=" + java.util.Arrays.toString(paused) +
                " after=" + java.util.Arrays.toString(afterPause) + " position_ms=" + p.position);

            check(p.session.nativeCommand(p.handle, 5, 0, 2.0, -1), "2x queued");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (p.rate != 2000 && System.nanoTime() < deadline) p.pump(40);
            check(p.rate == 2000, "2x acknowledged");
            long[] beforeFast = p.request(0);
            long fastPosition = p.position;
            p.request(DISCONNECTED);
            p.awaitAudio(beforeFast[2] + 1);
            p.pump(1400);
            check(p.phase == 2 && p.rate == 2000 && p.position > fastPosition + 1000,
                "2x video continues after output replacement");
            System.out.println("PASS rate_reconnect position_ms=" + p.position);

            p.request(INTERNAL_ERROR);
            p.expectOutputFailure();
            System.out.println("PASS other_audio_errors_remain_terminal");
        }
        try (Probe p = new Probe(fixture)) {
            p.pause();
            p.request(DISCONNECTED);
            check(p.session.nativeCommand(p.handle, 3, 0, 0, -1), "stop queued");
            p.assertPaused = false;
            p.awaitPhase(0);
            System.out.println("PASS paused_disconnect_then_stop");
        }
        try (Probe p = new Probe(fixture)) {
            long[] before = p.request(0);
            long position = p.position;
            p.request(DISCONNECTED, 1);
            p.awaitAudio(before[2] + 2);
            p.pump(800);
            check(p.phase == 2 && p.position > position, "one immediate repeated disconnect recovers");
            System.out.println("PASS repeated_disconnect_recovers");
            p.request(DISCONNECTED, 3);
            p.expectOutputFailure();
            System.out.println("PASS unstable_recovery_is_bounded");
        }
        try (Server server = new Server(fixture); Probe p = new Probe(fixture, server.uri())) {
            long[] before = p.request(0);
            long position = p.position;
            p.request(DISCONNECTED);
            p.awaitAudio(before[2] + 1);
            p.pump(1000);
            check(p.phase == 2 && p.position > position, "network playback continues after audio recovery");
            System.out.println("PASS network_reconnect position_ms=" + p.position);
        }
        runRecording(recordFixture, directory);
    }

    private static void runRecording(File recordFixture, File directory) throws Exception {
        System.out.println("AUDIO_ROUTE_PID " + android.os.Process.myPid());
        try (Probe p = new Probe(recordFixture, null, false)) {
            File output = new File(directory, "audio-route-record.mp4");
            com.ai.playback.PlaybackRecording recording = new com.ai.playback.PlaybackRecording();
            long lease;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(output,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
                lease = p.session.nativeStartRecording(p.handle, 1, fd.getFd(), 320, 240, encoder());
            }
            check(lease != 0, "recording accepted");
            try {
                awaitRecording(recording, lease, 1);
                p.pump(1900);
                long[] before = p.request(0);
                String mark = recording.nativePoll(lease);
                System.out.println("RECORD_RECONNECT_MS " + mark.split("\\t", -1)[1]);
                p.request(DISCONNECTED);
                p.awaitAudio(before[2] + 1);
                p.pump(2600);
                check(p.phase == 2, "recording route recovery preserves playback");
                check(p.session.nativeFinishRecording(p.handle, lease, false), "recording finish queued");
                String complete = awaitRecording(recording, lease, 3);
                System.out.println("RECORD_COMPLETE " + complete);
                check(Long.parseLong(complete.split("\\t", -1)[4]) > 30, "recorded video has frames");
                System.out.println("PASS recording_reconnect");
            } finally { recording.nativeDispose(lease); }
        }
    }

    private static void runManual(File fixture) throws Exception {
        System.out.println("AUDIO_ROUTE_PID " + android.os.Process.myPid());
        try (Probe p = new Probe(fixture, null, false, 0.1)) {
            long[] initial = p.request(0);
            long position = p.position;
            int pictures = p.pictures.get();
            System.out.println("MANUAL_READY position_ms=" + position + " recoveries=" + initial[2]);
            long lastRecovery = initial[2];
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < deadline) {
                p.pump(300);
                long[] current = p.request(0);
                if (current[2] > lastRecovery && current[1] > 0) {
                    p.pump(1000);
                    check(p.phase == 2 && p.position > position && p.pictures.get() > pictures,
                        "playback continues after actual output change");
                    lastRecovery = current[2];
                    position = p.position;
                    pictures = p.pictures.get();
                    System.out.println("MANUAL_RECONNECT position_ms=" + p.position +
                        " read=" + current[1] + " recoveries=" + current[2]);
                }
            }
            check(lastRecovery > initial[2], "no audio stream disconnect observed during manual window");
            System.out.println("PASS manual_route_reconnect recoveries=" + (lastRecovery - initial[2]));
        }
    }

    private static void runManualPause(File fixture, File directory) throws Exception {
        System.out.println("AUDIO_ROUTE_PID " + android.os.Process.myPid());
        try (Probe p = new Probe(fixture, null, false, 0.1)) {
            p.pause();
            long pausedPosition = p.position;
            long[] before = p.request(0);
            File resume = new File(directory, "resume-confirmed");
            System.out.println("MANUAL_PAUSED_READY position_ms=" + pausedPosition + " recoveries=" + before[2]);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(110);
            while (!resume.exists() && System.nanoTime() < deadline) {
                p.pump(200);
                check(p.phase == 3 && p.position == pausedPosition, "playback must remain paused");
            }
            check(resume.exists(), "no confirmation that the device was switched");
            p.pump(500);
            long[] paused = p.request(0);
            check(p.phase == 3 && p.position == pausedPosition && paused[2] == before[2],
                "switch while paused must not start playback or reopen output");
            System.out.println("MANUAL_PAUSED_STABLE position_ms=" + p.position + " recoveries=" + paused[2]);
            int pictures = p.pictures.get();
            p.play();
            long[] after = p.awaitAudio(before[2] + 1);
            p.pump(1200);
            check(p.phase == 2 && p.position > pausedPosition && p.pictures.get() > pictures,
                "explicit resume must restart audio and video");
            System.out.println("PASS manual_paused_route_reconnect position_ms=" + p.position +
                " read=" + after[1] + " recoveries=" + after[2]);
        }
    }

    private static void runManualRecording(File fixture, File directory) throws Exception {
        System.out.println("AUDIO_ROUTE_PID " + android.os.Process.myPid());
        try (Probe p = new Probe(fixture, null, false, 0.5)) {
            File output = new File(directory, "audio-route-record.mp4");
            com.ai.playback.PlaybackRecording recording = new com.ai.playback.PlaybackRecording();
            long lease;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(output,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
                lease = p.session.nativeStartRecording(p.handle, 1, fd.getFd(), 320, 240, encoder());
            }
            check(lease != 0, "recording accepted");
            try {
                awaitRecording(recording, lease, 1);
                p.pump(2200);
                long[] before = p.request(0);
                System.out.println("MANUAL_RECORD_READY recoveries=" + before[2]);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(70);
                boolean recovered = false;
                while (System.nanoTime() < deadline) {
                    p.pump(150);
                    long[] current = p.request(0);
                    if (current[2] > before[2] && current[1] > 0) {
                        String mark = recording.nativePoll(lease);
                        System.out.println("RECORD_RECONNECT_MS " + mark.split("\\t", -1)[1]);
                        System.out.println("MANUAL_RECORD_SWITCH_OBSERVED");
                        recovered = true;
                        break;
                    }
                }
                check(recovered, "no audio stream disconnect observed during recording");
                p.pump(12000);
                check(p.phase == 2, "recording route recovery preserves playback");
                check(p.session.nativeFinishRecording(p.handle, lease, false), "recording finish queued");
                String complete = awaitRecording(recording, lease, 3);
                System.out.println("RECORD_COMPLETE " + complete);
                System.out.println("PASS manual_recording_reconnect");
            } finally { recording.nativeDispose(lease); }
        }
    }
}
