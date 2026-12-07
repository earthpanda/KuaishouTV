package com.ai.playback.capturetest;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import com.ai.playback.*;
import com.ai.playback.internal.NativeSession;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import kotlin.ResultKt;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.*;

/** Uses the actual Kotlin session/JNI/GL code and Bitmap conversion from the tested AAR.
 * Silent pure-video fixtures; no business APK installation or device configuration changes. */
public final class FrameCaptureShell {
    private static Handler main;
    private static NativeSession session;
    private static File directory;
    private static Context mediaContext;
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static <T> T onMain(Callable<T> call) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        main.post(() -> { try { result.complete(call.call()); } catch (Throwable e) { result.completeExceptionally(e); } });
        return result.get(7, TimeUnit.SECONDS);
    }
    private static PlaybackSnapshot state() throws Exception { return onMain(() -> session.getState().getValue()); }
    private static PlaybackSnapshot waitFor(Predicate<PlaybackSnapshot> condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        do {
            PlaybackSnapshot s = state();
            check(s.getFailure() == null, "no playback failure: " + s.getFailure());
            if (condition.test(s)) return s;
            Thread.sleep(15);
        } while (System.nanoTime() < end);
        throw new AssertionError("state deadline: " + state());
    }
    private static final class Pending<T> implements Continuation<T> {
        final CompletableJob job = JobKt.Job(null);
        final CompletableFuture<T> future = new CompletableFuture<>();
        public CoroutineContext getContext() { return job.plus(Dispatchers.getMain()); }
        @SuppressWarnings("unchecked") public void resumeWith(Object result) {
            try { ResultKt.throwOnFailure(result); future.complete((T) result); }
            catch (Throwable e) { future.completeExceptionally(e); }
        }
        void returned(Object result) { if (result != IntrinsicsKt.getCOROUTINE_SUSPENDED()) resumeWith(result); }
        T await() throws Exception { return future.get(7, TimeUnit.SECONDS); }
    }
    private static Pending<VideoFrame> beginCapture() {
        Pending<VideoFrame> pending = new Pending<>();
        try { pending.returned(session.captureFrame(pending)); }
        catch (Throwable e) { pending.future.completeExceptionally(e); }
        return pending;
    }
    private static VideoFrame capture() throws Exception { return onMain(FrameCaptureShell::beginCapture).await(); }
    private static Throwable failure(Pending<?> request) throws Exception {
        try { request.await(); throw new AssertionError("expected capture failure"); }
        catch (ExecutionException e) { return e.getCause(); }
        catch (CancellationException e) { return e; }
    }
    private static void command(int kind, long value, double scalar, long end) throws Exception {
        check(onMain(() -> session.command(kind, value, scalar, end)) instanceof CommandResult.Accepted, "command " + kind);
    }
    private static void load(String name, VideoEffect effect) throws Exception {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(directory, name), ParcelFileDescriptor.MODE_READ_ONLY)) {
            check(onMain(() -> session.load(fd, null, false,
                new PlaybackOptions(DecoderMode.HARDWARE_ONLY, effect, false, 0))) instanceof CommandResult.Accepted, "load");
        }
        // Decoder diagnostics are published on the existing 500ms tick, independently of
        // PAUSED/media-info. Wait for that evidence instead of reading an empty new-source list.
        waitFor(s -> s.getPhase() == PlaybackPhase.PAUSED && s.getMediaInfo() != null &&
            s.getDecoders().stream().anyMatch(d -> d.getVideo() && d.getHardware()));
        check(state().getDecoders().stream().anyMatch(d -> d.getVideo() && d.getHardware()), "actual hardware decoder");
    }
    private static int[] corners(Bitmap b) {
        return new int[] { b.getPixel(b.getWidth()/4, b.getHeight()/4), b.getPixel(b.getWidth()*3/4, b.getHeight()/4),
            b.getPixel(b.getWidth()/4, b.getHeight()*3/4), b.getPixel(b.getWidth()*3/4, b.getHeight()*3/4) };
    }
    private static void png(String name, VideoFrame frame, boolean gray) throws Exception {
        Bitmap bitmap = frame.toBitmap();
        try {
            int[] colors = corners(bitmap);
            for (int c : colors) {
                int r=(c>>16)&255, g=(c>>8)&255, b=c&255;
                if (gray) check(Math.abs(r-g) <= 1 && Math.abs(g-b) <= 1, "captured grayscale pixels");
            }
            if (!gray) check(((colors[0]>>16)&255) > ((colors[0]>>8)&255)+80, "red upper left remains upright");
            File file = new File(directory, name + ".png");
            try (FileOutputStream output = new FileOutputStream(file)) {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "encode PNG");
            }
            Bitmap decoded = BitmapFactory.decodeFile(file.getAbsolutePath());
            check(decoded != null && decoded.sameAs(bitmap), "lossless PNG round trip");
            decoded.recycle();
            System.out.println("CAPTURE_PNG " + name + " " + frame.getWidth() + " " + frame.getHeight() + " " + frame.getPositionNs());
        } finally { bitmap.recycle(); }
    }
    private static void transforms() {
        byte[] rgba = new byte[4*2*4];
        int[] labels = {0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffff00};
        for (int y=0; y<2; ++y) for (int x=0; x<4; ++x) {
            int c=labels[y*2+x/2], p=(y*4+x)*4;
            rgba[p]=(byte)(c>>16); rgba[p+1]=(byte)(c>>8); rgba[p+2]=(byte)c; rgba[p+3]=(byte)255;
        }
        int[][] expected = {{0,1,2,3}, {2,0,3,1}, {3,2,1,0}, {1,3,0,2},
            {1,0,3,2}, {2,3,0,1}, {0,2,1,3}, {3,1,2,0}};
        for (int i=0; i<8; ++i) {
            VideoFrame frame = new VideoFrame(1, 0, 4, 2, "2\t1\t"+i+"\t1\t0\t0\t1\t0\t0", rgba);
            Bitmap bitmap = frame.toBitmap();
            try {
                int[] actual=corners(bitmap);
                for (int p=0; p<4; ++p) check(actual[p]==labels[expected[i][p]], "orientation golden "+i+" corner "+p);
                check(frame.getPixelAspectRatioNumerator() == ((i==1||i==3||i==6||i==7)?1:2), "oriented PAR");
            } finally { bitmap.recycle(); }
        }
        Bitmap flipped = new VideoFrame(1,0,4,2,"1\t1\t0\t1\t0\t0\t-1\t0\t0",rgba).toBitmap();
        try { check(corners(flipped)[0]==labels[2], "sample affine vertical flip"); } finally { flipped.recycle(); }
        System.out.println("PASS: eight orientation goldens, sample affine and pixel aspect");
    }

    private static void mediaStore(VideoFrame frame) throws Exception {
        if (mediaContext == null) return;
        // This optional path loads the actual adopting project's compiled adapter, not a test copy.
        Class<?> type = Class.forName("com.ai.justsoso.support.media.FramePngWriter");
        String folder="PlaybackCaptureTest_"+Long.toHexString(System.nanoTime());
        Object writer=type.getConstructor(Context.class,String.class).newInstance(mediaContext,folder);
        java.lang.reflect.Method save=type.getMethod("save",VideoFrame.class,Continuation.class);
        Pending<Object> pending=onMain(() -> {
            Pending<Object> p=new Pending<>();
            p.returned(save.invoke(writer,frame,p)); return p;
        });
        Object saved=pending.await();
        android.net.Uri uri=android.net.Uri.parse((String)saved.getClass().getMethod("getUri").invoke(saved));
        try {
            try (android.database.Cursor cursor=mediaContext.getContentResolver().query(uri,
                    new String[]{"is_pending","mime_type","width","height","_size"},null,null,null)) {
                check(cursor!=null&&cursor.moveToFirst(),"published PNG row exists");
                check(cursor.getInt(0)==0 && "image/png".equals(cursor.getString(1)),"PNG published after close");
                check(cursor.getInt(2)==frame.getWidth()&&cursor.getInt(3)==frame.getHeight()&&cursor.getLong(4)>0,"saved dimensions/bytes");
            }
            Bitmap actual;
            try (InputStream stream=mediaContext.getContentResolver().openInputStream(uri)) { actual=BitmapFactory.decodeStream(stream); }
            Bitmap expected=frame.toBitmap();
            try { check(actual!=null&&actual.sameAs(expected),"actual MediaStore PNG matches captured pixels"); }
            finally { if(actual!=null)actual.recycle(); expected.recycle(); }
            System.out.println("PASS: actual app FramePngWriter MediaStore encode/close/publish/readback PNG");
        } finally {
            check(mediaContext.getContentResolver().delete(uri,null,null)==1,"delete only task-owned test image");
        }
        Pending<Object> cancelled=onMain(() -> {
            Pending<Object> p=new Pending<>();
            p.returned(save.invoke(writer,frame,p)); p.job.cancel(null); return p;
        });
        check(failure(cancelled) instanceof CancellationException,"save preserves coroutine cancellation");
        // Wait for cooperative worker cleanup; any image that crossed the documented commit boundary
        // must be a valid completed PNG, never an IS_PENDING orphan. Clean only this unique test folder.
        Thread.sleep(150);
        try (android.database.Cursor cursor=mediaContext.getContentResolver().query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id","is_pending"},"relative_path=?",new String[]{"Pictures/"+folder+"/"},null)) {
            if(cursor!=null)while(cursor.moveToNext()) {
                check(cursor.getInt(1)==0,"cancel leaves no pending orphan");
                mediaContext.getContentResolver().delete(android.content.ContentUris.withAppendedId(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,cursor.getLong(0)),null,null);
            }
        }
        System.out.println("PASS: app PNG save cancellation and task-owned cleanup");
    }
    private static void verify() throws Exception {
        transforms();
        HandlerThread consumer = new HandlerThread("capture-surface-verifier"); consumer.start();
        ImageReader output = ImageReader.newInstance(320, 240, PixelFormat.RGBA_8888, 3);
        AtomicInteger pictures = new AtomicInteger();
        output.setOnImageAvailableListener(reader -> { try (Image image = reader.acquireLatestImage()) {
            if (image != null) pictures.incrementAndGet();
        } }, new Handler(consumer.getLooper()));
        session = onMain(NativeSession::new);
        try {
            Throwable noFrame = failure(onMain(FrameCaptureShell::beginCapture));
            check(noFrame instanceof FrameCaptureException && ((FrameCaptureException)noFrame).getCode()==FrameCaptureError.NO_FRAME, "no-frame typed error");
            check(onMain(() -> session.surface(output.getSurface())) instanceof CommandResult.Accepted, "surface");
            load("capture.mp4", VideoEffect.NONE);
            VideoFrame first = capture();
            png("color", first, false);
            mediaStore(first);
            for (int i=0; i<32; ++i) check(capture().getPositionNs()==first.getPositionNs(), "paused capture stays on exact frame");
            System.out.println("PASS: 32 consecutive completed captures admit the next request immediately");
            Pending<?>[] concurrent = onMain(() -> new Pending<?>[] { beginCapture(), beginCapture() });
            concurrent[0].await();
            Throwable busy = failure(concurrent[1]);
            check(busy instanceof FrameCaptureException && ((FrameCaptureException)busy).getCode()==FrameCaptureError.BUSY, "one request admitted");
            try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(new File(directory,"capture.mp4"),ParcelFileDescriptor.MODE_READ_ONLY)) {
                Pending<VideoFrame> changed=onMain(() -> {
                    Pending<VideoFrame> p=beginCapture();
                    check(session.load(fd,null,false,new PlaybackOptions(DecoderMode.HARDWARE_ONLY,VideoEffect.NONE,false,0))
                        instanceof CommandResult.Accepted,"source replacement queued");
                    return p;
                });
                check(failure(changed) instanceof CancellationException,"source replacement cancels old frame");
            }
            waitFor(s -> s.getGeneration()!=first.getGeneration()&&s.getPhase()==PlaybackPhase.PAUSED&&s.getMediaInfo()!=null);
            check(capture().getGeneration()!=first.getGeneration(),"new-source screenshot cannot return old generation");
            command(9,1,0,-1); waitFor(s -> s.getVideoEffect()==VideoEffect.GRAYSCALE);
            png("paused-effect", capture(), false); // Desired parameter must not recolor an old displayed sample.
            command(12,0,0,-1);
            PlaybackSnapshot stepped = waitFor(s -> s.getFrameStep()==FrameStepStatus.COMPLETE);
            VideoFrame gray=capture();
            check(gray.getPositionNs()==stepped.getFramePositionNs(), "capture timestamp equals actual sink frame");
            png("gray", gray, true);
            command(5,0,2,-1); waitFor(s -> s.getSpeed()==2);
            command(11,200,0,1000); waitFor(s -> s.getLoop()!=null);
            command(1,0,0,-1); waitFor(s -> s.getPhase()==PlaybackPhase.PLAYING);
            for (int i=0; i<8; ++i) {
                Thread.sleep(120);
                VideoFrame f=capture();
                check(f.getPositionNs()>=200_000_000L && f.getPositionNs()<1_000_000_000L, "current 2x A-B frame");
                check(state().getSpeed()==2 && state().getLoop()!=null && state().getPhase()==PlaybackPhase.PLAYING, "capture preserves play/rate/loop");
            }
            check(pictures.get() > 15, "Surface continues receiving GPU frames");
            command(2,0,0,-1); waitFor(s -> s.getPhase()==PlaybackPhase.PAUSED);
            Pending<VideoFrame> cancelled = onMain(() -> { Pending<VideoFrame> p=beginCapture(); p.job.cancel(null); return p; });
            check(failure(cancelled) instanceof CancellationException, "caller cancellation");
            Thread.sleep(80); capture();
            Pending<VideoFrame> stopped = onMain(() -> { Pending<VideoFrame> p=beginCapture(); session.command(3,0,0,-1); return p; });
            check(failure(stopped) instanceof CancellationException, "stop invalidates capture");
            waitFor(s -> s.getPhase()==PlaybackPhase.IDLE);
            load("capture-rotate.mp4", VideoEffect.NONE);
            VideoFrame rotated=capture();
            check(rotated.getWidth()==240 && rotated.getHeight()==320, "rotation metadata changes raster orientation");
            Bitmap rotation=rotated.toBitmap();
            try (FileOutputStream stream=new FileOutputStream(new File(directory,"rotated.png"))) {
                check(rotation.compress(Bitmap.CompressFormat.PNG,100,stream), "rotated PNG");
            } finally { rotation.recycle(); }
            System.out.println("CAPTURE_PNG rotated " + rotated.getWidth()+" "+rotated.getHeight()+" "+rotated.getPositionNs());
            Pending<VideoFrame> replaced=onMain(() -> {
                Pending<VideoFrame> p=beginCapture(); session.surface(null); return p;
            });
            check(failure(replaced) instanceof CancellationException, "detach invalidates capture");
            final int beforeAttach=pictures.get();
            onMain(() -> session.surface(output.getSurface()));
            waitFor(s -> s.getPhase()==PlaybackPhase.PAUSED && pictures.get()>beforeAttach); capture();
            Pending<VideoFrame> released=onMain(() -> {
                Pending<VideoFrame> p=beginCapture(); session.close(); return p;
            });
            check(failure(released) instanceof CancellationException, "close invalidates capture");
            waitFor(s -> s.getPhase()==PlaybackPhase.RELEASED);
            System.out.println("PASS: production Kotlin/JNI hardware GPU frame capture, exact PTS, paused filter, PNG, 2x loop, busy/cancel/source/stop/detach/close");
        } finally {
            onMain(() -> { session.close(); return null; });
            output.close(); consumer.quitSafely(); consumer.join(2000);
        }
    }

    public static void startInApp(Context context, java.util.function.Consumer<String> status) {
        directory=context.getFilesDir(); main=new Handler(Looper.getMainLooper()); mediaContext=context.getApplicationContext();
        new Thread(() -> {
            try {
                for(String name:new String[]{"capture.mp4","capture-rotate.mp4"})
                    try(InputStream input=context.getAssets().open(name); FileOutputStream output=new FileOutputStream(new File(directory,name))) {
                        byte[] buffer=new byte[32768]; int count;
                        while((count=input.read(buffer))!=-1)output.write(buffer,0,count);
                    }
                try(java.io.PrintStream log=new java.io.PrintStream(new File(directory,"capture.log"),"UTF-8")) {
                    System.setOut(log); System.setErr(log);
                    try {
                        for(String name:new String[]{"c++_shared","gstreamer_android","playback_native"}) System.loadLibrary(name);
                        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);
                        init.setAccessible(true); init.invoke(null,context.getApplicationContext());
                        verify();
                        try(FileOutputStream result=new FileOutputStream(new File(directory,"capture.status"))) { result.write("PASS".getBytes("UTF-8")); }
                        main.post(() -> status.accept("PASS: GPU screenshots and PNG save verified. Safe to leave."));
                    } catch(Throwable e) {
                        e.printStackTrace();
                        try(FileOutputStream result=new FileOutputStream(new File(directory,"capture.status"))) { result.write("FAIL".getBytes("UTF-8")); }
                        main.post(() -> status.accept("FAIL: see capture.log"));
                    }
                }
            } catch(Throwable e) { android.util.Log.e("CaptureTest","test setup failed",e); main.post(() -> status.accept("FAIL: test setup")); }
        },"capture-app-verifier").start();
    }

    public static void main(String[] args) throws Exception {
        directory = new File(args[0]);
        Looper.prepareMainLooper(); main = new Handler(Looper.getMainLooper());
        Context context = new ContextWrapper(null) {
            public File getFilesDir() { return directory; }
            public File getCacheDir() { return directory; }
            public Context getApplicationContext() { return this; }
            public ClassLoader getClassLoader() { return FrameCaptureShell.class.getClassLoader(); }
        };
        for (String name : new String[]{"libc++_shared.so","libgstreamer_android.so","libplayback_native.so"})
            System.load(new File(directory,name).getAbsolutePath());
        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);
        init.setAccessible(true); init.invoke(null,context);
        new Thread(() -> { try { verify(); System.exit(0); } catch(Throwable e) { e.printStackTrace(); System.exit(1); } },"capture-verifier").start();
        Looper.loop();
    }
}
