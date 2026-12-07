package com.ai.playback.internal;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;
import java.lang.reflect.Method;

/** Test-only demux index extraction in an isolated process. */
public final class SessionQTDemuxProbe {
    private static native int nativeRun(String input, String output);

    public static void main(String[] args) throws Exception {
        final File directory = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return SessionQTDemuxProbe.class.getClassLoader(); }
        };
        for (String name : new String[]{"libc++_shared.so", "libgstreamer_android.so", "libsession_qtdemux_probe.so"})
            System.load(new File(directory, name).getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        System.exit(nativeRun(args[1], args[2]));
    }
}
