package com.ai.playback.internal;

import android.os.Debug;
import android.system.Os;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;

/** Test-process measurements, never linked into the SDK. Owned resources have exact checks;
 * process-wide allocator/driver caches have fixed budgets after all decoder modes warm up. */
final class NativeResourceProbe {
    final int fds, threads, controls, sourceFds, indexWorkers, temporaryCacheFds;
    final long nativeBytes, rssBytes;
    final String directory;
    final Map<String, Integer> descriptors = new TreeMap<>(), tasks = new TreeMap<>();

    private NativeResourceProbe(String directory) throws Exception {
        this.directory = directory;
        File[] fdFiles = new File("/proc/self/fd").listFiles();
        File[] taskFiles = new File("/proc/self/task").listFiles();
        if (fdFiles == null || taskFiles == null) throw new AssertionError("proc resource counters unavailable");
        fds = fdFiles.length;
        threads = taskFiles.length;
        int owned = 0, control = 0, index = 0, temporary = 0;
        for (File fd : fdFiles) {
            try {
                String target = Os.readlink(fd.toString());
                descriptors.put(target, descriptors.getOrDefault(target, 0) + 1);
                if (target.startsWith(directory + "/fixtures/")) ++owned;
                if (target.startsWith(directory + "/.playback-")) ++temporary;
            }
            catch (android.system.ErrnoException gone) { /* Descriptor may close between listing and readlink. */ }
        }
        for (File task : taskFiles) {
            try {
                String name = new String(Files.readAllBytes(new File(task, "comm").toPath()), StandardCharsets.UTF_8);
                name = name.trim();
                tasks.put(name, tasks.getOrDefault(name, 0) + 1);
                if (name.startsWith("playback-contro")) ++control;
                if (name.equals("playback-index")) ++index;
            } catch (java.io.IOException error) {
                // Some Android kernels report ESRCH instead of ENOENT when the
                // thread exits during the read. Only ignore a confirmed-gone
                // task; keep other I/O failures visible to the test.
                if (!Files.notExists(task.toPath())) throw error;
            }
        }
        sourceFds = owned;
        controls = control;
        indexWorkers = index;
        temporaryCacheFds = temporary;
        nativeBytes = Debug.getNativeHeapAllocatedSize();
        long rss = -1;
        for (String line : Files.readAllLines(new File("/proc/self/status").toPath())) {
            if (line.startsWith("VmRSS:")) rss = Long.parseLong(line.trim().split("\\s+")[1]) * 1024;
        }
        if (rss < 0) throw new AssertionError("RSS unavailable");
        rssBytes = rss;
    }

    static NativeResourceProbe settled(String directory) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        NativeResourceProbe result;
        do {
            result = new NativeResourceProbe(directory);
            if (result.controls == 0 && result.sourceFds == 0 && result.indexWorkers == 0 && result.temporaryCacheFds == 0) return result;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("released resources remain: " + result.json());
    }

    void checkBudget(NativeResourceProbe baseline) throws Exception {
        // Same process, ImageReader and warmed modes: tolerate bounded platform caches,
        // never an accumulating source fd or session control worker. Do not grow on failure.
        if (fds > baseline.fds + 4 || threads > baseline.threads + 4 ||
            nativeBytes > baseline.nativeBytes + 16L * 1024 * 1024 ||
            rssBytes > baseline.rssBytes + 64L * 1024 * 1024) {
            System.out.println("COMPAT_RESOURCE_DIAGNOSTIC baseline_fds=" + baseline.descriptors + " baseline_tasks=" + baseline.tasks);
            System.out.println("COMPAT_RESOURCE_DIAGNOSTIC initial_fds=" + descriptors + " initial_tasks=" + tasks);
            // Failure-only evidence: do not turn a later sample into a passing assertion.
            for (int delay : new int[] {100, 400, 1000}) {
                Thread.sleep(delay);
                NativeResourceProbe later = new NativeResourceProbe(directory);
                System.out.println("COMPAT_RESOURCE_DIAGNOSTIC later=" + later.json() + " fds=" + later.descriptors + " tasks=" + later.tasks);
            }
            throw new AssertionError("resource budget exceeded baseline=" + baseline.json() + " current=" + json());
        }
    }

    String json() {
        return "{\"fds\":" + fds + ",\"threads\":" + threads + ",\"controls\":" + controls +
            ",\"source_fds\":" + sourceFds + ",\"index_workers\":" + indexWorkers +
            ",\"temporary_cache_fds\":" + temporaryCacheFds + ",\"native_bytes\":" + nativeBytes + ",\"rss_bytes\":" + rssBytes + "}";
    }
}
