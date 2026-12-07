package com.ai.playback.ratetest;

/** JNI entry and fixture preparation shared by the visible host and instrumentation. */
public final class NativeRateTest {
    private static native int run(String path, boolean loopsOnly);
    static native void traceSubtitles(String path);
    static native void traceResources(String path);
    static native void traceControls(String path);

    public static int executeFixture(android.content.Context context, boolean loopsOnly) throws Exception {
        java.io.File fixture = new java.io.File(context.getFilesDir(), "tone.mp4");
        for (String suffix : new String[] {"", ".short.mp4"}) {
            try (java.io.InputStream in = context.getAssets().open("tone.mp4" + suffix);
                 java.io.FileOutputStream out = new java.io.FileOutputStream(fixture.getAbsolutePath() + suffix)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = in.read(buffer)) >= 0) out.write(buffer, 0, count);
            }
        }
        return execute(context, fixture.getAbsolutePath(), loopsOnly);
    }

    public static int execute(android.content.Context context, String path, boolean loopsOnly) throws Exception {
        System.loadLibrary("gstreamer_android");
        System.loadLibrary("playback_native");
        org.freedesktop.gstreamer.GStreamer.init(context);
        System.loadLibrary("instant_rate_test");
        return run(path, loopsOnly);
    }
}
