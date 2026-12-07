package com.ai.playback;

/** Minimal test-only JNI lease wrapper; never packaged into the SDK. */
public final class PlaybackRecording {
    public native String nativePoll(long lease);
    public native void nativeDispose(long lease);
}
