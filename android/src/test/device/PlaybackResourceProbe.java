package com.ai.playback.recordtest;

import android.view.Surface;
import com.ai.playback.*;
import com.ai.playback.internal.NativeSession;
import java.util.*;
import static com.ai.playback.recordtest.OutputRecordingShell.*;
import static com.ai.playback.recordtest.RecordingEnduranceShell.*;

/** Same production playback/control sequence without a recorder. Diagnostic, not leak-free acceptance. */
final class PlaybackResourceProbe {
    static void run(Surface surface,int seconds) throws Exception {
        session=onMain(NativeSession::new);
        try {
            onMain(()->session.surface(surface));load("source.mp4");
            command(11,0,1,-1);waitFor(s->s.getLoop()!=null&&s.getLoop().getWholeVideo());
            command(1,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PLAYING&&s.getAudioTracks().size()==2&&s.getSubtitleTracks().size()==1);
            SubtitleTrack subtitle=state().getSubtitleTracks().get(0);
            check(onMain(()->session.selectSubtitle(subtitle)) instanceof CommandResult.Accepted,"subtitle accepted");
            waitFor(s->s.getPendingSubtitleTrack()==null&&s.getSelectedSubtitleTrackIndex()!=null);
            Thread.sleep(1200);
            descriptors("playback_before");
            long origin=System.nanoTime(),lastResource=-1;int lastAction=-1;
            Set<Integer> descriptorMinutes=new HashSet<>();
            while(true) {
                long elapsed=(System.nanoTime()-origin)/1000000;
                if(elapsed>=seconds*1000L)break;
                check(state().getFailure()==null,"playback failure: "+state().getFailure());
                int cycle=(int)(elapsed/60000),within=(int)((elapsed%60000)/1000),next=cycle*ACTION_NAMES.length-1;
                for(int i=0;i<ACTION_OFFSETS.length;i++)if(within>=ACTION_OFFSETS[i])next=cycle*ACTION_NAMES.length+i;
                if(next>lastAction) {
                    check(next==lastAction+1,"playback-only scheduler missed action");
                    actionAt(ACTION_NAMES[next%ACTION_NAMES.length],elapsed);lastAction=next;
                }
                // Fixed ten-second buckets avoid cumulative observation-phase drift.
                if(elapsed/10000>lastResource) {
                    resource("playback",elapsed,0);lastResource=elapsed/10000;
                    if(elapsed%60000<1000&&descriptorMinutes.add(cycle))descriptors("playback_minute_"+cycle);
                }
                Thread.sleep(80);
            }
            descriptors("playback_after");
            command(2,0,0,-1);waitFor(s->s.getPhase()==PlaybackPhase.PAUSED);
            onMain(()->{session.close();return null;});waitFor(s->s.getPhase()==PlaybackPhase.RELEASED);
            Thread.sleep(500);resource("released",seconds*1000L,0);descriptors("playback_released");
            System.out.println("PASS: playback resource counterpart completed; observations are not leak-free acceptance");
        } finally {onMain(()->{session.close();return null;});}
    }
}
