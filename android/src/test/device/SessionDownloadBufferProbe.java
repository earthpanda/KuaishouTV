package com.ai.playback.internal;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;
import java.lang.reflect.Method;

/** Isolated test-only upstream downloadbuffer integration probe. */
public final class SessionDownloadBufferProbe {
    private static native int nativeRun();
    private static native int nativeBindingTest();
    private static native int nativeAudioEvidenceTest();

    public static void main(String[] args) throws Exception {
        final File directory = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return SessionDownloadBufferProbe.class.getClassLoader(); }
        };
        for (String name : new String[]{"libc++_shared.so", "libgstreamer_android.so", "libsession_download_probe.so"})
            System.load(new File(directory, name).getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        if (nativeBindingTest() != 0) throw new IllegalStateException("GST cache binding test failed");
        if (nativeAudioEvidenceTest() != 0) throw new IllegalStateException("GST audio evidence test failed");
        System.exit(nativeRun());
    }
}
