package com.ai.playback.recordtest;

/** Independent explicitly installed test identity, never the adopting business APK. */
public final class OutputRecordingActivity extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state){
        super.onCreate(state);
        android.widget.TextView text=new android.widget.TextView(this);
        text.setText("Testing GPU output recording, sound, album publication and cancellation…");
        text.setTextSize(18);text.setPadding(24,48,24,24);setContentView(text);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(state==null)OutputRecordingShell.startInApp(getApplicationContext(),result->{
            text.setText(result);getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }
}
