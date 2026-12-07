package com.ai.playback.exporttest;

import android.content.*;
import android.database.Cursor;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import com.ai.playback.*;
import java.io.*;
import java.util.concurrent.*;
import kotlin.ResultKt;
import kotlin.Unit;
import kotlin.coroutines.*;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlin.jvm.functions.Function2;
import kotlinx.coroutines.*;

/** Isolated, explicitly installed Demo. Uses the actual compiled adopting-project MP4 writer. */
public final class ClipExportActivity extends android.app.Activity {
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        android.widget.TextView text=new android.widget.TextView(this);
        text.setText("Testing precise GPU clip export and album save/cancel. No speaker output.");
        text.setTextSize(18);text.setPadding(24,48,24,24);setContentView(text);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(state==null)ClipExportShell.startInApp(getApplicationContext(),status->{
            text.setText(status);getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static final class Pending implements Continuation<Object>{
        final CompletableJob job=JobKt.Job(null);
        final CompletableFuture<Object> result=new CompletableFuture<>();
        public CoroutineContext getContext(){return job.plus(Dispatchers.getMain());}
        public void resumeWith(Object value){try{ResultKt.throwOnFailure(value);result.complete(value);}
            catch(Throwable error){result.completeExceptionally(error);}}
        void returned(Object value){if(value!=IntrinsicsKt.getCOROUTINE_SUSPENDED())resumeWith(value);}
        Object await() throws Exception{return result.get(35,TimeUnit.SECONDS);}
    }
    private static Pending begin(Object writer,ParcelFileDescriptor input,ClipExportRequest request,
            Function2<Integer,Continuation<? super Unit>,Object> progress)throws Exception{
        return begin(writer,input,request,null,progress);
    }
    private static Pending begin(Object writer,ParcelFileDescriptor input,ClipExportRequest request,VideoEffect effect,
            Function2<Integer,Continuation<? super Unit>,Object> progress)throws Exception{
        CompletableFuture<Pending> begun=new CompletableFuture<>();
        new Handler(Looper.getMainLooper()).post(()->{
            try{
                Pending p=new Pending();
                Object value=effect==null ? writer.getClass().getMethod("save",ParcelFileDescriptor.class,ClipExportRequest.class,
                    Function2.class,Continuation.class).invoke(writer,input,request,progress,p) :
                    writer.getClass().getMethod("save",ParcelFileDescriptor.class,ClipExportRequest.class,VideoEffect.class,
                    Function2.class,Continuation.class).invoke(writer,input,request,effect,progress,p);
                p.returned(value);begun.complete(p);
            }catch(Throwable error){begun.completeExceptionally(error);}
        });
        return begun.get(5,TimeUnit.SECONDS);
    }
    private static int rows(Context context,String folder,boolean requirePending){
        Bundle query=new Bundle();
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE);
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,"relative_path=?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,new String[]{"Movies/"+folder+"/"});
        try(Cursor cursor=context.getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            new String[]{"_id","is_pending"},query,null)){
            check(cursor!=null,"MediaStore query");int count=0;
            while(cursor.moveToNext()){count++;if(requirePending)check(cursor.getInt(1)==1,"uncommitted output remains pending");}
            return count;
        }
    }
    public static void verifyWriter(Context context,File directory)throws Exception{
        String folder="PlaybackClipTest_"+Long.toHexString(System.nanoTime());
        Object writer=Class.forName("com.ai.justsoso.support.media.ClipMp4Writer")
            .getConstructor(Context.class,String.class).newInstance(context,folder);
        ClipExportRequest request=new ClipExportRequest(1137,4479,1,2);
        ContentResolver resolver=context.getContentResolver();
        try(ParcelFileDescriptor input=ParcelFileDescriptor.open(new File(directory,"source.mp4"),ParcelFileDescriptor.MODE_READ_ONLY)){
            for(VideoEffect effect:VideoEffect.values()){
            Object saved=begin(writer,input,request,effect==VideoEffect.NONE?null:effect,(p,c)->Unit.INSTANCE).await();
            Uri uri=Uri.parse((String)saved.getClass().getMethod("getUri").invoke(saved));
            try{
                try(Cursor cursor=resolver.query(uri,new String[]{"is_pending","width","height","_size","duration"},null,null,null)){
                    check(cursor!=null&&cursor.moveToFirst(),"published video exists");
                    check(cursor.getInt(0)==0&&cursor.getInt(1)==320&&cursor.getInt(2)==240&&
                        cursor.getLong(3)>0&&Math.abs(cursor.getLong(4)-3342)<=35,"published size/duration/dimensions");
                }
                String name=effect==VideoEffect.NONE?"published.mp4":"gray-published.mp4";
                try(InputStream in=resolver.openInputStream(uri);OutputStream out=new FileOutputStream(new File(directory,name))){
                    byte[] bytes=new byte[32768];int n;while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
                }
                System.out.println("PASS: actual app ClipMp4Writer "+effect+" MP4 close/publish/readback");
            }finally{check(resolver.delete(uri,null,null)==1,"remove only test-owned finished clip");}
            }
            CountDownLatch acquired=new CountDownLatch(1),release=new CountDownLatch(1);
            Pending cancelled=begin(writer,input,request,VideoEffect.GRAYSCALE,(percent,c)->{
                if(percent==0){acquired.countDown();try{check(release.await(7,TimeUnit.SECONDS),"cancel gate released");}
                    catch(InterruptedException e){throw new RuntimeException(e);}}return Unit.INSTANCE;
            });
            check(acquired.await(7,TimeUnit.SECONDS),"writer allocated real codecs/output");
            try{check(rows(context,folder,true)==1,"exactly one pending output");cancelled.job.cancel(null);}
            finally{release.countDown();}
            try{cancelled.await();throw new AssertionError("expected cancellation");}
            catch(CancellationException expected){}
            catch(ExecutionException expected){check(expected.getCause() instanceof CancellationException,"preserve cancellation");}
            check(rows(context,folder,false)==0,"cancelled output fully removed before return");
            Pending failed=begin(writer,input,new ClipExportRequest(500,100,1,2),(p,c)->Unit.INSTANCE);
            try{failed.await();throw new AssertionError("expected invalid range");}
            catch(ExecutionException expected){check(expected.getCause() instanceof ClipExportException,"SDK failure propagated");}
            check(rows(context,folder,false)==0,"failed output removed");
            System.out.println("PASS: actual app clip save cancellation/failure remove pending output");
        }
    }
}
