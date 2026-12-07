package com.ai.playback.probe;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;
import java.lang.reflect.Method;

public final class PipelineShutdownProbe {
    private static native void nativeRun();

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("test directory required");
        File directory = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public File getFilesDir() { return directory; }
            @Override public File getCacheDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return PipelineShutdownProbe.class.getClassLoader(); }
        };
        System.load(new File(directory, "libc++_shared.so").getAbsolutePath());
        System.load(new File(directory, "libgstreamer_android.so").getAbsolutePath());
        Method init = org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit", Context.class);
        init.setAccessible(true);
        init.invoke(null, context);
        System.load(new File(directory, "libpipeline_shutdown_test.so").getAbsolutePath());
        nativeRun();
    }
}
