"""Install an already-built independent Maven consumer and verify its public network UI.

Uses only a generated loopback HTTP source, with no Android trust or system-setting changes.
Run run_sdk_sample_test.py first; this reuses that exact consumer/publication snapshot.
"""
import argparse
from contextlib import ExitStack
import json
from pathlib import Path
import re
import subprocess
from threading import Lock
import time
import uuid

from local_playback_fixture import digest
from run_network_playback_test import media_server
from run_sdk_sample_test import PACKAGE, analyze_movie, command, keep_awake, run_instrumentation, verify_package, write_json

ROOT = Path(__file__).resolve().parents[1]


def cache_target_video_bytes(fixture):
    packets = command(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-read_intervals', '219%221',
                       '-show_entries', 'packet=pts_time,pos,size', '-of', 'json', fixture])
    target = [packet for packet in json.loads(packets.stdout)['packets']
              if 220 <= float(packet['pts_time']) <= 220.3]
    assert target, 'fixture has no video packets near 220 seconds'
    return min(int(packet['pos']) for packet in target), max(int(packet['pos']) + int(packet['size']) for packet in target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--consumer', type=Path, required=True, help='built sdk-distribution/<run>/consumer directory')
    parser.add_argument('--modes', nargs='+', choices=('local', 'network', 'session-cache', 'subtitle-notice'), default=['network'],
                        help='explicit scenarios in execution order; omit unaffected, already-verified modes')
    parser.add_argument('--cache-fixture', type=Path, help='long-supported.mp4 with two long subtitle tracks')
    parser.add_argument('--reuse-installed', action='store_true', help='reuse a device package only if its APK digest matches')
    parser.add_argument('--variants', nargs='+', choices=('debug', 'release'), default=['debug', 'release'])
    args = parser.parse_args()
    if len(set(args.modes)) != len(args.modes) or len(set(args.variants)) != len(args.variants):
        parser.error('duplicate mode/variant')
    if 'subtitle-notice' in args.modes and (args.modes != ['subtitle-notice'] or len(args.variants) != 1):
        parser.error('subtitle-notice needs its own server and exactly one variant')
    if any(mode in args.modes for mode in ('session-cache', 'subtitle-notice')) and (not args.cache_fixture or
            args.cache_fixture.name != 'long-supported.mp4' or not args.cache_fixture.is_file()):
        parser.error('cache/subtitle scenarios require --cache-fixture pointing at long-supported.mp4')
    consumer = args.consumer.resolve()
    snapshot = json.loads((consumer.parent/'result.json').read_text(encoding='utf-8'))
    assert snapshot['result'] in ('PASS', 'BUILD_AND_PACKAGING_PASS_DEVICE_NOT_RUN'), 'consumer build must pass first'
    if any(mode in args.modes for mode in ('session-cache', 'subtitle-notice')) and not snapshot.get('session_cache_probe'):
        parser.error('build the consumer with run_sdk_sample_test.py --session-cache-probe first')
    media = consumer/'app/build/generated/smokeAssets/fixture.mp4'
    assert digest(media) == snapshot['fixture_sha256'], 'generated network/local fixture changed'
    for name, expected in snapshot['sample_source_files'].items():
        assert digest(consumer/name) == expected, 'consumer source changed since build: '+name
    publications = list((consumer.parent/'repository/com/ai/media/playback-android').glob('*/*.aar'))
    assert len(publications) == 1, 'one exact SDK publication required'
    aar = publications[0]
    output = ROOT/'build/verification/network-sample'/(time.strftime('%Y%m%d-%H%M%S')+'-'+uuid.uuid4().hex[:8])
    output.mkdir(parents=True)
    print('verification_directory='+str(output), flush=True)
    report = dict(consumer=str(consumer), consumer_run=snapshot['run_id'],
                  fixture_sha256=digest(media), aar_sha256=digest(aar), modes=args.modes, variants={})
    adb = ['adb', '-s', args.device]
    events, cache_events = [], []
    try:
        with ExitStack() as stack:
            port = None
            if 'network' in args.modes:
                port = stack.enter_context(media_server(media, events, Lock()))
                command(adb+['reverse', f'tcp:{port}', f'tcp:{port}'], timeout=15)
                stack.callback(command, adb+['reverse', '--remove', f'tcp:{port}'], timeout=15)
            cache_url = None
            if any(mode in args.modes for mode in ('session-cache', 'subtitle-notice')):
                cache_fixture = args.cache_fixture.resolve()
                report['cache_fixture_sha256'] = digest(cache_fixture)
                if 'subtitle-notice' in args.modes:
                    captions = command(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-i', cache_fixture,
                                        '-map', '0:s:1', '-f', 'srt', '-']).stdout.decode('utf-8')
                    assert re.search(r'(?m)^00:03:45,000 --> 00:03:55,000\r?\nSecond next\r?$', captions), 'subtitle-notice fixture lacks the expected next cue'
                target_start, target_end = cache_target_video_bytes(cache_fixture)
                report['cache_target_video_bytes'] = [target_start, target_end]
                cache_port = stack.enter_context(media_server(cache_fixture, cache_events, Lock(),
                                                             cache_probe=True, unthrottled=True))
                command(adb+['reverse', f'tcp:{cache_port}', f'tcp:{cache_port}'], timeout=15)
                stack.callback(command, adb+['reverse', '--remove', f'tcp:{cache_port}'], timeout=15)
                cache_url = f'http://127.0.0.1:{cache_port}/scrub.mp4'
            wake_errors = stack.enter_context(keep_awake(adb))
            for variant in args.variants:
                evidence = output/variant; evidence.mkdir()
                apk = consumer/f'app/build/outputs/apk/{variant}/app-{variant}.apk'
                test_apk = consumer/f'app/build/outputs/apk/androidTest/{variant}/app-{variant}-androidTest.apk'
                row = verify_package(aar, apk)
                report['variants'][variant] = row
                row['test_apk_sha256'] = digest(test_apk)
                for package, local in ((PACKAGE, apk), (PACKAGE+'.test', test_apk)):
                    pulled = evidence/('installed-'+package+'.apk')
                    if args.reuse_installed:
                        query = command(adb+['shell', 'pm', 'path', package], timeout=15, expected_failure=True)
                        paths = query.stdout.decode().strip().splitlines()
                        if len(paths) == 1 and paths[0].startswith('package:'):
                            command(adb+['pull', paths[0][8:], pulled], timeout=40)
                            if digest(pulled) == digest(local):
                                continue
                    command(adb+['install', '--no-incremental', '-r', '-t', local], log=evidence/('install-'+local.name+'.log'), timeout=120)
                    remote = command(adb+['shell', 'pm', 'path', package], timeout=15).stdout.decode().strip().splitlines()
                    assert len(remote) == 1 and remote[0].startswith('package:'), remote
                    command(adb+['pull', remote[0][8:], pulled], timeout=40)
                    assert digest(pulled) == digest(local), 'installed package differs from Maven consumer'
                for mode in args.modes:
                    run_output = evidence/mode; run_output.mkdir()
                    device_run = variant+'-'+mode+'-'+output.name
                    with (run_output/'device.log').open('wb') as trace:
                        reader = subprocess.Popen(adb+['logcat', '-v', 'threadtime', '-T', '1',
                            'PlaybackSample:I', 'PlaybackSampleTest:I', 'GLib+GStreamer:W', '*:S'], stdout=trace, stderr=subprocess.STDOUT)
                        try:
                            execution = run_instrumentation(adb, device_run, run_output/'instrumentation.log',
                                network_base=f'http://127.0.0.1:{port}' if mode == 'network' else None,
                                cache_media_url=cache_url if mode == 'session-cache' else None,
                                subtitle_notice_url=cache_url if mode == 'subtitle-notice' else None)
                        finally:
                            reader.terminate()
                            try: reader.wait(timeout=5)
                            except subprocess.TimeoutExpired: reader.kill(); reader.wait(timeout=5)
                            command(adb+['shell', 'am', 'force-stop', PACKAGE], timeout=20)
                    command(adb+['pull', f'/sdcard/Android/data/{PACKAGE}/files/verification/{device_run}',
                        run_output/'device-output'], timeout=60)
                    device = json.loads((run_output/'device-output/result.json').read_text(encoding='utf-8'))
                    trace_path = run_output/'device.log'
                    test_pid = re.compile(r'^\d\d-\d\d\s+\S+\s+'+str(device['pid'])+r'\s+')
                    lines = [line for line in trace_path.read_text(encoding='utf-8', errors='replace').splitlines()
                             if test_pid.match(line)]
                    trace_path.write_text('\n'.join(lines)+'\n', encoding='utf-8')
                    device['gstreamer_assertions'] = [line for line in lines if 'GLib+GStreamer' in line and 'assertion' in line]
                    row[mode] = device
                    assert execution.returncode == 0 and b'sample_result=PASS' in execution.stdout and device['result'] == 'PASS', device
                    assert not device['gstreamer_assertions'], device['gstreamer_assertions']
                    if mode == 'local':
                        analyzed = analyze_movie(run_output/'device-output/recording.mp4', device)
                        write_json(run_output/'recording-analysis.json', analyzed)
                        row['recording_analysis'] = analyzed
                    print(variant+': public '+mode+' playback PASS', flush=True)
            assert not wake_errors, wake_errors
            if 'network' in args.modes:
                assert sum(row['path'] == '/missing.mp4' for row in events) == len(args.variants), '404 retried unexpectedly'
                assert any(row['status'] == 206 and row.get('start', 0) > 0 for row in events), 'no Range seek'
        blocked = [row for row in events if row['path'] == '/blocked.mp4']
        if 'network' in args.modes:
            assert len(blocked) == len(args.variants) and all(row.get('peer_cancelled') and row['closed'] for row in blocked), 'blocked reads not cancelled'
        if 'session-cache' in args.modes:
            assert sum(row['status'] == 200 and row.get('sent') == cache_fixture.stat().st_size
                       for row in cache_events) == len(args.variants), 'unexpected cache source reopen or incomplete response'
            starts = [i for i, row in enumerate(cache_events) if row['path'] == '/control/mark-return']
            ends = [i for i, row in enumerate(cache_events) if row['path'] == '/control/mark-reopen']
            assert len(starts) == len(ends) == len(args.variants), 'cache revisit markers missing'
            for start, end in zip(starts, ends):
                assert start < end, 'cache revisit markers out of order'
                assert not any(row['path'] == '/scrub.mp4' and row['status'] in (200, 206) and
                               row['start'] < target_end and row['end'] >= target_start
                               for row in cache_events[start + 1:end]), 'revisit re-requested video bytes for the target frame'
        if 'subtitle-notice' in args.modes:
            markers = [i for i, row in enumerate(cache_events) if row['path'] == '/control/text-weak']
            assert len(markers) == len(args.variants), 'weak subtitle source marker missing'
            for index, start in enumerate(markers):
                end = markers[index + 1] if index + 1 < len(markers) else len(cache_events)
                media_rows = [row for row in cache_events[start + 1:end] if row['path'] == '/scrub.mp4']
                assert any(row.get('test_weak_identity') and row.get('status') == 206 for row in media_rows), 'weak response missing'
                assert not any(re.fullmatch(r'bytes=\d+-\d+', row.get('range', '')) for row in media_rows), 'weak subtitle was independently fetched'
        report['result'] = 'PASS'
    except BaseException as error:
        report.update(result='FAIL', failure=repr(error))
        raise
    finally:
        write_json(output/'requests.json', events)
        if any(mode in args.modes for mode in ('session-cache', 'subtitle-notice')):
            write_json(output/'session-cache-requests.json', cache_events)
        write_json(output/'result.json', report)
        print(report['result']+': '+str(output/'result.json'), flush=True)


if __name__ == '__main__': main()
