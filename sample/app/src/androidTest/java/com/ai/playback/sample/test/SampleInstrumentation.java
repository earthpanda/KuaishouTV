package com.ai.playback.sample.test;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.widget.CheckBox;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

/** Drives the sample UI or the opt-in probe built into the sample APK. Uses no SDK internals. */
public final class SampleInstrumentation extends Instrumentation {
    private volatile Activity host;
    private final AtomicInteger hostStops = new AtomicInteger();
    private UiAutomation automation;
    private Bundle arguments;
    private File output;
    private final JSONObject result = new JSONObject();
    private final JSONArray checks = new JSONArray();

    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments = args; start(); }

    @Override public void callActivityOnStop(Activity activity) {
        super.callActivityOnStop(activity);
        if (activity == host) hostStops.incrementAndGet();
    }

    @Override public void onStart() {
        Bundle finalResult = new Bundle();
        boolean passed = false;
        try {
            String run = arguments.getString("run_id", "manual");
            require(run.matches("[A-Za-z0-9-]+"), "invalid run id");
            output = new File(getTargetContext().getExternalFilesDir(null), "verification/" + run);
            require(output.mkdirs() || output.isDirectory(), "output directory");
            result.put("checks", checks);
            result.put("device", android.os.Build.MODEL);
            result.put("api", android.os.Build.VERSION.SDK_INT);
            result.put("pid", android.os.Process.myPid());
            result.put("package", getTargetContext().getPackageName());
            File fixture = new File(getTargetContext().getFilesDir(), "maven-sample-fixture.mp4");
            try (InputStream input = getContext().getAssets().open("fixture.mp4")) {
                Files.copy(input, fixture.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            // The host launches the Activity after this monitor is ready. This avoids
            // background-start restrictions without changing app/device permissions.
            automation = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            ActivityMonitor launch = addMonitor("com.ai.playback.sample.PlayerActivity", null, false);
            try {
                Log.i("PlaybackSampleTest", "Launching independent Maven consumer");
                Bundle ready = new Bundle();
                ready.putString("sample_status", "READY_TO_LAUNCH");
                sendStatus(1, ready);
                host = launch.waitForActivityWithTimeout(20_000);
                require(host != null, "sample Activity was not launched within 20 seconds");
            } finally { removeMonitor(launch); }
            await("SDK initialization", 20_000, () -> enabled("choose_file"));
            if (arguments.containsKey("subtitle_notice_url")) {
                Context target = getTargetContext();
                Class.forName("com.ai.playback.sample.test.SessionCacheChecks", true, target.getClassLoader())
                    .getMethod("runSubtitleNotice", Context.class, String.class)
                    .invoke(null, target, arguments.getString("subtitle_notice_url"));
                check("public subtitle notice and later selected-track cue");
                result.put("result", "PASS");
                passed = true;
                return;
            }
            if (arguments.containsKey("cache_media_url")) {
                // Compile the suspend code with the app's coroutine runtime so the
                // instrumentation APK cannot depend on constructors modified by R8.
                Context target = getTargetContext();
                Class.forName("com.ai.playback.sample.test.SessionCacheChecks", true, target.getClassLoader())
                    .getMethod("run", Context.class, String.class, File.class)
                    .invoke(null, target, arguments.getString("cache_media_url"), fixture);
                check("public cache startup, seek, track switch, subtitle off, local replacement, stop and release");
                result.put("result", "PASS");
                passed = true;
                return;
            }
            if (arguments.containsKey("network_base")) {
                networkChecks(arguments.getString("network_base"));
                result.put("result", "PASS");
                passed = true;
                return;
            }
            descriptorDiagnostics("private_file", Uri.fromFile(fixture));
            Uri providedFixture = Uri.parse("content://com.ai.playback.sample.test.fixture/fixture.mp4");
            openFixture();
            descriptorDiagnostics("provider_file", providedFixture);
            await("video and hardware decoder", 20_000,
                () -> text("phase").equals("PLAYING") && position() >= 1_000 && text("decoders").contains("(HW)"));
            result.put("decoders", text("decoders"));
            surface("original-surface.png", false);
            check("real Surface, compressed video and hardware decoder");

            click("pause");
            await("pause", 5_000, () -> text("phase").equals("PAUSED"));
            SystemClock.sleep(250);
            long paused = position();
            SystemClock.sleep(600);
            require(Math.abs(position() - paused) <= 100, "paused playhead moved");
            click("step");
            await("next decoded frame", 5_000, () -> !text("frame_time").isEmpty() && enabled("step"));
            require(text("phase").equals("PAUSED"), "step resumed playback");
            check("pause holds position; next frame remains paused");
            long beforeSeek = position();
            click("seek_forward");
            await("accurate seek", 8_000, () -> position() >= beforeSeek + 4_800);
            require(text("phase").equals("PAUSED"), "paused seek resumed playback");
            check("accurate +5 second seek preserves pause");

            click("play");
            await("resume", 5_000, () -> text("phase").equals("PLAYING"));
            click("speed_double");
            await("2x", 5_000, () -> text("speed_value").equals("2.0"));
            click("whole_loop");
            await("whole loop", 5_000, () -> text("loop_value").equals("WHOLE"));
            wraps(2, 20_000);
            check("2x whole-video playback crosses two loop boundaries");

            click("clear_loop");
            await("clear loop", 5_000, () -> text("loop_value").equals("OFF"));
            forwardProgress("output after clearing whole loop");
            click("speed_normal");
            await("1x", 5_000, () -> text("speed_value").equals("1.0"));
            click("seek_start");
            await("seek start", 8_000, () -> position() < 1_000);
            await("A point", 5_000, () -> position() >= 1_000);
            click("mark_a");
            long a = position();
            await("B point", 5_000, () -> position() >= a + 1_500);
            click("mark_b");
            await("A-B accepted", 5_000, () -> text("loop_value").contains("/"));
            wraps(2, 12_000);
            check("marked A-B interval crosses two loop boundaries");
            click("clear_loop");
            await("clear A-B", 5_000, () -> text("loop_value").equals("OFF"));
            forwardProgress("output after clearing A-B");
            click("whole_loop");
            await("recording loop", 5_000, () -> text("loop_value").equals("WHOLE"));

            File recordings = new File(getTargetContext().getExternalFilesDir(null), "recordings");
            Set<String> before = names(recordings);
            click("record_start");
            await("recording started", 10_000, () -> text("record_state").equals("RECORDING"));
            long started = SystemClock.elapsedRealtime();
            JSONObject marks = new JSONObject();
            SystemClock.sleep(1_500);
            click("grayscale");
            await("gray parameter", 5_000, () -> checked("grayscale"));
            marks.put("gray", SystemClock.elapsedRealtime() - started);
            SystemClock.sleep(700);
            surface("gray-surface.png", true);
            File captures = new File(getTargetContext().getExternalFilesDir(null), "captures");
            Set<String> oldCaptures = names(captures);
            click("capture");
            await("public capture API PNG", 8_000, () -> names(captures).size() == oldCaptures.size() + 1);
            File captured = newFile(captures, oldCaptures);
            await("PNG closed and reported", 8_000, () -> text("message").contains(captured.getName()));
            Files.copy(captured.toPath(), new File(output, "captured-gray.png").toPath(), StandardCopyOption.REPLACE_EXISTING);
            save(uiAutomationScreenshot(), "sample-ui.png");
            SystemClock.sleep(800);
            click("speed_double");
            await("recording 2x", 5_000, () -> text("speed_value").equals("2.0"));
            marks.put("double_speed", SystemClock.elapsedRealtime() - started);
            SystemClock.sleep(1_200);
            click("muted");
            await("mute confirmation", 5_000, () -> checked("muted"));
            marks.put("mute", SystemClock.elapsedRealtime() - started);
            SystemClock.sleep(2_000);
            click("muted");
            await("unmute confirmation", 5_000, () -> !checked("muted"));
            marks.put("sound", SystemClock.elapsedRealtime() - started);
            click("grayscale");
            await("original parameter", 5_000, () -> !checked("grayscale"));
            marks.put("color", SystemClock.elapsedRealtime() - started);
            click("speed_normal");
            await("recording 1x", 5_000, () -> text("speed_value").equals("1.0"));
            SystemClock.sleep(1_800);
            marks.put("end", SystemClock.elapsedRealtime() - started);
            click("record_finish");
            await("recording closed and saved", 15_000, () -> text("record_state").equals("COMPLETE"));
            File movie = newFile(recordings, before);
            Files.copy(movie.toPath(), new File(output, "recording.mp4").toPath(), StandardCopyOption.REPLACE_EXISTING);
            result.put("record_marks_ms", marks);
            check("actual-output recording keeps dynamic effects, rate and mute changes");

            Set<String> completed = names(recordings);
            click("record_start");
            await("cancellable recording", 10_000, () -> text("record_state").equals("RECORDING"));
            SystemClock.sleep(400);
            click("record_cancel");
            await("recording cleanup", 10_000, () -> text("record_state").equals("CANCELLED"));
            require(names(recordings).equals(completed), "cancel left an output file");
            require(text("phase").equals("PLAYING"), "cancel stopped playback");
            check("recording cancellation removes partial output and playback continues");

            click("clear_loop");
            await("natural end without loop", 15_000, () -> text("phase").equals("ENDED"));
            click("play");
            await("replay after natural end", 8_000,
                () -> text("phase").equals("PLAYING") && position() >= 300 && position() < 3_000);
            check("natural end keeps replay available and restarts from the beginning");

            click("stop");
            await("stop", 8_000, () -> text("phase").equals("IDLE"));
            openFixture();
            await("reload", 15_000, () -> text("phase").equals("PLAYING") && position() >= 500);
            int previousStops = hostStops.get();
            require(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME), "home action");
            await("actual host onStop", 5_000, () -> hostStops.get() > previousStops);
            Bundle foreground = new Bundle();
            foreground.putString("sample_status", "READY_TO_FOREGROUND");
            sendStatus(1, foreground);
            await("foreground after onStop", 10_000, () -> text("phase").equals("IDLE"));
            SystemClock.sleep(600);
            require(text("phase").equals("IDLE"), "background return autoplayed");
            click("release");
            await("close/awaitReleased", 8_000, () -> text("phase").equals("RELEASED"));
            check("stop/reload, background stop, no automatic resume and final release");
            require(text("failure").isEmpty(), "asynchronous playback failure: " + text("failure"));
            result.put("result", "PASS");
            passed = true;
        } catch (Throwable error) {
            Log.e("PlaybackSampleTest", "Independent Maven sample failed", error);
            try {
                try { descriptorDiagnostics("provider_file", Uri.parse("content://com.ai.playback.sample.test.fixture/fixture.mp4")); }
                catch (Exception probe) { result.put("provider_probe_failure", probe.toString()); }
                StringWriter stack = new StringWriter();
                error.printStackTrace(new PrintWriter(stack));
                result.put("result", "FAIL").put("failure", stack.toString());
                JSONArray threads = new JSONArray();
                for (java.util.Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                    if (entry.getKey().getName().equals("main") || entry.getKey().getName().contains("Instrumentation")) {
                        threads.put(entry.getKey().getName() + ": " + Arrays.toString(entry.getValue()));
                    }
                }
                result.put("failure_threads", threads);
            } catch (Exception ignored) { }
        } finally {
            try {
                if (output != null) Files.write(new File(output, "result.json").toPath(), result.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (host != null) main(() -> { host.finish(); return null; });
            } catch (Exception cleanup) { passed = false; finalResult.putString("cleanup_failure", cleanup.toString()); }
            finalResult.putString("sample_result", passed ? "PASS" : "FAIL");
            finalResult.putString("sample_report", result.toString());
            finish(passed ? -1 : 1, finalResult);
        }
    }

    private void networkOpen(String url) throws Exception {
        main(() -> { ((TextView)find("network_url")).setText(url); return null; });
        click("open_network");
    }

    private void networkChecks(String base) throws Exception {
        require(base != null && base.matches("http://127\\.0\\.0\\.1:[0-9]+"), "explicit loopback server required");
        require(!android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("unapproved.example"), "host must deny other cleartext domains");
        networkOpen("http://unapproved.example/media.mp4");
        // URL admission is INVALID_INPUT (AndroidPlayer.invalid), before any
        // native command/source exists; it is not a runtime command rejection.
        await("cleartext admission rejection", 2_000, () -> text("message").startsWith("INVALID_INPUT:"));
        require(text("phase").equals("IDLE"), "invalid network load changed active source");
        check("public API respects host per-domain cleartext policy");

        networkOpen(base + "/media.mp4");
        await("HTTP playback", 20_000, () -> text("phase").equals("PLAYING") && position() >= 500 && text("decoders").contains("(HW)"));
        surface("http-original.png", false);
        check("public network load renders hardware-decoded color Surface");
        click("pause"); await("network pause", 5_000, () -> text("phase").equals("PAUSED"));
        long before = position();
        click("seek_forward"); await("network Range seek", 8_000, () -> position() >= before + 4_800);
        require(text("phase").equals("PAUSED"), "network seek lost pause intent");
        check("HTTP accurate seek preserves pause");
        click("play"); await("network resume", 5_000, () -> text("phase").equals("PLAYING"));
        click("speed_double"); await("network 2x", 5_000, () -> text("speed_value").equals("2.0"));
        click("whole_loop"); await("network whole loop", 5_000, () -> text("loop_value").equals("WHOLE"));
        wraps(2, 20_000);
        check("HTTP 2x whole-video loop crosses two boundaries");
        click("clear_loop"); await("network loop off", 5_000, () -> text("loop_value").equals("OFF"));
        forwardProgress("HTTP output after loop off");
        click("speed_normal"); await("network 1x", 5_000, () -> text("speed_value").equals("1.0"));
        click("grayscale"); SystemClock.sleep(250);
        surface("http-gray.png", true);
        check("HTTP GPU effect changes without replacing playback");

        networkOpen(base + "/missing.mp4");
        long end = SystemClock.elapsedRealtime() + 6_000;
        while (text("failure").isEmpty() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50);
        require(text("failure").contains("SOURCE_IO"), "404 must be a source error: " + text("failure"));
        check("HTTP 404 is explicit SOURCE_IO");
        networkOpen(base + "/blocked.mp4");
        await("blocked network preparing", 5_000, () -> text("phase").equals("PREPARING"));
        require(enabled("stop") && enabled("pause"), "preparing network must remain controllable");
        SystemClock.sleep(150);
        long start = SystemClock.elapsedRealtime();
        click("stop"); await("stop blocked HTTP", 3_000, () -> text("phase").equals("IDLE"));
        require(SystemClock.elapsedRealtime() - start < 3_000, "blocked HTTP stop is bounded");
        check("public stop cancels blocked HTTP before source timeout");
        openFixture();
        await("local recovery after network", 15_000, () -> text("phase").equals("PLAYING") && position() >= 500);
        surface("local-after-network.png", false);
        check("same SDK session recovers to a granted local descriptor");
        click("release"); await("network close", 8_000, () -> text("phase").equals("RELEASED"));
        check("public close/awaitReleased after network and local sources");
    }

    private void openFixture() throws Exception {
        // Redirect only the picker to a real test Activity. Android delivers its result and
        // Uri grant; the video remains owned by another UID. No synthetic file:// result.
        AtomicInteger routed = new AtomicInteger();
        ActivityMonitor monitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                if (Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction())) {
                    require("video/*".equals(intent.getType()) && intent.hasCategory(Intent.CATEGORY_OPENABLE), "picker intent contract");
                    intent.setClassName("com.ai.playback.sample.test", "com.ai.playback.sample.test.FixturePickerActivity");
                    routed.incrementAndGet();
                }
                return null;
            }
        };
        addMonitor(monitor);
        try {
            click("choose_file");
            await("picker launched", 5_000, () -> routed.get() == 1);
            await("selection delivered", 8_000, () -> !text("phase").equals("IDLE"));
        }
        finally { removeMonitor(monitor); }
    }

    private void descriptorDiagnostics(String name, Uri fixture) throws Exception {
        JSONObject diagnostic = new JSONObject();
        try (ParcelFileDescriptor input = getTargetContext().getContentResolver().openFileDescriptor(fixture, "r");
             ParcelFileDescriptor copy = ParcelFileDescriptor.dup(input.getFileDescriptor())) {
            StructStat stat = Os.fstat(copy.getFileDescriptor());
            diagnostic.put("process_uid", android.os.Process.myUid());
            diagnostic.put("file_uid", stat.st_uid);
            diagnostic.put("bytes", stat.st_size);
            diagnostic.put("regular", OsConstants.S_ISREG(stat.st_mode));
            try { diagnostic.put("link", Os.readlink("/proc/self/fd/" + copy.getFd())); }
            catch (Exception error) { diagnostic.put("readlink_failure", error.toString()); }
            byte[] header = new byte[12];
            diagnostic.put("pread_bytes", Os.pread(copy.getFileDescriptor(), header, 0, header.length, 0));
            try (FileInputStream reopened = new FileInputStream("/proc/self/fd/" + copy.getFd())) {
                diagnostic.put("reopen_bytes", reopened.read(header));
            } catch (Exception error) { diagnostic.put("reopen_failure", error.toString()); }
        }
        result.put(name + "_descriptor", diagnostic);
        Log.i("PlaybackSampleTest", name + " descriptor diagnostic: " + diagnostic);
        require(diagnostic.getInt("pread_bytes") == 12, "authorized descriptor must be readable");
        if (name.equals("provider_file")) {
            require(diagnostic.getInt("process_uid") != diagnostic.getInt("file_uid"), "provider must run under another UID");
            require(diagnostic.optString("reopen_failure").contains("EACCES"), "provider fixture must deny path reopening");
        }
    }

    private Bitmap uiAutomationScreenshot() {
        Bitmap image = automation.takeScreenshot();
        require(image != null, "UI screenshot unavailable");
        return image;
    }
    private void surface(String name, boolean gray) throws Exception {
        SurfaceView view = main(() -> (SurfaceView) find("video"));
        Bitmap image = main(() -> Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888));
        CountDownLatch done = new CountDownLatch(1);
        int[] code = { -1 };
        main(() -> { PixelCopy.request(view, image, value -> { code[0] = value; done.countDown(); }, new Handler(Looper.getMainLooper())); return null; });
        require(done.await(5, TimeUnit.SECONDS) && code[0] == PixelCopy.SUCCESS, "actual Surface copy failed: " + code[0]);
        double brightness = 0, chroma = 0;
        int count = 0;
        for (int y = image.getHeight()/4; y < image.getHeight()*3/4; y += 4) {
            for (int x = image.getWidth()/4; x < image.getWidth()*3/4; x += 4) {
                int color = image.getPixel(x, y), r = (color >> 16) & 255, g = (color >> 8) & 255, b = color & 255;
                brightness += (r + g + b) / 3.0;
                chroma += Math.max(r, Math.max(g,b)) - Math.min(r, Math.min(g,b)); count++;
            }
        }
        brightness /= count; chroma /= count;
        require(brightness > 20, "Surface is black: " + brightness);
        require(gray ? chroma < 4 : chroma > 20, "Surface effect mismatch: " + chroma);
        result.put(name, new JSONObject().put("brightness", brightness).put("chroma", chroma));
        save(image, name);
    }
    private void save(Bitmap image, String name) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(new File(output, name))) {
            require(image.compress(Bitmap.CompressFormat.PNG, 100, stream), "PNG encoding");
        } finally { image.recycle(); }
    }
    private void wraps(int expected, long timeout) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout, previous = position();
        int wraps = 0;
        while (SystemClock.elapsedRealtime() < end && wraps < expected) {
            healthy();
            long current = position();
            if (current + 500 < previous) wraps++;
            previous = current;
            SystemClock.sleep(70);
        }
        require(wraps == expected, "loop boundary count " + wraps + " instead of " + expected);
    }
    private void forwardProgress(String label) throws Exception {
        // Clearing a segment performs a flushing seek. Loop=OFF acknowledges configuration,
        // while a later advancing playhead confirms output resumed before the next control.
        long before = position();
        await(label, 5_000, () -> text("phase").equals("PLAYING") && position() > before + 300);
    }
    private File newFile(File directory, Set<String> before) {
        Set<String> added = names(directory); added.removeAll(before);
        require(added.size() == 1, "expected one new file: " + added);
        return new File(directory, added.iterator().next());
    }
    private Set<String> names(File directory) { String[] files = directory.list(); return new HashSet<>(files == null ? java.util.Collections.emptyList() : Arrays.asList(files)); }
    private void check(String name) { checks.put(name); Log.i("PlaybackSampleTest", "PASS " + name); }
    private void healthy() throws Exception { require(text("failure").isEmpty(), text("failure")); }
    private void await(String label, long timeout, Callable<Boolean> condition) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < end) {
            healthy();
            if (condition.call()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(label + " timed out; phase=" + text("phase") + ", position=" + text("position") + ", message=" + text("message"));
    }
    private long position() throws Exception { String value = text("position"); return value.isEmpty() ? 0 : Long.parseLong(value.split("/")[0]); }
    private String text(String name) throws Exception { return main(() -> ((TextView)find(name)).getText().toString()); }
    private boolean enabled(String name) throws Exception { return main(() -> find(name).isEnabled()); }
    private boolean checked(String name) throws Exception { return main(() -> ((CheckBox)find(name)).isChecked()); }
    private void click(String name) throws Exception { main(() -> { View view = find(name); require(view.isEnabled(), "disabled control " + name); require(view.performClick(), "unhandled control " + name); return null; }); }
    private View find(String name) { int id = getTargetContext().getResources().getIdentifier(name, "id", getTargetContext().getPackageName()); View view = host.findViewById(id); require(view != null, "missing view " + name); return view; }
    private <T> T main(Callable<T> action) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try { value.set(action.call()); } catch (Throwable failure) { error.set(failure); }
            finally { done.countDown(); }
        });
        require(done.await(10, TimeUnit.SECONDS), "main-thread operation exceeded 10 seconds");
        if (error.get() != null) throw new Exception("main-thread operation failed", error.get());
        return value.get();
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
