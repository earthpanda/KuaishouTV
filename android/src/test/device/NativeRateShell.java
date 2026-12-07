package com.ai.playback.ratetest;

/** Local-file, silent integration runner in shell ART; does not install or open an Activity.
 * GStreamer's Android plugins require a VM even when the tested decoders are software.
 * The minimal context owns only the explicitly supplied scratch directory; no media permission,
 * foreground service, speaker output or change to vendor freezing policies is involved.
 */
public final class NativeRateShell {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("directory and loopsOnly required");
        final java.io.File directory = new java.io.File(args[0]);
        final android.content.Context context = new android.content.ContextWrapper(null) {
            @Override public java.io.File getFilesDir() { return directory; }
            @Override public java.io.File getCacheDir() { return directory; }
            @Override public android.content.Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return NativeRateShell.class.getClassLoader(); }
        };
        System.load(new java.io.File(directory, "libc++_shared.so").getAbsolutePath());
        System.load(new java.io.File(directory, "libgstreamer_android.so").getAbsolutePath());
        System.load(new java.io.File(directory, "libplayback_native.so").getAbsolutePath());
        // The test uses pre-pushed local fixtures. Skip Java's APK-asset certificate copy;
        // invoke the pinned helper's native initialization, without modifying its source.
        java.lang.reflect.Method initialize = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod(
            "nativeInit", android.content.Context.class);
        initialize.setAccessible(true);
        initialize.invoke(null, context);
        if ("1".equals(System.getenv("PLAYBACK_CONTROL_TRACE"))) {
            System.load(new java.io.File(directory, "libinstant_rate_test.so").getAbsolutePath());
            NativeRateTest.traceControls(new java.io.File(directory, "controls-trace.log").getAbsolutePath());
        }
        if ("1".equals(System.getenv("PLAYBACK_SUBTITLE_TRACE"))) {
            System.load(new java.io.File(directory, "libinstant_rate_test.so").getAbsolutePath());
            NativeRateTest.traceSubtitles(new java.io.File(directory, "subtitle-selector.log").getAbsolutePath());
        }
        if ("1".equals(System.getenv("PLAYBACK_RESOURCE_TRACE"))) {
            System.load(new java.io.File(directory, "libinstant_rate_test.so").getAbsolutePath());
            NativeRateTest.traceResources(new java.io.File(directory, "resource-trace.log").getAbsolutePath());
        }
        if ("1".equals(System.getenv("PLAYBACK_SDK_STEPS_ONLY")) || "1".equals(System.getenv("PLAYBACK_SDK_SCRUB_ONLY")) ||
            "1".equals(System.getenv("PLAYBACK_SDK_AUDIO_ONLY")) || "1".equals(System.getenv("PLAYBACK_SDK_SUBTITLES_ONLY")) ||
            "1".equals(System.getenv("PLAYBACK_SDK_COMPATIBILITY_ONLY"))) {
            // MediaCodec's SurfaceTexture callbacks need an Android main message loop.
            // Capturing silent software sinks did not need one. Do not block that loop
            // waiting for JNI events; run the verifier on a separate test-only thread.
            android.os.Looper.prepareMainLooper();
            new Thread(() -> {
                try {
                    if ("1".equals(System.getenv("PLAYBACK_SDK_COMPATIBILITY_ONLY")))
                        com.ai.playback.internal.NativeCompatibilitySession.run(directory.getAbsolutePath());
                    else if ("1".equals(System.getenv("PLAYBACK_SDK_SUBTITLES_ONLY")))
                        com.ai.playback.internal.NativeSubtitleSession.run(directory.getAbsolutePath());
                    else if ("1".equals(System.getenv("PLAYBACK_SDK_AUDIO_ONLY")))
                        com.ai.playback.internal.NativeAudioSession.run(directory.getAbsolutePath());
                    else if ("1".equals(System.getenv("PLAYBACK_SDK_SCRUB_ONLY")))
                        com.ai.playback.internal.NativeScrubSession.run(directory.getAbsolutePath());
                    else com.ai.playback.internal.NativeStepSession.run(directory.getAbsolutePath());
                    System.exit(0);
                } catch (Throwable error) {
                    error.printStackTrace();
                    System.exit(1);
                }
            }, "native-step-verifier").start();
            android.os.Looper.loop();
            return;
        }
        System.load(new java.io.File(directory, "libinstant_rate_test.so").getAbsolutePath());
        java.lang.reflect.Method run = NativeRateTest.class.getDeclaredMethod("run", String.class, boolean.class);
        run.setAccessible(true);
        int result = (Integer) run.invoke(null, new java.io.File(directory, "tone.mp4").getAbsolutePath(),
            Boolean.parseBoolean(args[1]));
        System.exit(result);
    }
}
