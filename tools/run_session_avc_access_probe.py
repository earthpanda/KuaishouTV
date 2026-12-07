"""Exercise AVC NAL classification with real open-GOP samples on Android.

This isolates byte parsing; it does not prove decoder output, source identity,
audio preroll, production SDK integration or public cached time ranges.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(args, timeout=60):
    proc = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=timeout)
    text = proc.stdout.decode('utf-8', errors='replace')
    if proc.returncode:
        raise RuntimeError(f'exit={proc.returncode}: {text[-4000:]}')
    return text


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    args = parser.parse_args()
    out = ROOT / 'build/verification/session-avc-access' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    result = {'device': args.device, 'scope': 'isolated NAL header parser; no player or decoder verification'}
    print('verification_directory=' + str(out), flush=True)
    try:
        fixture = out / 'open-gop.mp4'
        run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-f', 'lavfi',
             '-i', 'testsrc2=size=160x90:rate=20', '-t', '8', '-c:v', 'libx264',
             '-preset', 'ultrafast', '-x264-params', 'open-gop=1:keyint=40:min-keyint=40:scenecut=0',
             '-bf', '3', '-movflags', '+faststart', fixture], 90)
        raw = run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_packets', '-show_streams', '-show_data',
                   '-show_entries', 'stream=codec_name,nal_length_size,extradata:packet=pos,size,pts_time,flags',
                   '-of', 'json', fixture])
        info = json.loads(raw)
        if len(info['streams']) != 1 or info['streams'][0].get('codec_name') != 'h264' or \
                info['streams'][0].get('nal_length_size') != '4':
            raise RuntimeError('fixture requires H.264 with a four-byte NAL length')
        config = out / 'avcc.bin'
        hexlines = info['streams'][0].get('extradata', '').strip().splitlines()
        config.write_bytes(bytes.fromhex(''.join(
            line.split(':', 1)[1].strip().split('  ', 1)[0].replace(' ', '') for line in hexlines)))
        packets = [packet for packet in info['packets'] if 'K' in packet.get('flags', '')]
        if len(packets) < 2:
            raise RuntimeError('fixture does not contain two container sync samples')
        samples = []
        with fixture.open('rb') as stream:
            for index, packet in enumerate(packets[:2]):
                stream.seek(int(packet['pos']))
                data = stream.read(int(packet['size']))
                if len(data) != int(packet['size']):
                    raise RuntimeError('incomplete fixture sample')
                sample = out / ('idr.bin' if index == 0 else 'open-sync.bin')
                sample.write_bytes(data)
                samples.append(sample)
        compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
        executable = out / 'avc-access-test'
        sources = [ROOT / 'android/src/main/cpp/session_avc_access_unit.cpp',
                   ROOT / 'android/src/main/cpp/session_avc_access_unit.h',
                   ROOT / 'android/src/test/cpp/session_avc_access_unit_test.cpp',
                   ROOT / 'android/src/main/cpp/session_cached_avc_scanner.cpp',
                   ROOT / 'android/src/main/cpp/session_cached_avc_scanner.h',
                   ROOT / 'android/src/test/cpp/session_cached_avc_scanner_test.cpp',
                   ROOT / 'android/src/main/cpp/session_cache_write_queue.h',
                   ROOT / 'android/src/test/cpp/session_cache_write_queue_test.cpp',
                   ROOT / 'android/src/main/cpp/session_aac_config.cpp',
                   ROOT / 'android/src/main/cpp/session_aac_config.h',
                   ROOT / 'android/src/test/cpp/session_aac_config_test.cpp']
        run([compiler, '-std=c++17', '-O2', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             sources[0], sources[2], '-o', executable], 90)
        scanner = out / 'cached-avc-scanner-test'
        run([compiler, '-std=c++17', '-O2', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             sources[0], sources[3], sources[5], '-o', scanner], 90)
        queue = out / 'cache-write-queue-test'
        run([compiler, '-std=c++17', '-O2', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             sources[7], '-o', queue], 90)
        aac_test = out / 'aac-config-test'
        run([compiler, '-std=c++17', '-O2', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             sources[8], sources[10], '-o', aac_test], 90)
        aac_configs = []
        for channels in (1, 2):
            aac_fixture = out / f'aac-{channels}.m4a'
            run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i',
                 'sine=frequency=440:sample_rate=48000', '-t', '1', '-ac', str(channels),
                 '-c:a', 'aac', '-profile:a', 'aac_low', aac_fixture], 60)
            aac_info = json.loads(run(['ffprobe', '-v', 'error', '-select_streams', 'a:0', '-show_streams',
                '-show_data', '-show_entries', 'stream=codec_name,profile,sample_rate,channels,extradata',
                '-of', 'json', aac_fixture]))['streams']
            if len(aac_info) != 1 or aac_info[0].get('codec_name') != 'aac' or \
                    aac_info[0].get('profile') != 'LC' or aac_info[0].get('sample_rate') != '48000' or \
                    aac_info[0].get('channels') != channels:
                raise RuntimeError('generated AAC stream does not match expected configuration')
            lines = aac_info[0].get('extradata', '').strip().splitlines()
            aac_config = out / f'aac-{channels}.asc'
            aac_config.write_bytes(bytes.fromhex(''.join(
                line.split(':', 1)[1].strip().split('  ', 1)[0].replace(' ', '') for line in lines)))
            aac_configs.append(aac_config)
        adb = ['adb', '-s', args.device]
        remote = '/data/local/tmp/playback-avc-access-' + out.name
        run(adb + ['shell', 'mkdir', '-p', remote])
        run(adb + ['shell', 'input', 'swipe', '1', '200', '1', '201', '50'])
        for item in [executable, scanner, queue, aac_test, *samples, config, *aac_configs]:
            run(adb + ['push', item, remote + '/' + item.name])
            if run(adb + ['shell', 'sha256sum', remote + '/' + item.name]).split()[0] != digest(item):
                raise RuntimeError('device artifact differs: ' + item.name)
        run(adb + ['shell', 'chmod', '700', remote + '/' + executable.name])
        run(adb + ['shell', 'chmod', '700', remote + '/' + scanner.name])
        run(adb + ['shell', 'chmod', '700', remote + '/' + queue.name])
        run(adb + ['shell', 'chmod', '700', remote + '/' + aac_test.name])
        output = run(adb + ['shell', 'timeout', '15', remote + '/' + executable.name,
                            remote + '/idr.bin', remote + '/open-sync.bin', remote + '/avcc.bin'], 25)
        (out / 'device.log').write_text(output, encoding='utf-8')
        if 'PASS AVC access unit' not in output:
            raise RuntimeError('device did not report parser success')
        scanner_output = run(adb + ['shell', 'timeout', '15', remote + '/' + scanner.name,
                                    remote + '/idr.bin', remote + '/open-sync.bin'], 25)
        (out / 'scanner.log').write_text(scanner_output, encoding='utf-8')
        if 'PASS cached AVC scanner' not in scanner_output:
            raise RuntimeError('device did not report cached scanner success')
        queue_output = run(adb + ['shell', 'timeout', '15', remote + '/' + queue.name], 25)
        (out / 'queue.log').write_text(queue_output, encoding='utf-8')
        if 'PASS cache write queue' not in queue_output:
            raise RuntimeError('device did not report bounded queue success')
        aac_output = run(adb + ['shell', 'timeout', '15', remote + '/' + aac_test.name,
                                remote + '/aac-1.asc', remote + '/aac-2.asc'], 25)
        (out / 'aac-config.log').write_text(aac_output, encoding='utf-8')
        if 'PASS AAC config' not in aac_output:
            raise RuntimeError('device did not report AAC config success')
        result.update(result='PASS', fixture_sha256=digest(fixture),
                      sync_pts=[packet['pts_time'] for packet in packets[:2]],
                      sample_sha256={item.name: digest(item) for item in [*samples, config, *aac_configs]},
                      executable_sha256=digest(executable), scanner_sha256=digest(scanner), queue_sha256=digest(queue),
                      source_sha256={str(item.relative_to(ROOT)): digest(item) for item in sources})
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
