"""Actual GPU/AAudio output recording, followed by independent video/PCM/timeline checks.
Does not install a business app or change system settings. Requires ffmpeg, numpy, Android SDK35.
"""
import argparse
import json
import os
import re
from pathlib import Path
import subprocess
import time
import uuid
import zipfile
from contextlib import contextmanager
from threading import Event, Thread
import numpy as np
from run_frame_capture_test import run, digest

ROOT = Path(__file__).resolve().parents[1]


def binary(command):
    return subprocess.run(list(map(str, command)), check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=40).stdout


def verify_cache_handoff(path, before, resumed, duration):
    """Decode the one MP4 and match the fixture's flashes to its audio pulses."""
    probe = json.loads(binary(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', path]))
    assert [s['codec_name'] for s in probe['streams'] if s['codec_type'] == 'video'] == ['h264']
    assert [s['codec_name'] for s in probe['streams'] if s['codec_type'] == 'audio'] == ['aac']
    pts = json.loads(binary(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_frames',
                             '-show_entries', 'frame=best_effort_timestamp_time', '-of', 'json', path]))
    times = np.array([float(f['best_effort_timestamp_time']) for f in pts['frames']])
    frames = np.frombuffer(binary(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:v:0', '-vf', 'scale=80:60',
                                   '-fps_mode', 'passthrough', '-pix_fmt', 'rgb24', '-f', 'rawvideo', '-']),
                           np.uint8).reshape(-1, 60, 80, 3)
    pcm = np.frombuffer(binary(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:0', '-ar', '48000', '-ac', '1',
                                '-f', 'f32le', '-']), np.float32)
    assert len(times) == len(frames) and len(frames) > 90
    assert abs(times[0]) < .002 and np.all(np.diff(times) > 0)
    duration_s = float(probe['format']['duration'])
    assert abs(duration_s - duration) < .25 and abs(len(pcm) / 48000 - duration_s) < .12
    assert abs(times[-1] - duration_s) < .12
    gaps = np.diff(times)
    # Rebuilding the video graph can hold the previous picture. Long gaps
    # should be confined to the handoff, with normal cadence on both sides.
    steady = (times[1:] <= before - .3) | (times[:-1] >= resumed + .3)
    assert float(gaps[steady].max()) < .2, ('video stopped outside the handoff', gaps[steady].max())
    luminance = float(frames.mean(axis=(1, 2, 3)).min())
    assert luminance > 8, ('black frame', luminance)
    white = frames[:, 26:34, 35:45].mean(axis=(1, 2, 3)) > 225
    flashes = times[np.r_[False, white[1:] & ~white[:-1]]]
    marker = frames[:, 3:7, 3:10].astype(float).mean(axis=(1, 2))
    energies = np.sqrt(np.mean(pcm[:len(pcm) // 240 * 240].reshape(-1, 240) ** 2, axis=1))
    active = energies > .015
    pulses = np.flatnonzero(np.r_[active[0], active[1:] & ~active[:-1]]) * .005
    windows = []
    for start, end, channel in ((.35, before - .3, 0), (resumed + .3, duration - .25, 1)):
        mask = (times >= start) & (times < end)
        assert mask.sum() > 30
        assert np.min(marker[mask, channel] - marker[mask, 1 - channel]) > 100
        stamps = flashes[(flashes >= start) & (flashes < end)]
        assert len(stamps) >= 2, ('missing flash', start, end, flashes.tolist())
        audio = pulses[(pulses >= start - .12) & (pulses < end + .12)]
        assert len(audio) >= 2, ('missing audio pulses', start, end, pulses.tolist())
        offsets = [float(audio[np.argmin(np.abs(audio - stamp))] - stamp) for stamp in stamps]
        windows.append(dict(start_s=start, end_s=end, flash_s=stamps.tolist(), pulse_s=audio.tolist(),
                            offsets_s=offsets))
    report = dict(duration_s=duration_s, video_frames=len(frames), minimum_frame_luminance=luminance,
                  longest_frame_interval_s=float(gaps.max()), fallback_request_s=before,
                  recovered_frame_s=resumed, sync_limit_s=.12, windows=windows)
    (path.parent / 'recording-fallback-analysis.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
    assert all(abs(offset) < .12 for row in windows for offset in row['offsets_s']), report


@contextmanager
def output_trace(adb, path):
    # Collect live: unrelated device traffic can evict the first recording's sparse events
    # before the resource/Writer cases finish. Do not change device logging properties.
    with path.open('wb') as stream:
        stop, seen, failures = Event(), set(), []
        def collect():
            try:
                while not stop.is_set():
                    # Finite dumps also flush on Windows adb versions that buffer a sparse
                    # continuous logcat stream until its client is terminated.
                    data = binary(adb+['logcat','-d','-v','brief','-s','PlaybackRecord:I'])
                    for line in data.splitlines(keepends=True):
                        if line not in seen:
                            seen.add(line); stream.write(line)
                    stream.flush()
                    stop.wait(.5)
            except Exception as error:
                failures.append(error)
        thread = Thread(target=collect, daemon=True)
        thread.start()
        try:
            yield
        finally:
            stop.set(); thread.join(timeout=45)
            if thread.is_alive(): raise RuntimeError('recording diagnostic reader did not exit')
            if failures: raise RuntimeError('recording diagnostic reader failed') from failures[0]


def verify(output, marks, pcm_states):
    path = output / 'actual.mp4'
    probe = json.loads(run(['ffprobe','-v','error','-show_streams','-show_format','-of','json',path]))
    video = next(s for s in probe['streams'] if s['codec_type']=='video')
    audio = next(s for s in probe['streams'] if s['codec_type']=='audio')
    assert (video['width'],video['height'])==(320,180)
    assert video['codec_name']=='h264' and audio['codec_name']=='aac'
    pts = json.loads(run(['ffprobe','-v','error','-select_streams','v','-show_frames',
        '-show_entries','frame=best_effort_timestamp_time','-of','json',path]))
    times = np.array([float(f['best_effort_timestamp_time']) for f in pts['frames']])
    assert np.all(np.diff(times)>0) and abs(times[0])<.002
    frames = np.frombuffer(binary(['ffmpeg','-v','error','-i',path,'-map','0:v:0','-vsync','0','-f','rawvideo','-pix_fmt','rgb24','-']),np.uint8).reshape(-1,180,320,3)
    assert len(times)==len(frames)
    pcm = np.frombuffer(binary(['ffmpeg','-v','error','-i',path,'-map','0:a:0','-ar','48000','-ac','1','-f','f32le','-']),np.float32)
    def window(a,b):return (times>=a)&(times<b)
    def samples(a,b):return pcm[int(a*48000):int(b*48000)]
    def rms(a,b):return float(np.sqrt(np.mean(samples(a,b)**2)))
    def color(a,b):
        rgb=frames[window(a,b),40:60,90:110].astype(float).mean(axis=(1,2))
        assert len(rgb)>3
        return rgb
    m={k:v/1000 for k,v in marks.items()}
    first=color(.4,m['gray']-.2);assert np.min(first[:,0]-first[:,1])>100,'original color'
    gray=color(m['gray']+.35,m['color_half_crop']-.2)
    assert np.max(np.abs(gray[:,0]-gray[:,1]))<4 and np.max(np.abs(gray[:,1]-gray[:,2]))<4,'actual gray segment'
    last=color(m['color_half_crop']+.4,m['pause']-.2);assert np.min(last[:,0]-last[:,1])>100,'return to original'
    # volume/mute act upstream of existing playback buffers. The requirement is to record
    # what is actually played, including that existing transition, not to substitute UI ack
    # time for actual AAudio consumption. Native diagnostics contain only silence boundaries.
    silent=next(t for t,yes in pcm_states if yes and m['mute']<t<m['sound'])
    audible=next(t for t,yes in pcm_states if not yes and t>m['sound'])
    assert rms(silent+.08,m['sound']-.2)<.0003,'actual final PCM silence must be encoded silence'
    assert rms(audible+.08,m['color_half_crop']-.2)>.005,'actual final PCM sound returns during 2x loop'
    assert rms(m['pause']+.4,m['resume']-.2)<.0003,'paused interval remains silent'
    assert rms(m['resume']+.4,m['end']-.2)>.002,'resume audible'
    assert rms(m['end']-.12,m['end']-.04)>.001,'audio immediately before stop is retained'
    normal=np.quantile(np.abs(samples(m['sound']+.4,m['color_half_crop']-.2)),.75)
    reduced=np.quantile(np.abs(samples(m['color_half_crop']+.4,m['pause']-.2)),.75)
    assert .4 < reduced/normal < .6,('actual half-volume PCM',reduced/normal)
    still=frames[window(m['pause']+.3,m['resume']-.2)]
    assert np.max(np.mean(np.abs(still.astype(float)-still[0]),axis=(1,2,3)))<2,'pause must hold the actual picture'
    before=frames[window(.4,m['gray']-.2)]
    assert before[:,15:135,0:25].mean()<4,'fit pillarbox'
    assert frames[window(m['color_half_crop']+.4,m['pause']-.2),20:60,0:20].mean()>30,'crop fills old bars'
    # Host overlay is composited independently of video effects, then cleared while recording.
    patch=frames[window(.4,m['gray']-.2),155:175,5:35].mean(axis=(0,1,2))
    assert patch[0]<10 and min(patch[1:])>230,'actual transparent host overlay'
    assert frames[window(m['color_half_crop']+.4,m['pause']-.2),155:175,5:35,1].mean()<30,'overlay cleared'
    # Flash/audio pulses share source time; compare independent decoded output during steady sound.
    white=frames[:,80:100,145:175].mean(axis=(1,2,3))>225
    flashes=times[np.r_[False,white[1:]&~white[:-1]]]
    slow=np.diff(flashes[(flashes>.4)&(flashes<m['mute']-.2)])
    fast=np.diff(flashes[(flashes>m['rate2']+.4)&(flashes<m['pause']-.2)])
    assert len(slow)>0 and len(fast)>2 and abs(np.median(slow)-1)<.15 and abs(np.median(fast)-.5)<.1,'2x is preserved as actual output timing'
    # AAudio device-consumption timestamp and display callback are software evidence, not physical
    # speaker/panel measurement. AAC output delay is allowed up to one codec frame plus one video frame.
    sync=[]
    for t in flashes:
        if not (.5<t<m['gray']-.2 or m['sound']+.4<t<m['color_half_crop']-.2):continue
        begin=max(0,int((t-.16)*48000));end=min(len(pcm),int((t+.16)*48000))
        energies=np.convolve(pcm[begin:end]**2,np.ones(240)/240,mode='valid')
        if len(energies):
            peak=energies.max();active=np.flatnonzero(energies>peak*.5)
            if len(active):sync.append((begin+int(active[0]))/48000-t)
    sync_pass=bool(sync) and max(abs(x) for x in sync)<.12
    duration=float(probe['format']['duration'])
    assert abs(duration-m['end'])<.25 and abs(len(pcm)/48000-duration)<.12,'common elapsed timeline'
    # Rotated source stays upright, and a paused silent source still makes a valid real-time file.
    for name,size in [('rotated.mp4',(240,320)),('silent-out.mp4',(320,240))]:
        one=json.loads(run(['ffprobe','-v','error','-show_streams','-of','json',output/name]))
        v=next(s for s in one['streams'] if s['codec_type']=='video');assert (v['width'],v['height'])==size
        if name=='silent-out.mp4':
            data=np.frombuffer(binary(['ffmpeg','-v','error','-i',output/name,'-map','0:a:0','-f','f32le','-']),np.float32)
            assert np.max(np.abs(data))<.0003
        if name=='rotated.mp4':
            actual=np.frombuffer(binary(['ffmpeg','-v','error','-i',output/name,'-frames:v','1','-f','rawvideo','-pix_fmt','rgb24','-']),np.uint8).reshape(320,240,3)
            expected=np.frombuffer(binary(['ffmpeg','-v','error','-i',output/'rotate.mp4','-frames:v','1','-f','rawvideo','-pix_fmt','rgb24','-']),np.uint8).reshape(320,240,3)
            assert np.abs(actual.astype(float)-expected).mean()<5,'actual display rotation matches independent source decode'
    result={'frames':len(frames),'duration_s':duration,'pcm_samples':len(pcm),'av_pulse_offsets_s':sync,
        'volume_ratio':float(reduced/normal),'pulse_period_1x_s':float(np.median(slow)),'pulse_period_2x_s':float(np.median(fast)),
        'actual_pcm_silence_s':silent,'actual_pcm_audible_s':audible,'mute_command_s':m['mute'],'unmute_command_s':m['sound'],
        'mixed_pixels_audio_geometry_pause':'PASS'}
    # Preserve independent geometry/PCM findings; an A/V failure still fails this run
    # with the exact original 120ms bound, after checking the remaining saved media.
    (output/'media-analysis.json').write_text(json.dumps({**result,'sync_status':'PASS'if sync_pass else'FAIL',
        'status':'PASS'if sync_pass else'FAIL','sync_limit_s':.12},indent=2),encoding='utf-8')
    assert sync_pass,('recorded audio/video pulse sync',sync)
    return result


def verify_presentation(output, origin, marks):
    """Compare the synthetic fixture's pixels with the actual display callback's source PTS.

    This catches a shared OES texture advancing while older timestamps remain queued.
    It is software output evidence, not a measurement of the panel or speaker.
    """
    records=[]
    for line in (output/'native-direct.log').read_text(encoding='utf-8').splitlines():
        if 'event=video_time ' not in line:continue
        values=dict(re.findall(r'(\w+)=(\S+)',line))
        records.append((int(values['now_ns']),int(values['pts']),int(values['start'])))
    checked=[];was_white=False
    for line in (output/'device.log').read_text(encoding='utf-8').splitlines():
        if not line.startswith('TEST_DISPLAY_PIXEL '):continue
        values=dict(re.findall(r'(\w+)=(\S+)',line))
        stamp=int(values['image_ns']);white=min(map(int,values['rgb'].split(',')))>245
        rising=white and not was_white;was_white=white
        if not rising or not .2<(stamp-origin)/1e9<marks['end']/1000-.2:continue
        match=min(records,key=lambda value:abs(value[0]-stamp)) if records else None
        distance=abs(match[0]-stamp) if match else None
        # The fixture flashes at each whole source second. Its MP4 edit-list offset
        # is included in segment.start; the A-B span is exactly 1000..3000ms.
        phase=(match[1]-match[2])%1000000000 if match else None
        checked.append({'elapsed_s':(stamp-origin)/1e9,'callback_distance_ms':distance/1e6 if match else None,
            'source_phase_s':phase/1e9 if match else None,
            'pass':bool(match and distance<30000000 and phase<120000001)})
    result={'status':'PASS' if len(checked)>=5 and all(item['pass']for item in checked)else'FAIL',
        'checks':checked,'scope':'synthetic fixture Surface pixels versus scheduled source frame; not physical presentation'}
    (output/'presentation-analysis.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    return result


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--device',required=True);p.add_argument('--sdk',type=Path,required=True)
    p.add_argument('--artifact',type=Path,default=ROOT/'android/build/outputs/aar/android-debug.aar')
    p.add_argument('--writer-jar',type=Path,help='Actual compiled host recording Writer; installs the isolated test Demo')
    p.add_argument('--direct-log',action='store_true',help='API30+ shell test only: preserve SDK diagnostic messages in an owned file')
    p.add_argument('--trace-stop',action='store_true',help='record isolated recording-stop timing')
    p.add_argument('--delay-stop',action='store_true',help='simulate a slow recording audio detach in the debug shell runner')
    p.add_argument('--trace-presentation',action='store_true',help='Opt-in debug-only frame/PCM timing and test Surface pixel checks; requires --direct-log')
    args=p.parse_args()
    if args.direct_log and args.writer_jar:p.error('--direct-log is only supported by the independent shell runner')
    if args.trace_stop and args.writer_jar:p.error('--trace-stop is only supported by the independent shell runner')
    if args.delay_stop and args.writer_jar:p.error('--delay-stop is only supported by the independent shell runner')
    if args.trace_presentation and not args.direct_log:p.error('--trace-presentation requires --direct-log')
    out=ROOT/'build/verification/output-recording'/(time.strftime('%Y%m%d-%H%M%S-')+uuid.uuid4().hex[:8]);out.mkdir(parents=True)
    adb=['adb','-s',args.device];sdk=args.sdk;bt=sdk/'build-tools/35.0.0';android=sdk/'platforms/android-35/android.jar'
    compiler=sdk/'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
    run([compiler,'-std=c++17','-O1','-shared','-fPIC',ROOT/'android/src/test/cpp/recording_failure_test.cpp',
         '-lmediandk','-landroid','-o',out/'librecording_test.so'])
    if args.direct_log:
        run([compiler,'-std=c++17','-O1','-shared','-fPIC',ROOT/'android/src/test/cpp/device_test_logging.cpp',
             '-ldl','-o',out/'libdevice_test_logging.so'])
    with zipfile.ZipFile(args.artifact)as aar:
        (out/'sdk.jar').write_bytes(aar.read('classes.jar'))
        for name in ['libc++_shared.so','libgstreamer_android.so','libplayback_native.so']:(out/name).write_bytes(aar.read('jni/arm64-v8a/'+name))
        sdk_assets={name:aar.read(name)for name in aar.namelist()if name.startswith('assets/')and not name.endswith('/')}
    cache=Path(os.environ.get('GRADLE_USER_HOME',str(Path.home()/'.gradle')))/'caches/modules-2/files-2.1'
    deps=[next((cache/g/n/v).glob('*/'+n+'-'+v+'.jar')) for g,n,v in [('org.jetbrains.kotlin','kotlin-stdlib','2.3.10'),
        ('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.7.3'),('org.jetbrains.kotlinx','kotlinx-coroutines-android','1.7.3')]]
    if args.writer_jar:
        writer=out/'writer.jar'
        with zipfile.ZipFile(args.writer_jar)as original,zipfile.ZipFile(writer,'w')as subset:
            for name in original.namelist():
                if name.startswith('com/ai/justsoso/support/media/')and name.endswith('.class'):subset.writestr(name,original.read(name))
        deps.append(writer)
    classes=out/'classes';classes.mkdir();source=ROOT/'android/src/test/device/OutputRecordingShell.java'
    run(['javac','-encoding','UTF-8','--release','17','-cp',os.pathsep.join(map(str,[android,out/'sdk.jar',*deps])),'-d',classes,source,
        ROOT/'android/src/test/device/OutputRecordingActivity.java',ROOT/'android/src/test/device/RecordingResourceProbe.java'])
    run([bt/'d8.bat','--min-api','26','--lib',android,'--output',out/'test.jar',out/'sdk.jar',*deps,*classes.rglob('*.class')])
    pattern='color=c=red:size=320x240:rate=30:duration=12,drawbox=x=160:y=0:w=160:h=120:c=lime:t=fill,drawbox=x=0:y=120:w=160:h=120:c=blue:t=fill,drawbox=x=160:y=120:w=160:h=120:c=yellow:t=fill,drawbox=x=128:y=96:w=64:h=48:c=white:t=fill:enable=lt(mod(t\\,1)\\,0.12)'
    run(['ffmpeg','-v','error','-f','lavfi','-i',pattern,'-f','lavfi','-i','aevalsrc=0.2*sin(2*PI*440*t)*(0.2+0.8*lt(mod(t\\,1)\\,0.12)):s=48000:d=12',
        '-c:v','libx264','-bf','2','-g','30','-pix_fmt','yuv420p','-c:a','aac','-shortest',out/'source.mp4'])
    run(['ffmpeg','-v','error','-display_rotation','90','-i',out/'source.mp4','-an','-c','copy',out/'rotate.mp4'])
    run(['ffmpeg','-v','error','-i',out/'source.mp4','-an','-c','copy',out/'silent.mp4'])
    remote='/data/local/tmp/playback-record-'+uuid.uuid4().hex[:12];run(adb+['shell','mkdir','-p',remote])
    test_sources=[source,ROOT/'android/src/test/device/OutputRecordingActivity.java',
        ROOT/'android/src/test/device/RecordingResourceProbe.java',ROOT/'android/src/test/cpp/recording_failure_test.cpp',Path(__file__)]
    if args.direct_log:test_sources.append(ROOT/'android/src/test/cpp/device_test_logging.cpp')
    source_hashes={str(path.relative_to(ROOT)):digest(path)for path in test_sources}
    (out/'inputs.json').write_text(json.dumps({'remote':remote,'artifact_sha256':digest(args.artifact),
        'native_sha256':digest(out/'libplayback_native.so'),'test_sources':source_hashes,'direct_log':args.direct_log,
        'trace_presentation':args.trace_presentation,'trace_stop':args.trace_stop,'delay_stop':args.delay_stop},indent=2),encoding='utf-8')
    for name in ['test.jar','libc++_shared.so','libgstreamer_android.so','libplayback_native.so','librecording_test.so','source.mp4','rotate.mp4','silent.mp4']:run(adb+['push',out/name,remote+'/'+name])
    if args.direct_log:run(adb+['push',out/'libdevice_test_logging.so',remote+'/libdevice_test_logging.so'])
    run(adb+['shell','input','keyevent','KEYCODE_WAKEUP','KEYCODE_SHIFT_LEFT'])
    with output_trace(adb, out/'output-trace.log'):
        if args.writer_jar:
            manifest=out/'AndroidManifest.xml'
            manifest.write_text('''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.ai.playback.ratetest">
              <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
              <application android:debuggable="true" android:extractNativeLibs="true" android:label="Playback Recording Test" android:icon="@android:drawable/ic_menu_camera">
                <activity android:name="com.ai.playback.recordtest.OutputRecordingActivity" android:exported="true" android:screenOrientation="portrait">
                  <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                </activity></application></manifest>''',encoding='utf-8')
            unsigned,signed=out/'test-unsigned.apk',out/'record-test.apk'
            run([bt/'aapt2.exe','link','-I',android,'--manifest',manifest,'-o',unsigned])
            with zipfile.ZipFile(unsigned,'a')as apk,zipfile.ZipFile(out/'test.jar')as dex:
                apk.writestr('classes.dex',dex.read('classes.dex'))
                for name in ['source.mp4','rotate.mp4','silent.mp4']:apk.write(out/name,'assets/'+name)
                for name in ['libc++_shared.so','libgstreamer_android.so','libplayback_native.so','librecording_test.so']:apk.write(out/name,'lib/arm64-v8a/'+name)
                for name,data in sdk_assets.items():apk.writestr(name,data)
            run([bt/'apksigner.bat','sign','--ks',Path.home()/'.android/debug.keystore','--ks-pass','pass:android','--out',signed,unsigned])
            run(adb+['install','--no-incremental','-r',signed],timeout=90)
            package='com.ai.playback.ratetest'
            run(adb+['shell','am','force-stop',package])
            # Unique marker per run: overwrite only this Demo's status, never user content.
            run(adb+['shell','run-as',package,'mkdir','-p','files'])
            run(adb+['shell','run-as',package,'sh','-c',"'echo RUNNING > files/record.status'"])
            run(adb+['shell','am','start','-W','-n',package+'/com.ai.playback.recordtest.OutputRecordingActivity'])
            deadline=time.monotonic()+150
            status=b''
            while time.monotonic()<deadline:
                status=subprocess.run(adb+['exec-out','run-as',package,'cat','files/record.status'],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=10).stdout.strip()
                if status in (b'PASS',b'FAIL'):break
                run(adb+['shell','input','keyevent','KEYCODE_WAKEUP','KEYCODE_SHIFT_LEFT']);time.sleep(4)
            (out/'device.log').write_bytes(binary(adb+['exec-out','run-as',package,'cat','files/record.log']))
            success=status==b'PASS'
            run(adb+['shell','am','force-stop',package])
        else:
            with (out/'device.log').open('w',encoding='utf-8')as log:
                logging_env=['PLAYBACK_TEST_LOG_FILE='+remote+'/native-direct.log']if args.direct_log else []
                if args.trace_stop:logging_env+=['PLAYBACK_TEST_RECORDING_STOP_TRACE=1']
                if args.delay_stop:logging_env+=['PLAYBACK_TEST_RECORDING_DETACH_DELAY=1']
                if args.trace_presentation:logging_env+=['PLAYBACK_TEST_PRESENTATION_TRACE=1','PLAYBACK_TEST_DISPLAY_TIMELINE=1']
                process=subprocess.Popen(adb+['shell','env',*logging_env,'LD_LIBRARY_PATH='+remote,'CLASSPATH='+remote+'/test.jar','app_process','/system/bin','com.ai.playback.recordtest.OutputRecordingShell',remote],stdout=log,stderr=subprocess.STDOUT)
                deadline=time.monotonic()+150
                while process.poll()is None and time.monotonic()<deadline:
                    run(adb+['shell','input','keyevent','KEYCODE_WAKEUP','KEYCODE_SHIFT_LEFT']);time.sleep(4)
                if process.poll()is None:process.kill();raise RuntimeError('recording test timeout: '+str(out))
            success=process.returncode==0
    text=(out/'device.log').read_text(encoding='utf-8');print(text,flush=True)
    # Preserve exact process logs even when an independent resource/media assertion fails.
    if args.direct_log:
        captured=subprocess.run(adb+['pull',remote+'/native-direct.log',str(out/'native-direct.log')],
            stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=30)
        (out/'diagnostic-collection.log').write_bytes(captured.stdout)
    (out/'execution.json').write_text(json.dumps({'remote':remote,'device_steps_passed':success},indent=2),encoding='utf-8')
    assert success and text.count('PASS:')>=2,'actual recording acceptance failed: '+str(out)
    marks={line.split()[1]:int(line.split()[2])for line in text.splitlines()if line.startswith('MARK ')}
    pid=next(line.split()[1]for line in text.splitlines()if line.startswith('RECORDING_PID '))
    import re
    diagnostic=out/'output-trace.log'
    if args.direct_log:
        diagnostic=out/'native-direct.log'
        assert captured.returncode==0,'direct diagnostic capture failed: '+str(out)
        assert 'TEST_LOG_READY pid='+pid in diagnostic.read_text(encoding='utf-8'),'direct logger belongs to actual test process'
    trace='\n'.join(line for line in diagnostic.read_text(encoding='utf-8').splitlines()
                    if re.match(r'^I/PlaybackRecord\(\s*'+pid+r'\)',line))
    started=re.search(r'event=started id=(\S+) origin_ns=(\d+)',trace)
    assert started,'final PCM/display diagnostic origin present'
    origin=int(started[2]);identity=started[1]
    pcm_states=[((int(t)-origin)/1e9,silent=='1')for ident,t,silent in
        re.findall(r'event=pcm_state id=(\S+) time_ns=(\d+) silent=(\d)',trace)if ident==identity]
    for name in ['actual.mp4','rotated.mp4','silent-out.mp4','eof.mp4']+(['published.mp4']if args.writer_jar else []):
        if args.writer_jar:
            folder=binary(adb+['exec-out','run-as',package,'cat','files/record.path']).decode().strip()
            import re
            assert re.fullmatch(r'recording_[0-9a-f]+',folder),'valid owned test directory'
            (out/name).write_bytes(binary(adb+['exec-out','run-as',package,'cat','files/'+folder+'/'+name]))
        else:run(adb+['pull',remote+'/'+name,out/name])
    presentation=verify_presentation(out,origin,marks)if args.trace_presentation else None
    result=verify(out,marks,pcm_states)
    if presentation:
        assert presentation['status']=='PASS','display content differs from its scheduled source frame: '+str(out)
        result['presentation']=presentation
    if args.writer_jar:
        assert 'PASS: actual app recording Writer MediaStore' in text
        pixels=np.frombuffer(binary(['ffmpeg','-v','error','-i',out/'published.mp4','-vsync','0','-f','rawvideo','-pix_fmt','rgb24','-']),np.uint8).reshape(-1,240,320,3)
        first=pixels[5:15,30:60,40:70].mean(axis=(0,1,2));last=pixels[-15:-5,30:60,40:70].mean(axis=(0,1,2))
        assert first[0]-first[1]>100 and max(last)-min(last)<4,'actual Writer published original→gray playback output'
        result['actual_writer']='MediaStore published/mixed-pixels/readback/cancel/failure PASS'
        result['writer_jar_sha256']=digest(args.writer_jar)
    result.update({'device':args.device,'artifact':str(args.artifact),'artifact_sha256':digest(args.artifact),
        'native_sha256':digest(out/'libplayback_native.so'),'source_sha256':digest(source),'remote':remote,'marks_ms':marks,
        'test_sources':source_hashes,
        'diagnostic_source':diagnostic.name,
        'test_logging_sha256':digest(out/'libdevice_test_logging.so')if args.direct_log else None})
    (out/'result.json').write_text(json.dumps(result,indent=2),encoding='utf-8');print('PASS: independent recording pixels/PCM/timeline; evidence='+str(out),flush=True)


if __name__=='__main__':main()
