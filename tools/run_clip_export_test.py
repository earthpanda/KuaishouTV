"""Production SDK precise GPU clip export; independent FFmpeg video/audio oracle, no business APK install."""
import argparse
from array import array
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import time
import uuid
import zipfile
from PIL import Image, ImageChops, ImageStat

ROOT = Path(__file__).resolve().parents[1]


def run(command, timeout=90, binary=False):
    result = subprocess.run(list(map(str, command)), stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if result.returncode:
        raise RuntimeError(str(command[0]) + ' failed:\n' + result.stderr.decode('utf-8', errors='replace'))
    return result.stdout if binary else result.stdout.decode('utf-8', errors='replace')


def probe(path):
    return json.loads(run(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', path]))


def frames(path):
    data = json.loads(run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_frames',
        '-show_entries', 'frame=best_effort_timestamp_time,pict_type', '-of', 'json', path]))
    return [float(frame['best_effort_timestamp_time']) for frame in data['frames']]


def rgb(path):
    return run(['ffmpeg', '-v', 'error', '-noautorotate', '-i', path, '-map', '0:v:0',
        '-fps_mode', 'passthrough', '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-'], binary=True)


def pcm(path, track=0):
    return array('f', run(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:' + str(track),
        '-ac', '1', '-ar', '48000', '-f', 'f32le', '-'], binary=True))


def verify_file(path, source, audio, reference_pts, source_pixels, grayscale=False):
    metadata = probe(path)
    streams = metadata['streams']
    video = next(s for s in streams if s['codec_type'] == 'video')
    assert video['codec_name'] == 'h264'
    assert len([s for s in streams if s['codec_type'] == 'audio']) == (audio is not None)
    assert not any(s['codec_type'] == 'subtitle' for s in streams)
    output_pts = frames(path)
    selected = [i for i, pts in enumerate(reference_pts) if 1.137 <= pts < 4.479]
    assert len(output_pts) == len(selected), (path.name, len(output_pts), len(selected))
    # First selected picture covers clip start; remaining VFR times retain the A-relative clock.
    # This explicitly tests silent-source start coverage as well as audio/video common origin.
    expected_pts = [0.] + [reference_pts[index]-1.137 for index in selected[1:]]
    timeline_error = max(abs(pts-expected) for pts, expected in zip(output_pts, expected_pts))
    assert timeline_error <= .002, (path.name, 'video timestamp error', timeline_error)
    assert abs(float(metadata['format']['duration']) - 3.342) <= .035
    pixels = rgb(path)
    size = (video['width'], video['height'])
    stride = size[0] * size[1] * 3
    assert len(pixels) == len(output_pts)*stride, (path.name, 'complete pixel decode')
    errors = []
    neutral_errors = []
    if grayscale:
        # Every output frame must be neutral, including frames after playback/next-choice changes.
        # This oracle reads decoded test outputs only; the production video path never reads back.
        for frame in range(len(output_pts)):
            actual = Image.frombytes('RGB', size, pixels[frame*stride:(frame+1)*stride])
            r,g,b = actual.split()
            chroma = max(ImageStat.Stat(ImageChops.difference(a,b)).mean[0] for a,b in [(r,g),(g,b),(r,b)])
            assert chroma <= 3, (path.name, 'non-neutral frame', frame, chroma)
            neutral_errors.append(chroma)
    for frame in [0, len(selected)//2, len(selected)-1]:
        actual = Image.frombytes('RGB', size, pixels[frame*stride:(frame+1)*stride])
        index = selected[frame]
        expected = Image.frombytes('RGB', size, source_pixels[index*stride:(index+1)*stride])
        if grayscale:
            r,g,b = expected.split()
            assert ImageStat.Stat(ImageChops.difference(r,g)).mean[0] > 20, 'oracle fixture must be colorful'
            # PIL's ITU-R 601 luma is an independent 8-bit implementation of .299/.587/.114.
            expected = expected.convert('L').convert('RGB')
        error = sum(ImageStat.Stat(ImageChops.difference(actual, expected)).mean)/3
        assert error <= 8, (path.name, 'independent pixel error', frame, error)
        errors.append(error)
    audio_result = None
    if audio is not None:
        decoded = pcm(path)
        segment = decoded[48000:96000]
        crossings = sum(segment[i] <= 0 < segment[i+1] for i in range(len(segment)-1))
        expected_tone = [440,880][audio]
        assert abs(crossings-expected_tone) <= 12, (path.name, 'selected track/tone', crossings)
        # Track 1 has a loud 100ms pulse each whole source second. Check its attack against A.
        marker_result=None
        if audio == 1:
            windows = [math.sqrt(sum(x*x for x in decoded[i:i+480])/480)
                for i in range(0, min(len(decoded), 3*48000)-480,480)]
            attacks = [i*.01 for i in range(1,len(windows)) if windows[i]>.18 and windows[i-1]<=.18]
            assert len(attacks) >= 2, (path.name, 'audible timing markers', attacks)
            error = min(abs(attack-.863) for attack in attacks)
            assert error <= .03, (path.name, 'audio marker vs requested A', error, attacks)
            marker_result={'attacks_s':attacks,'error_s':error}
        audio_result = {'tone_hz':crossings,'samples':len(decoded),'marker':marker_result}
    return {'file':path.name,'grayscale':grayscale,'video_frames':len(output_pts),'timestamp_error_s':timeline_error,
        'max_frame_chroma_error':max(neutral_errors,default=None),
        'pixel_mean_errors':errors,'audio':audio_result,'metadata':metadata}


OUTPUTS=[('track-one.mp4','source.mp4',1),('track-zero.mp4','source.mp4',0),
    ('omit-audio.mp4','source.mp4',None),('rotated-out.mp4','rotated.mp4',1),
    ('silent-out.mp4','silent.mp4',None),('concurrent.mp4','source.mp4',1)]
GRAYSCALE_OUTPUTS=[('gray-track-one.mp4','source.mp4',1),('gray-track-zero.mp4','source.mp4',0),
    ('gray-omit-audio.mp4','source.mp4',None),('gray-rotated-out.mp4','rotated.mp4',1),
    ('gray-silent-out.mp4','silent.mp4',None),('gray-concurrent.mp4','source.mp4',1)]


def analyze(output,args,remote):
    log=(output/'device.log').read_text(encoding='utf-8')
    assert 'PASS: production precise clip export' in log
    inputs=json.loads((output/'inputs.json').read_text(encoding='utf-8'))
    artifact_hash=hashlib.sha256(args.artifact.read_bytes()).hexdigest()
    assert inputs['artifact_sha256']==artifact_hash, 'reanalysis requires the very same AAR'
    oracle=[];reference_pts=frames(output/'source.mp4');source_pixels=rgb(output/'source.mp4')
    for name,source,audio in OUTPUTS+GRAYSCALE_OUTPUTS+(
            [('published.mp4','source.mp4',1),('gray-published.mp4','source.mp4',1)] if args.app_demo else []):
        oracle.append(verify_file(output/name,output/source,audio,reference_pts,source_pixels,
            grayscale=name.startswith('gray-')))
    # MediaMuxer track order follows format availability, not a guaranteed video-first order.
    source_video=next(s for s in probe(output/'rotated.mp4')['streams'] if s['codec_type']=='video')
    source_rotation=next(s['rotation'] for s in source_video.get('side_data_list',[]) if 'rotation' in s)
    for name in ['rotated-out.mp4','gray-rotated-out.mp4']:
        rotated=next(s for item in oracle if item['file']==name
            for s in item['metadata']['streams'] if s['codec_type']=='video')
        output_rotation=next(s['rotation'] for s in rotated.get('side_data_list',[]) if 'rotation' in s)
        assert abs(source_rotation)==90 and (source_rotation-output_rotation)%360==0, 'actual rotation direction retained'
    receipt={'result':'PASS','device':args.device,'artifact_sha256':artifact_hash,
        'remote':remote,'independent_outputs':oracle,'source_sha256':hashlib.sha256((output/'source.mp4').read_bytes()).hexdigest(),
        'writer_jar_sha256':hashlib.sha256(args.writer_jar.read_bytes()).hexdigest() if args.writer_jar else None,
        'scope':'actual SDK codec/EGL/muxer'+('; real host MediaStore writer, independent Demo; business UI not installed' if args.app_demo else ''),
        'analysis_script_sha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        'reanalysis':bool(args.verify_existing)}
    (output/'result.json').write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
    print('PASS: independent decoded frames, timestamps, selected audio, sound timing and rotation. '+str(output/'result.json'),flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT/'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--writer-jar', type=Path, help='Actual compiled host jar containing ClipMp4Writer')
    parser.add_argument('--app-demo', action='store_true', help='Install independent Demo for actual MediaStore publication/cancel tests')
    parser.add_argument('--verify-existing',type=Path,help='Reanalyze already pulled outputs; requires the same AAR and a successful real device log')
    args = parser.parse_args()
    if bool(args.writer_jar) != args.app_demo:
        parser.error('--writer-jar and --app-demo must be used together')
    if args.verify_existing:
        output=args.verify_existing
        analyze(output,args,json.loads((output/'inputs.json').read_text(encoding='utf-8'))['remote'])
        return
    output = ROOT/'build/verification/clip-export'/(time.strftime('%Y%m%d-%H%M%S-')+uuid.uuid4().hex[:8])
    output.mkdir(parents=True)
    print('Evidence: '+str(output),flush=True)
    adb = ['adb','-s',args.device]
    with zipfile.ZipFile(args.artifact) as aar:
        (output/'sdk.jar').write_bytes(aar.read('classes.jar'))
        for name in ['libc++_shared.so','libgstreamer_android.so','libplayback_native.so']:
            (output/name).write_bytes(aar.read('jni/arm64-v8a/'+name))
    cache = Path(os.environ.get('GRADLE_USER_HOME',str(Path.home()/'.gradle')))/'caches/modules-2/files-2.1'
    dependencies = []
    for group,name,version in [('org.jetbrains.kotlin','kotlin-stdlib','2.3.10'),
            ('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.7.3'),
            ('org.jetbrains.kotlinx','kotlinx-coroutines-android','1.7.3')]:
        matches = list((cache/group/name/version).glob('*/'+name+'-'+version+'.jar'))
        assert len(matches)==1, name
        dependencies += matches
    if args.writer_jar:
        writer=output/'writer.jar'
        with zipfile.ZipFile(args.writer_jar) as original,zipfile.ZipFile(writer,'w') as subset:
            for name in original.namelist():
                if name.startswith('com/ai/justsoso/support/media/') and name.endswith('.class'):
                    subset.writestr(name,original.read(name))
            assert subset.namelist(), 'host media classes required'
        dependencies.append(writer)
    android = args.sdk/'platforms/android-35/android.jar'
    build_tools = args.sdk/'build-tools/35.0.0'
    classes=output/'classes';classes.mkdir()
    run(['javac','-encoding','UTF-8','--release','17','-cp',os.pathsep.join(map(str,[android,output/'sdk.jar',*dependencies])),
        '-d',classes,ROOT/'android/src/test/device/ClipExportShell.java',ROOT/'android/src/test/device/ClipExportActivity.java'])
    run([build_tools/'d8.bat','--min-api','26','--lib',android,'--output',output/'clip.jar',
        output/'sdk.jar',*dependencies,*sorted(classes.rglob('*.class'))])
    run(['ffmpeg','-v','error','-f','lavfi','-i','testsrc2=size=320x240:rate=30:duration=8',
        '-f','lavfi','-i','sine=frequency=440:sample_rate=48000:duration=8',
        '-f','lavfi','-i',r'aevalsrc=sin(2*PI*880*t)*(if(lt(mod(t\,1)\,0.1)\,0.6\,0.06)):s=48000:d=8',
        '-map','0:v','-map','1:a','-map','2:a','-vf',"select='not(eq(mod(n,5),1))'",'-fps_mode','vfr',
        '-c:v','libx264','-g','60','-bf','2','-crf','16','-pix_fmt','yuv420p',
        '-c:a','aac','-b:a','128k','-metadata:s:a:0','language=eng','-metadata:s:a:1','language=zho',output/'source.mp4'])
    run(['ffmpeg','-v','error','-i',output/'source.mp4','-map','0:v:0','-c','copy',output/'silent.mp4'])
    run(['ffmpeg','-v','error','-display_rotation','90','-i',output/'source.mp4','-map','0','-c','copy',output/'rotated.mp4'])
    rotated=next(s for s in probe(output/'rotated.mp4')['streams'] if s['codec_type']=='video')
    assert any(abs(s.get('rotation',0))==90 for s in rotated.get('side_data_list',[])), 'fixture must contain a real display matrix'
    remote='/data/local/tmp/clip-export-'+uuid.uuid4().hex[:10]
    run(adb+['shell','mkdir','-p',remote])
    for name in ['clip.jar','libc++_shared.so','libgstreamer_android.so','libplayback_native.so','source.mp4','silent.mp4','rotated.mp4']:
        run(adb+['push',output/name,remote+'/'+name])
    run(adb+['shell','input','keyevent','KEYCODE_WAKEUP'])
    command=adb+['shell','env','LD_LIBRARY_PATH='+remote,'CLASSPATH='+remote+'/clip.jar',
        'app_process','/system/bin','com.ai.playback.exporttest.ClipExportShell',remote]
    (output/'inputs.json').write_text(json.dumps({'device':args.device,'remote':remote,'command':command,
        'artifact_sha256':hashlib.sha256(args.artifact.read_bytes()).hexdigest()},indent=2),encoding='utf-8')
    if args.app_demo:
        package='com.ai.playback.ratetest'
        manifest=output/'AndroidManifest.xml'
        manifest.write_text('''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.ai.playback.ratetest">
          <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
          <application android:debuggable="true" android:extractNativeLibs="true" android:label="Playback Clip Test"
            android:icon="@android:drawable/ic_menu_save">
            <activity android:name="com.ai.playback.exporttest.ClipExportActivity" android:exported="true" android:screenOrientation="portrait">
              <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
            </activity></application></manifest>''',encoding='utf-8')
        unsigned,signed=output/'clip-unsigned.apk',output/'clip-test.apk'
        run([build_tools/'aapt2.exe','link','-I',android,'--manifest',manifest,'-o',unsigned])
        with zipfile.ZipFile(unsigned,'a') as apk,zipfile.ZipFile(output/'clip.jar') as dex:
            apk.writestr('classes.dex',dex.read('classes.dex'))
            for name in ['source.mp4','silent.mp4','rotated.mp4']:apk.write(output/name,'assets/'+name)
            for name in ['libc++_shared.so','libgstreamer_android.so','libplayback_native.so']:apk.write(output/name,'lib/arm64-v8a/'+name)
        run([build_tools/'apksigner.bat','sign','--ks',Path.home()/'.android/debug.keystore','--ks-pass','pass:android','--out',signed,unsigned])
        run(adb+['install','--no-incremental','-r',signed])
        run(adb+['shell','am','force-stop',package])
        run(adb+['shell','run-as',package,'rm','-f','files/clip.status'])
        run(adb+['shell','am','start','-W','-n',package+'/com.ai.playback.exporttest.ClipExportActivity'])
        deadline=time.monotonic()+180;status=b''
        try:
            while time.monotonic()<deadline:
                status=subprocess.run(adb+['exec-out','run-as',package,'cat','files/clip.status'],
                    stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=10).stdout.strip()
                if status in [b'PASS',b'FAIL']:break
                time.sleep(.3)
            log=run(adb+['exec-out','run-as',package,'cat','files/clip.log'])
        finally:run(adb+['shell','am','force-stop',package])
        failed=status!=b'PASS'
    else:
        result=subprocess.run(command,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=180)
        log=result.stdout.decode('utf-8',errors='replace');failed=result.returncode!=0
    (output/'device.log').write_text(log,encoding='utf-8')
    if failed or 'PASS: production precise clip export' not in log:
        print('\n'.join(log.splitlines()[-65:]),flush=True)
        raise RuntimeError('Real SDK clip export failed; evidence retained: '+str(output))
    print('\n'.join(line for line in log.splitlines() if line.startswith(('PASS:','EXPORT '))),flush=True)
    checks=list(OUTPUTS+GRAYSCALE_OUTPUTS)
    if args.app_demo:
        assert 'PASS: actual app ClipMp4Writer' in log and 'PASS: actual app clip save cancellation/failure' in log
        checks.append(('published.mp4','source.mp4',1))
        checks.append(('gray-published.mp4','source.mp4',1))
    for name,source,audio in checks:
        if args.app_demo:
            (output/name).write_bytes(run(adb+['exec-out','run-as',package,'cat','files/'+name],binary=True))
        else:run(adb+['pull',remote+'/'+name,output/name])
    analyze(output,args,remote)


if __name__=='__main__':
    main()
