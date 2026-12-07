# JNI invokes this callback and GStreamer loads its Java MediaCodec helpers by name.
-keep class com.ai.playback.internal.NativeSession { *; }
-keepclasseswithmembernames class com.ai.playback.PlaybackRecording { native <methods>; }
-keep class org.freedesktop.gstreamer.** { *; }
