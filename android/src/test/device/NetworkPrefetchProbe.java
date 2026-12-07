package com.ai.playback.internal;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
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

/** Isolated production-JNI/GPU probe and paced loopback source; silent test output. */
public final class NetworkPrefetchProbe {
    private static volatile long probeStartNs;
    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static void main(String[] args) throws Exception {
        final File dir = new File(args[0]);
        final Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return dir; }
            @Override public File getCacheDir() { return dir; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return NetworkPrefetchProbe.class.getClassLoader(); }
        };
        for (String library : new String[]{"libc++_shared.so", "libgstreamer_android.so", "libplayback_native.so"})
            System.load(new File(dir, library).getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        Looper.prepareMainLooper();
        new Thread(() -> {
            try {
                if (args[1].startsWith("fixture:")) {
                    try (LocalSlowServer server = new LocalSlowServer(args[1].substring(8),
                            Integer.parseInt(args[3]), Integer.parseInt(args[4]), Integer.parseInt(args[5]),
                            Integer.parseInt(args[6]), Integer.parseInt(args[7]))) {
                        run("http://127.0.0.1:" + server.port() + "/media.mp4", Integer.parseInt(args[2]));
                    }
                } else run(args[1], Integer.parseInt(args[2]));
                System.exit(0);
            }
            catch (Throwable error) { error.printStackTrace(); System.exit(1); }
        }, "buffer-probe").start();
        Looper.loop();
    }

    private static final class LocalSlowServer implements AutoCloseable {
        final File file;
        final int fastSeconds, fastRate, slowSeconds, slowRate, steadyRate;
        final ServerSocket server;
        final Thread worker;
        volatile boolean stopping;
        volatile Socket active;
        LocalSlowServer(String path, int fastSeconds, int fastRate, int slowSeconds, int slowRate, int steadyRate) throws Exception {
            this.file = new File(path); this.fastSeconds = fastSeconds; this.fastRate = fastRate;
            this.slowSeconds = slowSeconds; this.slowRate = slowRate; this.steadyRate = steadyRate;
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(1000);
            worker = new Thread(this::serve, "buffer-local-http");
            worker.start();
        }
        int port() { return server.getLocalPort(); }
        void serve() {
            while (!stopping) {
                try (Socket client = server.accept()) {
                    active = client;
                    client.setSendBufferSize(8192);
                    client.setTcpNoDelay(true);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String request = in.readLine(), line;
                    long start = 0;
                    boolean range = false;
                    while ((line = in.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("range: bytes=")) {
                            String value = line.substring(line.indexOf('=') + 1).trim();
                            int dash = value.indexOf('-');
                            start = Long.parseLong(value.substring(0, dash));
                            range = true;
                        }
                    }
                    if (request == null) continue;
                    long end = file.length() - 1;
                    OutputStream out = client.getOutputStream();
                    String headers = (range ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n") +
                        "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: " + (end - start + 1) +
                        "\r\nConnection: close\r\n" + (range ? "Content-Range: bytes " + start + "-" + end + "/" + file.length() + "\r\n" : "") + "\r\n";
                    out.write(headers.getBytes(StandardCharsets.US_ASCII)); out.flush();
                    long begun = System.nanoTime(), sent = 0;
                    String previous = "";
                    try (RandomAccessFile data = new RandomAccessFile(file, "r")) {
                        data.seek(start);
                        while (!stopping) {
                            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun);
                            String phase = elapsed < fastSeconds * 1000L ? "fast" :
                                elapsed < (fastSeconds + slowSeconds) * 1000L ? "slow" : "recovery";
                            int rate = phase.equals("fast") ? fastRate : phase.equals("slow") ? slowRate : steadyRate;
                            if (!phase.equals(previous)) {
                                System.out.println("SOURCE_PHASE ms=" + elapsed + " probe_ms=" +
                                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probeStartNs) +
                                    " name=" + phase + " sent=" + sent);
                                previous = phase;
                            }
                            byte[] bytes = new byte[Math.min(8192, Math.max(1024, rate / 10))];
                            int count = data.read(bytes);
                            if (count < 0) break;
                            out.write(bytes, 0, count); out.flush(); sent += count;
                            Thread.sleep(Math.max(1, count * 1000L / rate));
                        }
                    } finally {
                        System.out.println("SOURCE_DONE elapsed_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun) + " sent=" + sent);
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (Exception error) {
                    if (!stopping) System.out.println("SOURCE_CLOSED reason=" + error.getClass().getSimpleName());
                } finally { active = null; }
            }
        }
        public void close() throws Exception {
            stopping = true; server.close();
            Socket client = active;
            if (client != null) client.close();
            worker.interrupt(); worker.join(3000);
            check(!worker.isAlive(), "local source exits");
        }
    }

    private static void run(String uri, int seconds) throws Exception {
        HandlerThread consumer = new HandlerThread("buffer-probe-output");
        consumer.start();
        ImageReader reader = ImageReader.newInstance(128, 96, PixelFormat.RGBA_8888, 4);
        AtomicInteger pictures = new AtomicInteger();
        reader.setOnImageAvailableListener(source -> {
            try (Image image = source.acquireLatestImage()) {
                if (image != null) pictures.incrementAndGet();
            }
        }, new Handler(consumer.getLooper()));
        NativeSession session = new NativeSession();
        long handle = session.nativeCreate();
        long started = System.nanoTime();
        probeStartNs = started;
        System.out.println("PROBE_START pid=" + android.os.Process.myPid() + " epoch_ms=" + System.currentTimeMillis());
        try {
            check(handle != 0 && session.nativeSurface(handle, reader.getSurface()), "attach output");
            check(session.nativeCommand(handle, 10, 1, 0, -1), "mute output");
            check(session.nativeLoad(handle, 1, -1, uri, false, 1, 0, true, 0), "network load");
            long deadline = started + TimeUnit.SECONDS.toNanos(seconds);
            long nextSample = started, phase = -1, percent = -1, position = -1;
            while (System.nanoTime() < deadline) {
                long[] event = session.events.poll(40, TimeUnit.MILLISECONDS);
                if (event != null && event[0] == 1) {
                    if (event[1] == 8 || event[1] == 9) throw new IllegalStateException("error=" + event[2]);
                    if (event[1] == 1) {
                        phase = event[2];
                        System.out.println("PHASE ms=" + elapsed(started) + " value=" + phase + " pictures=" + pictures.get());
                    } else if (event[1] == 3) percent = event[2];
                    else if (event[1] == 2) position = event[2];
                }
                if (System.nanoTime() >= nextSample) {
                    System.out.println("SAMPLE ms=" + elapsed(started) + " phase=" + phase + " percent=" + percent
                        + " position_ms=" + position + " pictures=" + pictures.get());
                    nextSample = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                }
            }
            System.out.println("PROBE_FINISH ms=" + elapsed(started) + " pictures=" + pictures.get());
        } finally {
            if (handle != 0) {
                session.nativeRelease(handle);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                boolean released = false;
                while (System.nanoTime() < end) {
                    long[] event = session.events.poll(50, TimeUnit.MILLISECONDS);
                    if (event != null && event[1] == 10) { released = true; break; }
                }
                check(released, "native session releases");
            }
            reader.setOnImageAvailableListener(null, null);
            reader.close();
            consumer.quitSafely();
            consumer.join(2000);
        }
    }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
