package com.ai.playback.recordtest;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/** Shared test measurement; no SDK/recording implementation and never an AAR input. */
final class RecordingResourceProbe {
    private static native String sharedMemoryName(int fd);
    static native void probePlatformCodecs(String videoEncoder);

    static String hardwareEncoder() {
        return Arrays.stream(new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos())
            .filter(c->c.isEncoder()&&c.isHardwareAccelerated()&&Arrays.stream(c.getSupportedTypes()).anyMatch(t->t.equalsIgnoreCase("video/avc")))
            .findFirst().orElseThrow().getName();
    }

    static Map<Integer,String> descriptors(String stage) throws Exception {
        Map<Integer,String> result=new TreeMap<>();
        for(String name:new File("/proc/self/fd").list()) {
            try {
                String target=Files.readSymbolicLink(new File("/proc/self/fd",name).toPath()).toString();
                if(target.contains("ashmem"))target+=" name="+sharedMemoryName(Integer.parseInt(name));
                result.put(Integer.parseInt(name),target);
            } catch(NoSuchFileException ignored) { /* Concurrent playback ownership. */ }
        }
        System.out.println("DESCRIPTORS "+stage+" "+result);
        return result;
    }

    static void settlePlatformCache(String encoder) throws Exception {
        // Platform-only counterpart 20261109-090742: idle retains 48 FMQ fds;
        // the next registration after the five-second cache lifetime drops to 4.
        // Both endpoints use this identical phase. No fds or +2 budgets are excluded.
        Thread.sleep(6100);
        probePlatformCodecs(encoder);
        Thread.sleep(400);
    }

    static void checkOutputDescriptors(Map<Integer,String> fds,File directory,String input) throws Exception {
        String prefix=directory.getCanonicalPath()+"/";
        String source=new File(directory,input).getCanonicalPath();
        for(String target:fds.values())
            if(target.startsWith(prefix)&&target.contains(".mp4")&&!target.equals(source))
                throw new AssertionError("terminal recording retains an output file: "+target);
    }
}
