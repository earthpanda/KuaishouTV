package com.ai.playback.recordtest;

import android.app.Activity;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

/** Visible, page-owned test host; keeping this window awake never changes device settings. */
public final class RecordingEnduranceActivity extends Activity implements SurfaceHolder.Callback {
    private TextView status, subtitle;
    private boolean started;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this); status.setTextSize(17); status.setPadding(20,30,20,15);
        status.setText("Preparing actual GPU recording endurance test…"); root.addView(status);
        FrameLayout video = new FrameLayout(this); video.setBackgroundColor(0xff000000);
        root.addView(video, new LinearLayout.LayoutParams(-1,0,1));
        SurfaceView surface = new SurfaceView(this); video.addView(surface,new FrameLayout.LayoutParams(-1,-1));
        subtitle = new TextView(this); subtitle.setTextColor(0xffffffff); subtitle.setTextSize(20);
        subtitle.setGravity(Gravity.CENTER); subtitle.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams caption = new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        video.addView(subtitle,caption); setContentView(root); surface.getHolder().addCallback(this);
    }
    public void surfaceCreated(SurfaceHolder holder) {
        if (started) return; started = true;
        RecordingEnduranceShell.startInApp(getApplicationContext(), holder.getSurface(),
            getIntent().getIntExtra("seconds",1800),
            text -> status.setText(text), text -> subtitle.setText(text), result -> {
                status.setText(result); getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
    }
    public void surfaceChanged(SurfaceHolder holder,int format,int width,int height) {}
    public void surfaceDestroyed(SurfaceHolder holder) { RecordingEnduranceShell.hostStopped(); }
    @Override public void onStop() {
        RecordingEnduranceShell.hostStopped();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onStop();
    }
}
