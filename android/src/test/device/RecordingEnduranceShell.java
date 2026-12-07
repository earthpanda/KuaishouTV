package com.ai.playback.recordtest;

import android.content.Context;
import android.graphics.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import android.view.Surface;
import com.ai.playback.*;
import com.ai.playback.internal.NativeSession;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import static com.ai.playback.recordtest.OutputRecordingShell.*;
import static com.ai.playback.recordtest.RecordingResourceProbe.hardwareEncoder;
import static com.ai.playback.recordtest.RecordingResourceProbe.probePlatformCodecs;

/** Runs the unmodified production AAR for real elapsed time; all scheduling is test-only. */
public final class RecordingEnduranceShell {
    private static volatile boolean stopped, complete;
    private static boolean headless;
    private static boolean lifecycleOnly, codecOnly, playbackOnly;
    static final int[] ACTION_OFFSETS={8,16,24,28,32,38,42,46,48,52};
    static final String[] ACTION_NAMES={"gray","rate2","mute","sound","track1","half","color","pause","resume","normal"};
    private static Consumer<String> progress, caption;
    private static native void limitTestWrites(long bytes) throws IOException;
    private static native void restoreTestWrites() throws IOException;
    private static native void verifyAudioPositionPolicy();

    public static void hostStopped() {
        if (complete) return;
        stopped = true;
        if (session != null) session.close(); // Activity callbacks already run on Main.
    }
    static void resource(String stage,long elapsed,long frames) throws Exception {
        long rss = -1;
        try (BufferedReader input = new BufferedReader(new FileReader("/proc/self/status"))) {
            for (String line; (line=input.readLine())!=null;)
                if (line.startsWith("VmRSS:")) rss=Long.parseLong(line.trim().split("\\s+")[1])*1024;
        }
        System.out.println("RESOURCE "+stage+" "+elapsed+" "+new File("/proc/self/fd").list().length+
            " "+new File("/proc/self/task").list().length+" "+Debug.getNativeHeapAllocatedSize()+" "+rss+" "+frames);
    }
    static Map<Integer,String> descriptors(String stage) throws Exception {
        return RecordingResourceProbe.descriptors(stage);
    }
    private static Map<Integer,String> codecCacheBoundary(String stage,String encoder) throws Exception {
        RecordingResourceProbe.settlePlatformCache(encoder);
        resource(stage,0,0);
        return descriptors(stage);
    }
    private static void checkOutputDescriptors(Map<Integer,String> fds) throws Exception {
        RecordingResourceProbe.checkOutputDescriptors(fds,directory,"source.mp4");
    }
    private static void action(PlaybackRecording recording,String action) throws Exception {
        long elapsed=onMain(()->recording.getState().getValue().getDurationMs());
        actionAt(action,elapsed);
    }
    static void actionAt(String action,long elapsed) throws Exception {
        System.out.println("ACTION "+elapsed+" "+action+" position="+state().getPositionMs());
        switch(action) {
            case "gray": command(9,1,0,-1); break;
            case "rate2": command(5,0,2,-1); waitFor(s->s.getSpeed()==2); break;
            case "mute": command(10,1,0,-1); break;
            case "sound": command(10,0,0,-1); break;
            case "track1": selectAudio(1); break;
            case "half": command(6,0,.5,-1); break;
            case "color": command(9,0,0,-1); break;
            case "pause": command(2,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.PAUSED); break;
            case "resume": command(1,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.PLAYING); break;
            case "normal": {
                command(5,0,1,-1); waitFor(s->s.getSpeed()==1); command(6,0,1,-1); selectAudio(0);
                boolean whole=(elapsed/60000)%2!=0;
                command(11,whole?0:2000,whole?1:0,whole?-1:10000);
                waitFor(s->s.getLoop()!=null&&s.getLoop().getWholeVideo()==whole&&
                    s.getLoop().getStartMs()==(whole?0:2000));
                break;
            }
            default: throw new AssertionError(action);
        }
    }
    private static void selectAudio(int index) throws Exception {
        AudioTrack track=state().getAudioTracks().stream().filter(t->t.getIndex()==index).findFirst().orElseThrow();
        check(onMain(()->session.selectAudio(track)) instanceof CommandResult.Accepted,"audio selection accepted");
        waitFor(s->s.getPendingAudioTrack()==null&&Objects.equals(s.getSelectedAudioTrackIndex(),index));
    }
    private static void composition(PlaybackRecording recording,String text) throws Exception {
        // Exactly the text shown by the independent host, using its transparent composition hook.
        Bitmap bitmap=Bitmap.createBitmap(1280,720,Bitmap.Config.ARGB_8888);
        if(!text.isEmpty()) {
            if(headless) {
                // Shell ART has no ActivityThread font initialization. Encode the actual cue's
                // presence as a deterministic overlay marker; glyph rendering belongs to the
                // visible host test, not to a fabricated system-font initialization here.
                int[] row=new int[36];Arrays.fill(row,0xff00ffff);
                for(int y=650;y<690;y++)bitmap.setPixels(row,0,36,16,y,36,1);
            } else {
                Canvas canvas=new Canvas(bitmap); Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(0xff00ffff); canvas.drawRect(16,650,52,690,paint);
                paint.setColor(Color.WHITE); paint.setTextSize(30); canvas.drawText(text,70,685,paint);
            }
        }
        onMain(()->{recording.setComposition(false,bitmap); caption.accept(text); return null;}); bitmap.recycle();
    }
    private static void verify(Surface surface,int seconds) throws Exception {
        check(seconds>=60&&seconds<=1800,"endurance must be 60..1800 real seconds");
        System.out.println("ENDURANCE_PID "+android.os.Process.myPid()+" seconds="+seconds);
        verifyAudioPositionPolicy();
        System.out.println("PASS: device position policy, post-flush captured counters and paused PCM boundary");
        if(playbackOnly) { PlaybackResourceProbe.run(surface,seconds); return; }
        if(codecOnly) {
            String encoder=hardwareEncoder();
            System.out.println("PLATFORM_CODEC_PROBE encoder="+encoder);
            descriptors("platform_before");
            for(int i=0;i<12;i++) {probePlatformCodecs(encoder);descriptors("platform_"+i);resource("platform_"+i,0,0);}
            Thread.sleep(6100); descriptors("platform_after_idle");
            probePlatformCodecs(encoder); descriptors("platform_after_next_cycle");
            System.out.println("PASS: platform codec probe completed; descriptor growth is reported, not accepted as leak-free");
            return;
        }
        session=onMain(NativeSession::new);
        PlaybackRecording recording=null;
        Throwable primary=null;
        try {
            onMain(()->session.surface(surface)); load("source.mp4");
            command(11,0,1,-1); waitFor(s->s.getLoop()!=null&&s.getLoop().getWholeVideo());
            command(1,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.PLAYING&&s.getAudioTracks().size()==2&&s.getSubtitleTracks().size()==1);
            SubtitleTrack subtitle=state().getSubtitleTracks().get(0);
            check(onMain(()->session.selectSubtitle(subtitle)) instanceof CommandResult.Accepted,"subtitle accepted");
            waitFor(s->s.getPendingSubtitleTrack()==null&&s.getSelectedSubtitleTrackIndex()!=null);
            // Prime codecs/caches before resource comparisons; no test process or playback reload.
            if(!lifecycleOnly) {
            PlaybackRecording warm=start("warm.mp4",1280,720); ready(warm); Thread.sleep(1200); cancel(warm);
            Thread.sleep(400); resource("before",0,0);
            recording=start("endurance.mp4",1280,720); ready(recording);
            final PlaybackRecording current=recording;
            long lastResource=-1,lastProgress=-1000,lastFrames=-1;
            Set<Integer> descriptorMinutes=new HashSet<>();
            int lastAction=-1; String lastCaption=null;
            int[] offsets=ACTION_OFFSETS;
            String[] actions=ACTION_NAMES;
            while(true) {
                check(!stopped,"test host left foreground/surface destroyed");
                PlaybackSnapshot state=state(); check(state.getFailure()==null,"playback failed: "+state.getFailure());
                RecordingSnapshot snapshot=onMain(()->current.getState().getValue());
                check(snapshot.getPhase()==RecordingPhase.RECORDING,"unexpected recording terminal: "+snapshot);
                long ms=snapshot.getDurationMs(); if(ms>=seconds*1000L) break;
                int cycle=(int)(ms/60000), within=(int)((ms%60000)/1000), next=cycle*actions.length-1;
                for(int i=0;i<offsets.length;i++) if(within>=offsets[i]) next=cycle*actions.length+i;
                if(next>lastAction) {
                    // Test execution cannot silently skip scheduled transitions after a stall.
                    check(next==lastAction+1,"test scheduler missed an action");
                    action(current,actions[next%actions.length]); lastAction=next;
                }
                String cue=state.getSubtitleCue()==null?"":state.getSubtitleCue().getText();
                if(!cue.equals(lastCaption)) { composition(current,cue); lastCaption=cue; }
                // Identical absolute buckets to the no-recorder counterpart. Incremental
                // deadlines drift across the action phases during a 30-minute run.
                if(ms/10000>lastResource) {
                    resource("recording",ms,snapshot.getVideoFrames());
                    check(snapshot.getVideoFrames()>lastFrames,"recording stopped producing frames");
                    lastFrames=snapshot.getVideoFrames(); lastResource=ms/10000;
                }
                if(ms%60000<1000&&descriptorMinutes.add(cycle)) descriptors("recording_minute_"+cycle);
                if(ms-lastProgress>=1000) {
                    final String text="Actual GPU recording: "+(ms/1000)+" / "+seconds+" s\n"+
                        snapshot.getVideoFrames()+" frames; speed "+state.getSpeed()+"; track "+state.getSelectedAudioTrackIndex();
                    onMain(()->{progress.accept(text);return null;}); lastProgress=ms;
                }
                Thread.sleep(80);
            }
            RecordingResult result=finish(recording);
            recording=null;
            check(Math.abs(result.getDurationMs()-seconds*1000L)<1000,"real elapsed duration "+result);
            check(result.getVideoFrames()>seconds*15L,"recorded output stalled "+result);
            check(state().getPhase()==PlaybackPhase.PLAYING,"finish must preserve playback");
            System.out.println("ENDURANCE_RESULT "+result.getDurationMs()+" "+result.getVideoFrames());
            resource("after_finish",result.getDurationMs(),result.getVideoFrames());
            }
            // Keep playback paused and compare equivalent platform cache phases. Immediate
            // raw counts remain in the evidence; every terminal must close its own movie fd.
            command(2,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.PAUSED); Thread.sleep(400);
            PlaybackRecording cancellationWarmup=start("cancel-warm.mp4",1280,720);ready(cancellationWarmup);cancel(cancellationWarmup);
            String encoder=hardwareEncoder();
            Map<Integer,String> beforeCancel=codecCacheBoundary("before_cancel",encoder);
            checkOutputDescriptors(beforeCancel);
            int fd=beforeCancel.size();
            int threads=new File("/proc/self/task").list().length;
            AssertionError resourceFailure=null;
            for(int batch=0;batch<2;batch++) {
                for(int i=0;i<12;i++) {
                    int index=batch*12+i;
                    PlaybackRecording cycle=start("cancel-"+index+".mp4",1280,720); ready(cycle); cancel(cycle);
                    resource("cancel_"+index,0,0);
                    checkOutputDescriptors(descriptors("cancel_"+index));
                }
                Map<Integer,String> afterCancel=codecCacheBoundary("after_cancel_batch_"+batch,encoder);
                checkOutputDescriptors(afterCancel);
                int afterThreads=new File("/proc/self/task").list().length;
                System.out.println("CANCEL_RESOURCE_BOUNDARY batch="+batch+" baseline_fd="+fd+" fd="+afterCancel.size()+
                    " baseline_threads="+threads+" threads="+afterThreads);
                if(afterCancel.size()>fd+2||afterThreads>threads+2) {
                    System.out.println("RESOURCE_ASSERTION_FAILED batch="+batch+" baseline="+fd+" count="+afterCancel.size());
                    if(resourceFailure==null) resourceFailure=new AssertionError(
                        "repeated cancel resource growth: fd "+fd+" -> "+afterCancel.size()+", threads "+threads+" -> "+afterThreads);
                }
            }
            PlaybackRecording changed=start("changed.mp4",1280,720); ready(changed); load("source.mp4"); cancel(changed);
            PlaybackRecording detached=start("detached.mp4",1280,720); ready(detached);
            onMain(()->session.surface(null)); cancel(detached); onMain(()->session.surface(surface));
            load("source.mp4"); PlaybackRecording stoppedRecording=start("stopped.mp4",1280,720); ready(stoppedRecording);
            command(3,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.IDLE); cancel(stoppedRecording);
            load("source.mp4"); command(1,0,0,-1); waitFor(s->s.getPhase()==PlaybackPhase.PLAYING);
            PlaybackRecording failed=start("write-failure.mp4",1280,720); ready(failed);
            RecordingSnapshot failedState;
            long writeLimit=new File(directory,"write-failure.mp4").length()+8192;
            System.out.println("WRITE_FAILURE_LIMIT bytes="+writeLimit+" errno=EFBIG target=write-failure.mp4");
            limitTestWrites(writeLimit);
            try {
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(7);
                do {
                    failedState=onMain(()->failed.getState().getValue());
                    if(failedState.getFinished()) break;
                    Thread.sleep(80);
                } while(System.nanoTime()<deadline);
            } finally {restoreTestWrites();}
            check(failedState.getPhase()==RecordingPhase.FAILED,"write failure must report failure, not publish success: "+failedState);
            check(!failedState.getDiagnostic().isEmpty(),"write failure has a diagnostic");
            long position=state().getPositionMs(); Thread.sleep(700);
            check(state().getFailure()==null&&state().getPhase()==PlaybackPhase.PLAYING&&state().getPositionMs()>position,
                "recording write failure preserves actual playing progress");
            System.out.println("PASS: injected file-size write failure isolated from playback: "+failedState.getDiagnostic());
            load("source.mp4"); PlaybackRecording closing=start("closing.mp4",1280,720); ready(closing);
            onMain(()->{session.close();return null;}); cancel(closing); waitFor(s->s.getPhase()==PlaybackPhase.RELEASED);
            Thread.sleep(500); resource("released",0,0);
            // Retain the same fd budget and final FAIL while allowing independent source,
            // Surface, stop/close and write-failure checks to run after a resource failure.
            if(resourceFailure!=null) throw resourceFailure;
            System.out.println(lifecycleOnly ? "PASS: resource/lifecycle smoke only" :
                "PASS: real elapsed endurance, repeated cancel/source/surface/stop/close");
        } catch(Exception|Error failure) {primary=failure;throw failure;}
        finally {
            Throwable cleanup=null;
            if(recording!=null) {
                final PlaybackRecording remaining=recording;
                try {onMain(()->{Pending<kotlin.Unit> p=new Pending<>();p.returned(remaining.cancel(p));return p;}).await();}
                catch(Exception|Error failure){cleanup=failure;}
            }
            try {if(session!=null) onMain(()->{session.close();return null;});}
            catch(Exception|Error failure){if(cleanup==null)cleanup=failure;else cleanup.addSuppressed(failure);}
            if(cleanup!=null) {
                if(primary!=null) primary.addSuppressed(cleanup);
                else if(cleanup instanceof Exception)throw (Exception)cleanup;
                else throw (Error)cleanup;
            }
        }
    }
    public static void startInApp(Context context,Surface surface,int seconds,Consumer<String> update,
            Consumer<String> subtitle,Consumer<String> done) {
        stopped=false; complete=false; headless=false; lifecycleOnly=false; codecOnly=false; playbackOnly=false; progress=update; caption=subtitle;
        directory=new File(context.getFilesDir(),"endurance_"+Long.toHexString(System.nanoTime()));
        main=new Handler(Looper.getMainLooper());
        new Thread(()->{
            String result="FAIL";
            try {
                check(directory.mkdirs(),"unique test folder");
                try(FileOutputStream path=new FileOutputStream(new File(context.getFilesDir(),"endurance.path"))) {
                    path.write(directory.getName().getBytes("UTF-8"));
                }
                try(InputStream input=context.getAssets().open("source.mp4");OutputStream out=new FileOutputStream(new File(directory,"source.mp4"))) {
                    byte[] buffer=new byte[65536];for(int n;(n=input.read(buffer))!=-1;)out.write(buffer,0,n);
                }
                try(PrintStream log=new PrintStream(new File(context.getFilesDir(),"endurance.log"),"UTF-8")) {
                    System.setOut(log);System.setErr(log);
                    try {
                        for(String name:new String[]{"c++_shared","gstreamer_android","playback_native","recording_test"})System.loadLibrary(name);
                        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);
                        init.setAccessible(true);init.invoke(null,context);verify(surface,seconds);result="PASS";
                    } catch(Throwable failure) {failure.printStackTrace();}
                    try(FileOutputStream output=new FileOutputStream(new File(context.getFilesDir(),"endurance.status"))) {output.write(result.getBytes("UTF-8"));}
                }
            } catch(Throwable failure) {android.util.Log.e("RecordingEndurance","test setup failed",failure);}
            complete=true; final String status=result;
            main.post(()->done.accept(status+": recording endurance test finished"));
        },"recording-endurance-test").start();
    }

    /** Same production pipeline without installing an APK; ImageReader is a test-only sink. */
    public static void main(String[] args) throws Exception {
        directory=new File(args[0]); int seconds=Integer.parseInt(args[1]); lifecycleOnly=args.length>2&&args[2].equals("lifecycle");
        codecOnly=args.length>2&&args[2].equals("codecs");
        playbackOnly=args.length>2&&args[2].equals("playback");
        Looper.prepareMainLooper(); main=new Handler(Looper.getMainLooper());
        stopped=false; complete=false; headless=true; progress=text->{}; caption=text->{};
        Context context=new android.content.ContextWrapper(null) {
            @Override public File getFilesDir(){return directory;}
            @Override public File getCacheDir(){return directory;}
            @Override public Context getApplicationContext(){return this;}
            @Override public ClassLoader getClassLoader(){return RecordingEnduranceShell.class.getClassLoader();}
        };
        for(String name:new String[]{"libc++_shared.so","libgstreamer_android.so","libplayback_native.so","librecording_test.so"})
            System.load(new File(directory,name).getAbsolutePath());
        java.lang.reflect.Method init=org.freedesktop.gstreamer.GStreamer.class.getDeclaredMethod("nativeInit",Context.class);
        init.setAccessible(true);init.invoke(null,context);
        new Thread(()->{
            HandlerThread consumer=new HandlerThread("endurance-output-consumer"); consumer.start();
            ImageReader output=ImageReader.newInstance(1280,720,PixelFormat.RGBA_8888,3);
            output.setOnImageAvailableListener(reader->{try(Image image=reader.acquireLatestImage()){}},new Handler(consumer.getLooper()));
            int result=1;
            try{verify(output.getSurface(),seconds);result=0;}catch(Throwable failure){failure.printStackTrace();}
            finally{output.close();consumer.quitSafely();try{consumer.join(2000);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}}
            System.exit(result);
        },"recording-endurance-test").start();
        Looper.loop();
    }
}
