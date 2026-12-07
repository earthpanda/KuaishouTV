package com.ai.playback.recordtest;

import android.content.*;
import android.graphics.*;
import android.media.*;
import android.os.*;
import com.ai.playback.*;
import com.ai.playback.internal.NativeSession;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import kotlin.ResultKt;
import kotlin.coroutines.*;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.*;

/** Actual production session/JNI, hardware decode → final GPU display callback → hardware encode.
 * PCM is tapped at the production AAudio output, not a test decoder or an offline effect replay. */
public final class OutputRecordingShell {
    static Handler main;
    static NativeSession session;
    static File directory;
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static <T>T onMain(Callable<T> call)throws Exception{
        CompletableFuture<T> result=new CompletableFuture<>();
        main.post(()->{try{result.complete(call.call());}catch(Throwable e){result.completeExceptionally(e);}});
        return result.get(8,TimeUnit.SECONDS);
    }
    static PlaybackSnapshot state()throws Exception{return onMain(()->session.getState().getValue());}
    static void waitFor(Predicate<PlaybackSnapshot> predicate)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(7);
        do{PlaybackSnapshot s=state();check(s.getFailure()==null,"playback failure: "+s.getFailure());
            if(predicate.test(s))return;Thread.sleep(15);
        }while(System.nanoTime()<end);
        throw new AssertionError("playback deadline: "+state());
    }
    static final class Pending<T> implements Continuation<T>{
        final CompletableJob job=JobKt.Job(null);
        final CompletableFuture<T> result=new CompletableFuture<>();
        public CoroutineContext getContext(){return job.plus(Dispatchers.getMain());}
        @SuppressWarnings("unchecked")public void resumeWith(Object value){
            try{ResultKt.throwOnFailure(value);result.complete((T)value);}catch(Throwable e){result.completeExceptionally(e);}}
        void returned(Object value){if(value!=IntrinsicsKt.getCOROUTINE_SUSPENDED())resumeWith(value);}
        T await()throws Exception{return result.get(12,TimeUnit.SECONDS);}
    }
    static void command(int kind,long value,double scalar,long end)throws Exception{
        check(onMain(()->session.command(kind,value,scalar,end))instanceof CommandResult.Accepted,"command "+kind);
    }
    static void load(String name)throws Exception{
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(new File(directory,name),ParcelFileDescriptor.MODE_READ_ONLY)){
            check(onMain(()->session.load(fd,null,false,new PlaybackOptions(DecoderMode.HARDWARE_ONLY,VideoEffect.NONE,false,0)))
                instanceof CommandResult.Accepted,"load");
        }
        waitFor(s->s.getPhase()==PlaybackPhase.PAUSED&&s.getMediaInfo()!=null&&s.getDecoders().stream().anyMatch(d->d.getVideo()&&d.getHardware()));
    }
    static PlaybackRecording start(String name,int width,int height)throws Exception{
        File file=new File(directory,name);
        try(ParcelFileDescriptor out=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_CREATE|ParcelFileDescriptor.MODE_READ_WRITE)){
            return onMain(()->session.startRecording(out,new RecordingOptions(width,height)));
        }
    }
    static void ready(PlaybackRecording r)throws Exception{
        onMain(()->{Pending<kotlin.Unit> p=new Pending<>();p.returned(r.awaitStarted(p));return p;}).await();
    }
    static RecordingResult finish(PlaybackRecording r)throws Exception{
        System.out.println("RECORDING_STOP_TRACE caller_ns="+System.nanoTime());
        return onMain(()->{
            System.out.println("RECORDING_STOP_TRACE main_enter_ns="+System.nanoTime());
            Pending<RecordingResult> p=new Pending<>();p.returned(r.finish(p));
            System.out.println("RECORDING_STOP_TRACE request_return_ns="+System.nanoTime());
            return p;
        }).await();
    }
    static void cancel(PlaybackRecording r)throws Exception{
        onMain(()->{Pending<kotlin.Unit> p=new Pending<>();p.returned(r.cancel(p));return p;}).await();
        check(onMain(()->r.getState().getValue().getPhase())==RecordingPhase.CANCELLED,"recording cancelled");
    }
    static void mark(PlaybackRecording r,String name)throws Exception{
        // Keep the original snapshot-based acceptance inputs. The monotonic stamp
        // separately exposes polling/control delay without changing their budgets.
        System.out.println("MARK "+name+" "+onMain(()->r.getState().getValue().getDurationMs())+" "+state().getPositionMs()+" now_ns="+System.nanoTime());
    }
    static void verify()throws Exception{
        System.out.println("RECORDING_PID "+android.os.Process.myPid());
        HandlerThread consumer=new HandlerThread("record-surface-consumer");consumer.start();
        ImageReader output=ImageReader.newInstance(320,240,PixelFormat.RGBA_8888,3);
        AtomicInteger pictures=new AtomicInteger();
        final boolean traceDisplay=System.getenv("PLAYBACK_TEST_DISPLAY_TIMELINE")!=null;
        final boolean[] wasWhite={false};
        output.setOnImageAvailableListener(reader->{try(Image image=reader.acquireLatestImage()){
            if(image==null)return;
            pictures.incrementAndGet();
            if(traceDisplay){
                Image.Plane plane=image.getPlanes()[0];
                java.nio.ByteBuffer pixels=plane.getBuffer();
                int offset=(image.getHeight()/2)*plane.getRowStride()+(image.getWidth()/2)*plane.getPixelStride();
                int red=pixels.get(offset)&255,green=pixels.get(offset+1)&255,blue=pixels.get(offset+2)&255;
                // The fixture's yellow quadrant becomes about 225 in grayscale.
                boolean white=red>245&&green>245&&blue>245;
                System.out.println("TEST_DISPLAY_PIXEL now_ns="+System.nanoTime()+" image_ns="+image.getTimestamp()+" rgb="+red+","+green+","+blue);
                if(white!=wasWhite[0])System.out.println("TEST_DISPLAY_WHITE now_ns="+System.nanoTime()+" image_ns="+image.getTimestamp()+" white="+white);
                wasWhite[0]=white;
            }
        }},new Handler(consumer.getLooper()));
        session=onMain(NativeSession::new);
        try{
            onMain(()->session.surface(output.getSurface()));
            load("source.mp4");
            try(ParcelFileDescriptor source=ParcelFileDescriptor.open(new File(directory,"source.mp4"),ParcelFileDescriptor.MODE_READ_ONLY)){
                try{onMain(()->session.startRecording(source,new RecordingOptions(320,240)));throw new AssertionError("expected source overwrite rejection");}
                catch(ExecutionException expected){check(expected.getCause()instanceof RecordingException,"nonempty/read-only output rejected");}
            }
            command(11,1000,0,3000);waitFor(s->s.getLoop()!=null);
            command(1,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PLAYING);
            PlaybackRecording r=start("actual.mp4",320,180);
            Bitmap caption=Bitmap.createBitmap(320,180,Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(caption);Paint paint=new Paint();paint.setColor(Color.CYAN);canvas.drawRect(0,150,40,180,paint);
            onMain(()->{r.setComposition(false,caption);return null;});caption.recycle();
            ready(r);mark(r,"start");Thread.sleep(1300);
            mark(r,"gray");command(9,1,0,-1);Thread.sleep(1300);
            mark(r,"mute");command(10,1,0,-1);Thread.sleep(1100);
            mark(r,"rate2");command(5,0,2,-1);waitFor(s->s.getSpeed()==2);Thread.sleep(1100);
            mark(r,"sound");command(10,0,0,-1);Thread.sleep(1500);
            mark(r,"color_half_crop");command(9,0,0,-1);command(6,0,.5,-1);
            onMain(()->{r.setComposition(true,null);return null;});Thread.sleep(1300);
            mark(r,"pause");command(2,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PAUSED);Thread.sleep(1100);
            mark(r,"resume");command(1,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PLAYING);Thread.sleep(1200);
            mark(r,"end");RecordingResult saved=finish(r);
            check(saved.getDurationMs()>9500&&saved.getDurationMs()<12000&&saved.getVideoFrames()>100,"real elapsed duration/frame count: "+saved);
            check(state().getPhase()==PlaybackPhase.PLAYING&&state().getSpeed()==2&&state().getLoop()!=null,"finish preserves playback/rate/loop");
            System.out.println("RESULT actual "+saved.getDurationMs()+" "+saved.getVideoFrames());
            System.out.println("PASS: real-time mixed effects/rate/mute/volume/pause/loop, live playback preserved");
            command(2,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PAUSED);
            PlaybackRecording cancelled=start("cancel.mp4",320,240);ready(cancelled);cancel(cancelled);
            check(state().getPhase()==PlaybackPhase.PAUSED,"cancel preserves paused playback");
            PlaybackRecording busy=start("busy.mp4",320,240);ready(busy);
            try{start("rejected.mp4",320,240);throw new AssertionError("expected busy rejection");}
            catch(ExecutionException expected){check(expected.getCause()instanceof RecordingException,"typed busy rejection");}
            cancel(busy);
            PlaybackRecording stopped=start("stopped.mp4",320,240);ready(stopped);command(3,0,0,-1);
            waitFor(s->s.getPhase()==PlaybackPhase.IDLE);cancel(stopped);
            load("rotate.mp4");
            PlaybackRecording rotated=start("rotated.mp4",240,320);ready(rotated);Thread.sleep(1100);finish(rotated);
            PlaybackRecording changed=start("changed.mp4",240,320);ready(changed);load("source.mp4");cancel(changed);
            PlaybackRecording detached=start("detach.mp4",320,240);ready(detached);
            onMain(()->session.surface(null));cancel(detached);
            onMain(()->session.surface(output.getSurface()));
            load("silent.mp4");
            PlaybackRecording silent=start("silent-out.mp4",320,240);ready(silent);Thread.sleep(800);finish(silent);
            String encoder=RecordingResourceProbe.hardwareEncoder();
            RecordingResourceProbe.settlePlatformCache(encoder);
            java.util.Map<Integer,String> before=RecordingResourceProbe.descriptors("short_before_cancel");
            RecordingResourceProbe.checkOutputDescriptors(before,directory,"silent.mp4");
            int beforeFd=before.size(),beforeThreads=new File("/proc/self/task").list().length;
            for(int i=0;i<4;i++){
                PlaybackRecording cycle=start("resource-"+i+".mp4",320,240);ready(cycle);cancel(cycle);
                RecordingResourceProbe.checkOutputDescriptors(
                    RecordingResourceProbe.descriptors("short_cancel_"+i),directory,"silent.mp4");
            }
            RecordingResourceProbe.settlePlatformCache(encoder);
            java.util.Map<Integer,String> after=RecordingResourceProbe.descriptors("short_after_cancel");
            RecordingResourceProbe.checkOutputDescriptors(after,directory,"silent.mp4");
            int afterFd=after.size(),afterThreads=new File("/proc/self/task").list().length;
            check(afterFd<=beforeFd+2,"recording fd growth: "+beforeFd+" -> "+afterFd);
            check(afterThreads<=beforeThreads+2,"recording thread growth: "+beforeThreads+" -> "+afterThreads);
            System.out.println("RECORDING_FD "+beforeFd+" "+afterFd);
            System.out.println("RECORDING_THREADS "+beforeThreads+" "+afterThreads);
            command(4,11000,1,-1);Thread.sleep(200);
            PlaybackRecording eof=start("eof.mp4",320,240);ready(eof);
            command(1,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.ENDED);
            check(finish(eof).getDurationMs()>500,"natural EOF saves recording instead of cancelling it");
            load("silent.mp4");
            PlaybackRecording closed=start("closed.mp4",320,240);ready(closed);
            onMain(()->{session.close();return null;});cancel(closed);waitFor(s->s.getPhase()==PlaybackPhase.RELEASED);
            check(pictures.get()>80,"GPU display remains responsive");
            System.out.println("PASS: paused/silent/rotation, busy/cancel/stop/source/detach/close, native cleanup before completion");
        }catch(Throwable error){error.printStackTrace();throw error;}
        finally{onMain(()->{session.close();return null;});output.close();consumer.quitSafely();consumer.join(2000);}
    }
    static int rows(Context context,String folder)throws Exception{
        Bundle args=new Bundle();args.putInt(android.provider.MediaStore.QUERY_ARG_MATCH_PENDING,android.provider.MediaStore.MATCH_INCLUDE);
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,"relative_path=?");
        args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,new String[]{"Movies/"+folder+"/"});
        try(android.database.Cursor cursor=context.getContentResolver().query(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id"},args,null)){check(cursor!=null,"query owned recording rows");return cursor.getCount();}
    }
    static void verifyWriter(Context context)throws Exception{
        AndroidPlayer player=onMain(()->{Pending<AndroidPlayer> p=new Pending<>();p.returned(AndroidPlayer.Companion.create(context,p));return p;}).await();
        java.lang.reflect.Field nativeField=AndroidPlayer.class.getDeclaredField("native");nativeField.setAccessible(true);
        session=(NativeSession)nativeField.get(player);
        HandlerThread consumer=new HandlerThread("record-writer-display");consumer.start();
        ImageReader output=ImageReader.newInstance(320,240,PixelFormat.RGBA_8888,3);
        output.setOnImageAvailableListener(r->{try(Image image=r.acquireLatestImage()){}},new Handler(consumer.getLooper()));
        String folder="PlaybackRecordTest_"+Long.toHexString(System.nanoTime());
        Object writer=Class.forName("com.ai.justsoso.support.media.PlaybackRecordingWriter").getConstructor(Context.class,String.class).newInstance(context,folder);
        java.lang.reflect.Method save=writer.getClass().getMethod("save",AndroidPlayer.class,RecordingOptions.class,Deferred.class,
            kotlin.jvm.functions.Function1.class,kotlin.jvm.functions.Function1.class,Continuation.class);
        try{
            onMain(()->player.setSurface(output.getSurface()));
            try(ParcelFileDescriptor source=ParcelFileDescriptor.open(new File(directory,"source.mp4"),ParcelFileDescriptor.MODE_READ_ONLY)){
                onMain(()->player.load(source,new PlaybackOptions(DecoderMode.HARDWARE_ONLY,VideoEffect.NONE,true,0)));
            }
            waitFor(s->s.getPhase()==PlaybackPhase.PLAYING&&s.getMediaInfo()!=null);
            for(int mode=0;mode<3;mode++){
                final int test=mode;
                CompletableDeferred<kotlin.Unit> stop=CompletableDeferredKt.CompletableDeferred((Job)null);
                CountDownLatch ready=new CountDownLatch(1);
                kotlin.jvm.functions.Function1<PlaybackRecording,kotlin.Unit> attached=r->{
                    if(test==2)throw new RuntimeException(r!=null?"intentional host callback failure":"intentional detach callback failure");
                    return kotlin.Unit.INSTANCE;};
                kotlin.jvm.functions.Function1<RecordingSnapshot,kotlin.Unit> changed=s->{if(s.getPhase()==RecordingPhase.RECORDING)ready.countDown();return kotlin.Unit.INSTANCE;};
                Pending<Object> pending=onMain(()->{
                    Pending<Object> p=new Pending<>();
                    try{p.returned(save.invoke(writer,player,new RecordingOptions(320,240),stop,attached,changed,p));}
                    catch(java.lang.reflect.InvocationTargetException e){p.result.completeExceptionally(e.getCause());}
                    return p;
                });
                if(mode==2){
                    try{pending.await();throw new AssertionError("expected callback failure");}
                    catch(ExecutionException expected){
                        check(expected.getCause().getMessage().contains("intentional host"),"preserve failure cause");
                        check(java.util.Arrays.stream(expected.getCause().getSuppressed()).anyMatch(e->e.getMessage().contains("intentional detach")),
                            "detach failure retained without skipping file cleanup");
                    }
                }else{
                    check(ready.await(7,TimeUnit.SECONDS),"writer actual recording started");
                    check(rows(context,folder)==1,"one owned unpublished row");
                    if(mode==1){pending.job.cancel(null);
                        try{pending.await();throw new AssertionError("expected writer cancellation");}
                        catch(CancellationException expected){}
                        catch(ExecutionException expected){check(expected.getCause()instanceof CancellationException,"preserve writer cancellation");}
                    }else{
                        Thread.sleep(900);onMain(()->player.setVideoEffect(VideoEffect.GRAYSCALE));Thread.sleep(900);
                        stop.complete(kotlin.Unit.INSTANCE);
                        Object result=pending.await();android.net.Uri uri=android.net.Uri.parse((String)result.getClass().getMethod("getUri").invoke(result));
                        try{
                            try(android.database.Cursor c=context.getContentResolver().query(uri,new String[]{"is_pending","_size","width","height"},null,null,null)){
                                check(c!=null&&c.moveToFirst()&&c.getInt(0)==0&&c.getLong(1)>0&&c.getInt(2)==320&&c.getInt(3)==240,"actual recording committed after close");
                            }
                            try(InputStream input=context.getContentResolver().openInputStream(uri);OutputStream dest=new FileOutputStream(new File(directory,"published.mp4"))){
                                byte[] buffer=new byte[32768];int n;while((n=input.read(buffer))!=-1)dest.write(buffer,0,n);
                            }
                        }finally{check(context.getContentResolver().delete(uri,null,null)==1,"remove only test-owned complete video");}
                    }
                }
                check(rows(context,folder)==0,"no owned pending/failed rows after completion/cancel/failure");
                check(state().getPhase()==PlaybackPhase.PLAYING,"writer errors/cancel preserve playing");
            }
            System.out.println("PASS: actual app recording Writer MediaStore close/publish/readback, cancel/failure cleanup and playback isolation");
        }finally{onMain(()->{player.close();return null;});waitFor(s->s.getPhase()==PlaybackPhase.RELEASED);
            output.close();consumer.quitSafely();consumer.join(2000);}
    }
    public static void startInApp(Context context,java.util.function.Consumer<String> finished){
        directory=new File(context.getFilesDir(),"recording_"+Long.toHexString(System.nanoTime()));
        main=new Handler(Looper.getMainLooper());
        new Thread(()->{
            try{
                check(directory.mkdirs(),"unique test directory created");
                try(OutputStream path=new FileOutputStream(new File(context.getFilesDir(),"record.path"))){path.write(directory.getName().getBytes("UTF-8"));}
                for(String name:new String[]{"source.mp4","rotate.mp4","silent.mp4"})try(InputStream input=context.getAssets().open(name);OutputStream out=new FileOutputStream(new File(directory,name))){
                    byte[] buffer=new byte[32768];int n;while((n=input.read(buffer))!=-1)out.write(buffer,0,n);
                }
                try(PrintStream log=new PrintStream(new File(context.getFilesDir(),"record.log"),"UTF-8")){
                    System.setOut(log);System.setErr(log);
                    String status;
                    try{
                        for(String name:new String[]{"c++_shared","gstreamer_android","playback_native","recording_test"})System.loadLibrary(name);
                        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);init.setAccessible(true);init.invoke(null,context);
                        verify();verifyWriter(context);status="PASS";
                    }catch(Throwable e){e.printStackTrace();status="FAIL";}
                    try(OutputStream out=new FileOutputStream(new File(context.getFilesDir(),"record.status"))){out.write(status.getBytes("UTF-8"));}
                    final String result=status;main.post(()->finished.accept(result+": playback output recording test completed"));
                }
            }catch(Throwable e){android.util.Log.e("RecordingTest","setup failed",e);main.post(()->finished.accept("FAIL: recording setup"));}
        },"record-app-verifier").start();
    }
    public static void main(String[] args)throws Exception{
        directory=new File(args[0]);Looper.prepareMainLooper();main=new Handler(Looper.getMainLooper());
        Context context=new ContextWrapper(null){
            public File getFilesDir(){return directory;}public File getCacheDir(){return directory;}
            public Context getApplicationContext(){return this;}
            public ClassLoader getClassLoader(){return OutputRecordingShell.class.getClassLoader();}};
        for(String name:new String[]{"libc++_shared.so","libgstreamer_android.so","libplayback_native.so","librecording_test.so"})System.load(new File(directory,name).getAbsolutePath());
        if(System.getenv("PLAYBACK_TEST_LOG_FILE")!=null)
            System.load(new File(directory,"libdevice_test_logging.so").getAbsolutePath());
        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);init.setAccessible(true);init.invoke(null,context);
        new Thread(()->{try{verify();System.exit(0);}catch(Throwable e){e.printStackTrace();System.exit(1);}},"record-verifier").start();Looper.loop();
    }
}
