package com.ai.playback.exporttest;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import com.ai.playback.*;
import com.ai.playback.internal.NativeSession;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.ResultKt;
import kotlin.Unit;
import kotlin.coroutines.*;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlin.jvm.functions.Function2;
import kotlinx.coroutines.*;

/** Actual SDK MediaExtractor/codec/EGL/muxer, plus concurrent production GStreamer GPU playback. */
public final class ClipExportShell {
    private static File directory;
    private static Handler main;
    private static void check(boolean value,String message) { if(!value) throw new AssertionError(message); }
    private static <T> T onMain(Callable<T> action) throws Exception {
        CompletableFuture<T> future=new CompletableFuture<>();
        main.post(()->{try{future.complete(action.call());}catch(Throwable e){future.completeExceptionally(e);}});
        return future.get(10,TimeUnit.SECONDS);
    }
    private static final class Pending implements Continuation<ClipExportResult> {
        final CompletableJob job=JobKt.Job(null);
        final CompletableFuture<ClipExportResult> result=new CompletableFuture<>();
        public CoroutineContext getContext(){return job.plus(Dispatchers.getMain());}
        public void resumeWith(Object value){try{ResultKt.throwOnFailure(value);result.complete((ClipExportResult)value);}
            catch(Throwable e){result.completeExceptionally(e);}}
        void returned(Object value){if(value!=IntrinsicsKt.getCOROUTINE_SUSPENDED())resumeWith(value);}
        ClipExportResult await() throws Exception{return result.get(35,TimeUnit.SECONDS);}
    }
    private static Pending begin(ParcelFileDescriptor source,ParcelFileDescriptor output,ClipExportRequest request,
        Function2<Integer,Continuation<? super Unit>,Object> progress) throws Exception {
        return begin(source,output,request,null,progress);
    }
    private static Pending begin(ParcelFileDescriptor source,ParcelFileDescriptor output,ClipExportRequest request,
        VideoEffect effect,Function2<Integer,Continuation<? super Unit>,Object> progress) throws Exception {
        return onMain(()->{Pending p=new Pending();try{
            // Null deliberately exercises the pre-existing JVM method and request constructor.
            p.returned(effect==null ? VideoClipExporter.INSTANCE.export(source,output,request,progress,p) :
                VideoClipExporter.INSTANCE.export(source,output,request,effect,progress,p));}
            catch(Throwable e){p.result.completeExceptionally(e);}return p;});
    }
    private static Throwable failure(Pending p) throws Exception {
        try{p.await();throw new AssertionError("expected failure");}catch(ExecutionException e){return e.getCause();}
        catch(CancellationException cancelled){return cancelled;}
    }
    private static void code(Throwable failure,ClipExportError code){check(failure instanceof ClipExportException &&
        ((ClipExportException)failure).getCode()==code,"expected "+code+", got "+failure);}
    private static ParcelFileDescriptor input(String name) throws Exception {
        return ParcelFileDescriptor.open(new File(directory,name),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    private static ParcelFileDescriptor output(String name) throws Exception {
        return ParcelFileDescriptor.open(new File(directory,name),ParcelFileDescriptor.MODE_READ_WRITE|ParcelFileDescriptor.MODE_CREATE|ParcelFileDescriptor.MODE_TRUNCATE);
    }
    private static ClipExportResult export(String source,String target,Integer audio,int count) throws Exception {
        return export(source,target,audio,count,null,null);
    }
    private static ClipExportResult export(String source,String target,Integer audio,int count,VideoEffect effect,
        Runnable afterStarted) throws Exception {
        AtomicInteger last=new AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicReference<Thread> worker=new java.util.concurrent.atomic.AtomicReference<>();
        try(ParcelFileDescriptor in=input(source);ParcelFileDescriptor out=output(target)){
            ClipExportResult result=begin(in,out,new ClipExportRequest(1137,4479,audio,count),effect,(percent,continuation)->{
                check(percent>=last.get() && percent>=0 && percent<=100,"monotonic progress");last.set(percent);
                worker.compareAndSet(null,Thread.currentThread());
                check(worker.get()==Thread.currentThread(),"codec/EGL worker confined across suspending progress");
                if(percent==0 && afterStarted!=null)afterStarted.run();
                main.post(()->IntrinsicsKt.intercepted(continuation).resumeWith(Unit.INSTANCE));
                return IntrinsicsKt.getCOROUTINE_SUSPENDED();
            }).await();
            check(last.get()==100 && result.getVideoFrames()>60,"completion and real encoded frames");
            check(result.getFirstVideoPositionUs()>=1137000 && result.getFirstVideoPositionUs()<1200000 &&
                result.getLastVideoPositionUs()<4479000,"non-keyframe boundaries");
            check(!result.getVideoDecoder().contains("android") && !result.getVideoEncoder().contains("android"),"hardware names");
            System.out.println("EXPORT "+target+" "+result);
            return result;
        }
    }
    private static void cancellationAndBusy() throws Exception {
        for(VideoEffect effect:VideoEffect.values())cancellationAndBusy(effect);
    }
    private static void cancellationAndBusy(VideoEffect effect) throws Exception {
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        try(ParcelFileDescriptor in=input("source.mp4");ParcelFileDescriptor out=output("cancel.mp4");
            ParcelFileDescriptor other=output("busy.mp4")){
            Pending running=begin(in,out,new ClipExportRequest(0,7000,1,2),effect,(percent,c)->{
                if(percent==0){started.countDown();try{check(release.await(5,TimeUnit.SECONDS),"release test gate");}
                    catch(InterruptedException e){throw new RuntimeException(e);}}return Unit.INSTANCE;});
            check(started.await(7,TimeUnit.SECONDS),"export acquired actual codec resources");
            VideoEffect otherEffect=effect==VideoEffect.NONE?VideoEffect.GRAYSCALE:VideoEffect.NONE;
            try{code(failure(begin(in,other,new ClipExportRequest(0,2000,0,2),otherEffect,(p,c)->Unit.INSTANCE)),ClipExportError.BUSY);
                running.job.cancel(new CancellationException("test cancel"));}
            finally{release.countDown();}
            check(failure(running) instanceof CancellationException,"cancellation after real resource admission");
        }
        try(ParcelFileDescriptor in=input("source.mp4");ParcelFileDescriptor out=output("invalid.mp4")){
            code(failure(begin(in,out,new ClipExportRequest(500,100,0,2),(p,c)->Unit.INSTANCE)),ClipExportError.INVALID_RANGE);
        }
        try(ParcelFileDescriptor in=input("source.mp4");ParcelFileDescriptor out=output("catalog.mp4")){
            code(failure(begin(in,out,new ClipExportRequest(100,1000,0,1),(p,c)->Unit.INSTANCE)),ClipExportError.UNSUPPORTED_SOURCE);
        }
        try(ParcelFileDescriptor in=input("source.mp4")){
            code(failure(begin(in,in,new ClipExportRequest(100,1000,0,2),(p,c)->Unit.INSTANCE)),ClipExportError.INVALID_FILE);
        }
        for(Thread thread:Thread.getAllStackTraces().keySet())check(!thread.getName().equals("ClipFrames"),"callback thread joined");
        System.out.println("PASS: "+effect+" real cancellation, cross-effect BUSY, invalid range/catalog, same-file protection and callback release");
    }
    private static void concurrentPlayback() throws Exception {
        Context context=new ContextWrapper(null){public File getFilesDir(){return directory;}public File getCacheDir(){return directory;}
            public Context getApplicationContext(){return this;}public ClassLoader getClassLoader(){return ClipExportShell.class.getClassLoader();}};
        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);
        init.setAccessible(true);init.invoke(null,context);
        NativeSession session=onMain(NativeSession::new);
        ImageReader surface=ImageReader.newInstance(320,240,PixelFormat.RGBA_8888,3);
        AtomicInteger frames=new AtomicInteger();
        surface.setOnImageAvailableListener(reader->{try(Image image=reader.acquireLatestImage()){if(image!=null)frames.incrementAndGet();}},main);
        try{
            check(onMain(()->session.surface(surface.getSurface())) instanceof CommandResult.Accepted,"playback surface");
            try(ParcelFileDescriptor in=input("silent.mp4")){
                check(onMain(()->session.load(in,null,false,new PlaybackOptions(DecoderMode.HARDWARE_ONLY,VideoEffect.GRAYSCALE,true,0)))
                    instanceof CommandResult.Accepted,"playback load");
            }
            long deadline=SystemClock.elapsedRealtime()+7000;
            while(onMain(()->session.getState().getValue().getPhase())!=PlaybackPhase.PLAYING){
                check(SystemClock.elapsedRealtime()<deadline,"playback prepared");Thread.sleep(20);
            }
            check(onMain(()->session.command(NativeSession.LOOP,500,0,2500)) instanceof CommandResult.Accepted,"A-B loop");
            Thread.sleep(150);
            check(onMain(()->session.command(NativeSession.RATE,0,2,0)) instanceof CommandResult.Accepted,"2x playback");
            int before=frames.get();
            export("source.mp4","concurrent.mp4",1,2);
            java.util.concurrent.atomic.AtomicReference<VideoEffect> selected=new java.util.concurrent.atomic.AtomicReference<>(VideoEffect.GRAYSCALE);
            export("source.mp4","gray-concurrent.mp4",1,2,selected.get(),()->{
                selected.set(VideoEffect.NONE); // Mutate the caller's next choice after task admission.
                try{check(onMain(()->session.command(NativeSession.EFFECT,VideoEffect.NONE.ordinal(),0,0))
                    instanceof CommandResult.Accepted,"toggle playback effect while exporting");}
                catch(Exception error){throw new RuntimeException(error);}
            });
            Thread.sleep(300);
            PlaybackSnapshot state=onMain(()->session.getState().getValue());
            check(state.getFailure()==null && state.getPhase()==PlaybackPhase.PLAYING && state.getSpeed()==2 &&
                state.getLoop()!=null && state.getLoop().getStartMs()==500 && state.getVideoEffect()==VideoEffect.NONE,
                "playback state/effect survives independent export");
            check(frames.get()>before+5,"GPU output continues through independent EGL teardown");
            System.out.println("PASS: simultaneous production GPU effect toggle/2x/A-B playback; export keeps captured grayscale");
        }finally{
            onMain(()->{session.close();return null;});
            // Native thread teardown is asynchronous; wait for its actual completion.
            CountDownLatch done=new CountDownLatch(1);
            onMain(()->{Object result=session.awaitReleased(new Continuation<Unit>(){
                public CoroutineContext getContext(){return Dispatchers.getMain();}
                public void resumeWith(Object result){done.countDown();}
            });if(result!=IntrinsicsKt.getCOROUTINE_SUSPENDED())done.countDown();return null;});
            check(done.await(7,TimeUnit.SECONDS),"playback fully released");surface.close();
        }
    }
    private static void verify() throws Exception {
        if(Boolean.getBoolean("clip.probe.encoders"))probeEncoders();
        export("source.mp4","track-one.mp4",1,2);
        export("source.mp4","track-zero.mp4",0,2);
        export("source.mp4","omit-audio.mp4",null,2);
        export("rotated.mp4","rotated-out.mp4",1,2);
        export("silent.mp4","silent-out.mp4",null,0);
        export("source.mp4","gray-track-one.mp4",1,2,VideoEffect.GRAYSCALE,null);
        export("source.mp4","gray-track-zero.mp4",0,2,VideoEffect.GRAYSCALE,null);
        export("source.mp4","gray-omit-audio.mp4",null,2,VideoEffect.GRAYSCALE,null);
        export("rotated.mp4","gray-rotated-out.mp4",1,2,VideoEffect.GRAYSCALE,null);
        export("silent.mp4","gray-silent-out.mp4",null,0,VideoEffect.GRAYSCALE,null);
        cancellationAndBusy();
        concurrentPlayback();
        System.out.println("PASS: production precise clip export");
    }
    public static void main(String[] args) throws Exception {
        directory=new File(args[0]);Looper.prepareMainLooper();main=new Handler(Looper.getMainLooper());
        for(String library:new String[]{"libc++_shared.so","libgstreamer_android.so","libplayback_native.so"})System.load(new File(directory,library).getAbsolutePath());
        new Thread(()->{try{verify();System.exit(0);}catch(Throwable e){e.printStackTrace();System.exit(1);}},"clip-verifier").start();
        Looper.loop();
    }

    public static void startInApp(Context context,java.util.function.Consumer<String> status) {
        directory=context.getFilesDir();main=new Handler(Looper.getMainLooper());
        new Thread(()->{
            try(PrintStream log=new PrintStream(new File(directory,"clip.log"),"UTF-8")){
                System.setOut(log);System.setErr(log);
                try{
                    for(String name:new String[]{"source.mp4","silent.mp4","rotated.mp4"})
                        try(InputStream in=context.getAssets().open(name);OutputStream out=new FileOutputStream(new File(directory,name))){
                            byte[] buffer=new byte[32768];int count;while((count=in.read(buffer))!=-1)out.write(buffer,0,count);
                        }
                    for(String library:new String[]{"c++_shared","gstreamer_android","playback_native"})System.loadLibrary(library);
                    verify();
                    Class.forName("com.ai.playback.exporttest.ClipExportActivity")
                        .getMethod("verifyWriter",Context.class,File.class).invoke(null,context,directory);
                    try(OutputStream out=new FileOutputStream(new File(directory,"clip.status"))){out.write("PASS".getBytes("UTF-8"));}
                    main.post(()->status.accept("PASS: precise GPU clips and MediaStore save/cancel verified."));
                }catch(Throwable error){
                    error.printStackTrace();
                    try(OutputStream out=new FileOutputStream(new File(directory,"clip.status"))){out.write("FAIL".getBytes("UTF-8"));}
                    main.post(()->status.accept("FAIL: see clip.log"));
                }
            }catch(Throwable error){android.util.Log.e("ClipTest","test setup",error);main.post(()->status.accept("FAIL: setup"));}
        },"clip-app-verifier").start();
    }

    private static void probeEncoders() throws Exception {
        android.media.MediaExtractor extract=new android.media.MediaExtractor();
        try(ParcelFileDescriptor fd=input("source.mp4")){
            extract.setDataSource(fd.getFileDescriptor());
            android.media.MediaFormat source=extract.getTrackFormat(0);
            System.out.println("PROBE source "+source);
            android.media.MediaFormat target=android.media.MediaFormat.createVideoFormat("video/avc",320,240);
            target.setInteger("color-format",android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            target.setInteger("bitrate",source.containsKey("bitrate")?source.getInteger("bitrate"):1000000);
            target.setInteger("frame-rate",source.containsKey("frame-rate")?source.getInteger("frame-rate"):30);
            target.setInteger("i-frame-interval",1);target.setInteger("profile",1);
            for(String key:new String[]{"color-standard","color-range","color-transfer"})if(source.containsKey(key))target.setInteger(key,source.getInteger(key));
            System.out.println("PROBE target "+target);
            for(android.media.MediaCodecInfo info:new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                if(!info.isEncoder() || !info.isHardwareAccelerated() || !java.util.Arrays.asList(info.getSupportedTypes()).contains("video/avc"))continue;
                android.media.MediaCodec codec=null;
                try{codec=android.media.MediaCodec.createByCodecName(info.getName());codec.configure(target,null,null,android.media.MediaCodec.CONFIGURE_FLAG_ENCODE);
                    System.out.println("PROBE configured "+info.getName());}
                catch(android.media.MediaCodec.CodecException e){System.out.println("PROBE configure failure "+info.getName()+" "+e.getDiagnosticInfo()+" "+e.getErrorCode());}
                finally{if(codec!=null)codec.release();}
            }
        }finally{extract.release();}
    }
}
