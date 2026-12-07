"""Check the isolated time mapper against packet indexes from a real local MP4.

Uses ffprobe and NDK, then runs a private command-line probe on the device.
This is not a production demuxer, player, UI, or performance test.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=60):
    result = subprocess.run([str(x) for x in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    output = result.stdout.decode('utf-8', errors='replace')
    if result.returncode:
        raise RuntimeError(f'exit={result.returncode} output={output[-5000:]}')
    return output


def sha256(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for part in iter(lambda: stream.read(1024 * 1024), b''): h.update(part)
    return h.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--fixture', type=Path, required=True)
    args = parser.parse_args()
    out = ROOT / 'build/verification/session-timeline' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    result = {'device': args.device, 'fixture_sha256': sha256(args.fixture),
              'scope': 'isolated mapper using ffprobe packet index, not production playback or UI'}
    print('verification_directory=' + str(out), flush=True)
    try:
        raw = run(['ffprobe', '-v', 'error', '-show_entries',
                   'stream=index,codec_type,time_base:packet=stream_index,pts,duration,pos,size,flags',
                   '-show_streams', '-show_packets', '-of', 'json', args.fixture], 120)
        info = json.loads(raw)
        streams = {x['index']: x for x in info['streams'] if x['codec_type'] in ('video', 'audio')}
        assert sum(x['codec_type'] == 'video' for x in streams.values()) == 1
        assert sum(x['codec_type'] == 'audio' for x in streams.values()) == 1
        fixture = out / 'samples.tsv'
        counts = {'video': 0, 'audio': 0, 'negative_preroll': 0}
        with fixture.open('w', encoding='ascii', newline='\n') as target:
            for packet in info['packets']:
                stream = streams.get(packet['stream_index'])
                if stream is None: continue
                num, den = map(int, stream['time_base'].split('/'))
                pts, duration = int(packet['pts']), int(packet['duration'])
                start, end = pts * num * 1_000_000_000 // den, (pts + duration) * num * 1_000_000_000 // den
                if start < 0 and stream['codec_type'] == 'video':
                    raise ValueError('negative video PTS requires edit-list handling')
                if start < 0:
                    counts['negative_preroll'] += 1
                kind = stream['codec_type']; counts[kind] += 1
                target.write(f'{"V" if kind == "video" else "A"} {int(packet["pos"])} {int(packet["size"])} '
                             f'{start} {end} {int("K" in packet["flags"])}\n')
        result.update(sample_counts=counts, index_sha256=sha256(fixture))
        compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
        executable = out / 'timeline-fixture-test'
        sources = [ROOT / 'android/src/main/cpp/session_timeline_map.cpp',
                   ROOT / 'android/src/test/cpp/session_timeline_fixture_test.cpp']
        result['source_sha256'] = {str(path.relative_to(ROOT)): sha256(path) for path in sources}
        run([compiler, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             *sources, '-o', executable], 90)
        remote = '/data/local/tmp/playback-timeline-' + out.name
        adb = ['adb', '-s', args.device]
        run(adb + ['shell', 'mkdir', '-p', remote])
        for path in (executable, fixture):
            run(adb + ['push', path, remote + '/' + path.name], 60)
            assert run(adb + ['shell', 'sha256sum', remote + '/' + path.name]).split()[0] == sha256(path)
        run(adb + ['shell', 'chmod', '700', remote + '/' + executable.name])
        output = run(adb + ['shell', 'timeout', '30', remote + '/' + executable.name,
                            remote + '/' + fixture.name, args.fixture.stat().st_size], 40)
        (out / 'timeline.log').write_text(output, encoding='utf-8')
        assert 'PASS real MP4 timeline' in output
        result.update(result='PASS', output=output.strip())
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
