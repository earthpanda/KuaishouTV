package com.ai.playback.probe;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;
import java.lang.reflect.Method;

/** Runs the actual GStreamer pad/probe test in an isolated Android process. */
public final class SubtitlePositionsProbe {
    private static native void verify();

    public static void main(String[] args) throws Exception {
        File directory = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return SubtitlePositionsProbe.class.getClassLoader(); }
        };
        System.load(new File(directory, "libc++_shared.so").getAbsolutePath());
        System.load(new File(directory, "libgstreamer_android.so").getAbsolutePath());
        System.load(new File(directory, "libplayback_native.so").getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        System.load(new File(directory, "libsubtitle_positions_test.so").getAbsolutePath());
        verify();
    }
}
