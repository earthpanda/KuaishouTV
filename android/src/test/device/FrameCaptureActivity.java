package com.ai.playback.capturetest;

/** Explicitly installed isolated test Demo; never packaged into the production AAR. */
public final class FrameCaptureActivity extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        android.widget.TextView status=new android.widget.TextView(this);
        status.setText("Running GPU screenshot / PNG save tests. No speaker output.");
        status.setTextSize(18); status.setPadding(24,48,24,24); setContentView(status);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(state==null)FrameCaptureShell.startInApp(getApplicationContext(), text -> {
            status.setText(text);
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }
}
