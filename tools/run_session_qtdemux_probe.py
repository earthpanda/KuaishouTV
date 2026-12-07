"""Compare a test-only GStreamer MP4 index with an independent ffprobe index.

Runs in an isolated Android process; does not modify the app, settings or SDK.
"""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import subprocess
import threading
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=90, log=None, cwd=None):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout, cwd=cwd)
    output = result.stdout.decode('utf-8', errors='replace')
    if log is not None:
        log.write_text(output, encoding='utf-8')
    if result.returncode:
        raise RuntimeError(f'exit={result.returncode}: {output[-6000:]}')
    return output


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def tracks(path):
    result = {'V': [], 'A': []}
    with path.open(encoding='ascii') as source:
        for line in source:
            kind, *fields = line.split()
            result[kind].append(tuple(map(int, fields)))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--sdk', required=True, type=Path)
    parser.add_argument('--fixture', required=True, type=Path)
    parser.add_argument('--reference', required=True, type=Path)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--http', action='store_true', help='use controlled HTTP and the bounded test downloadbuffer')
    parser.add_argument('--phases', action='store_true', help='also seek A-B-A and inspect real cache snapshots')
    parser.add_argument('--guarded', action='store_true', help='enforce source identity in the actual test cache')
    parser.add_argument('--production-index', action='store_true', help='use the supplied AAR demuxer and index entry')
    parser.add_argument('--avc-observe', action='store_true', help='check actual demuxed AVC configuration and IDR against index')
    parser.add_argument('--text-index-probe', action='store_true', help='compare two timed-text samples at 220 seconds with ffprobe')
    parser.add_argument('--text-index-position-ms', type=int, default=220000, help='media time to independently compare')
    parser.add_argument('--text-index-expected-count', type=int, default=2, help='number of subtitle tracks with a sample at the target')
    parser.add_argument('--text-range-probe', action='store_true', help='also retrieve one exact subtitle sample over separate HTTP')
    parser.add_argument('--text-range-fault', choices=('ignore-range', 'changed-etag', 'ignored-changed-etag', 'weak-etag', 'length-conflict', 'stall', 'replace'), help='reject, cancel or replace an isolated text response')
    parser.add_argument('--text-range-playback', action='store_true', help='also check main video advances through an independent subtitle read')
    parser.add_argument('--artifact-text-components', action='store_true', help='link text index and fetcher from the supplied debug AAR')
    parser.add_argument('--text-worker-probe', action='store_true', help='test the AAR text worker with real HTTP responses')
    parser.add_argument('--text-capture-probe', action='store_true', help='capture a source-owned subtitle index from real demux callbacks')
    parser.add_argument('--text-capture-timing', action='store_true', help='measure diagnostic capture on the streaming callback')
    parser.add_argument('--text-lookup-timing', action='store_true', help='measure scanning only the requested text sample without building an index')
    parser.add_argument('--text-buffer-timing', action='store_true', help='measure copying text metadata separately from building the index')
    parser.add_argument('--text-cursor-probe', action='store_true', help='compare a 256-sample incremental cursor against the full index')
    parser.add_argument('--text-chunked-capture', action='store_true', help='capture at most 256 subtitle samples per demux callback')
    parser.add_argument('--text-chunk-budget', type=int, default=256, help='test-only sample budget per streaming callback')
    parser.add_argument('--text-require-frame-progress', action='store_true', help='require actual sink frames while chunked capture is pending')
    parser.add_argument('--text-chunked-stop', action='store_true', help='stop while an incremental capture is still pending')
    parser.add_argument('--trace-text-index-rejection', action='store_true', help='trace rejection in the isolated demuxer (not the supplied AAR)')
    args = parser.parse_args()
    if args.text_worker_probe and not (args.http and args.production_index and args.artifact_text_components):
        parser.error('--text-worker-probe requires --http --production-index --artifact-text-components')
    if args.text_worker_probe:
        args.text_range_probe = True
    if not 1 <= args.text_chunk_budget <= 256 or (args.text_chunk_budget != 256 and not args.text_chunked_capture):
        parser.error('--text-chunk-budget requires chunked capture and must be between 1 and 256')
    if args.text_require_frame_progress and not args.text_chunked_capture:
        parser.error('--text-require-frame-progress requires chunked capture')
    if args.text_chunked_stop and (not args.text_chunked_capture or args.text_chunk_budget != 1 or args.http):
        parser.error('--text-chunked-stop requires local chunked capture with budget 1')
    if args.text_chunked_capture:
        if not args.production_index:
            parser.error('--text-chunked-capture requires --production-index')
        args.text_capture_probe = True
        args.text_capture_timing = True
    if args.text_cursor_probe:
        if args.production_index:
            parser.error('--text-cursor-probe uses the isolated demuxer')
        args.text_index_probe = True
    if args.text_capture_timing and not args.text_capture_probe:
        parser.error('--text-capture-timing requires --text-capture-probe')
    if args.text_lookup_timing and not args.text_capture_probe:
        parser.error('--text-lookup-timing requires --text-capture-probe')
    if args.text_buffer_timing and not args.text_capture_probe:
        parser.error('--text-buffer-timing requires --text-capture-probe')
    if not 0 <= args.text_index_position_ms <= 9223372036854 or not 0 <= args.text_index_expected_count <= 64:
        parser.error('text target/count out of bounds')
    if args.text_range_playback:
        if args.text_range_fault:
            parser.error('--text-range-playback requires a successful text response')
        args.text_range_probe = True
    if args.text_range_fault:
        args.text_range_probe = True
    if args.text_capture_probe:
        if not args.production_index:
            parser.error('--text-capture-probe requires --production-index')
        args.text_index_probe = True
    if args.text_range_probe:
        if not args.http:
            parser.error('--text-range-probe requires --http')
        args.text_index_probe = True
    if args.artifact_text_components and not (args.production_index and args.text_range_probe):
        parser.error('--artifact-text-components requires --production-index and --text-range-probe')
    if args.phases and not args.http:
        parser.error('--phases requires --http')
    if args.guarded and not args.phases:
        parser.error('--guarded requires --phases')
    out = ROOT / 'build/verification/session-qtdemux' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    result = {'device': args.device, 'fixture_sha256': digest(args.fixture),
              'reference_sha256': digest(args.reference), 'aar_sha256': digest(args.artifact),
              'scope': 'isolated local MP4 demux index; not production playback or UI'}
    server = None
    thread = None
    port = None
    adb = ['adb', '-s', args.device]
    requests = []
    request_lock = threading.Lock()
    try:
        upstream = ROOT / '.upstream/android/arm64'
        ndk = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin'
        cc, cxx = ndk / 'aarch64-linux-android26-clang.cmd', ndk / 'aarch64-linux-android26-clang++.cmd'
        android = args.sdk / 'platforms/android-35/android.jar'
        includes = [ROOT / 'third_party/gstreamer/subprojects/gstreamer',
                    ROOT / 'third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4', upstream / 'include',
                    upstream / 'include/gstreamer-1.0', upstream / 'include/glib-2.0',
                    upstream / 'lib/glib-2.0/include', upstream / 'lib/gstreamer-1.0/include']
        flags = [item for path in includes for item in ('-I', path)]
        sources = [ROOT / 'android/src/test/cpp/session_qtdemux_probe.c',
                   ROOT / 'android/src/test/cpp/session_qtdemux_probe.h',
                   ROOT / 'android/src/test/cpp/session_qtdemux_probe_test.cpp',
                   ROOT / 'android/src/test/device/SessionQTDemuxProbe.java',
                   ROOT / 'third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4/qtdemux.c']
        cache_sources = [ROOT / 'android/src/test/cpp/session_downloadbuffer_probe.c',
                         ROOT / 'android/src/test/cpp/session_sparse_file_probe.cpp',
                         ROOT / 'android/src/main/cpp/session_byte_cache.cpp',
                         ROOT / 'third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstdownloadbuffer.c',
                         ROOT / 'android/src/main/cpp/session_timeline_map.cpp',
                         ROOT / 'android/src/main/cpp/session_sparse_cache.cpp',
                         ROOT / 'android/src/main/cpp/session_cache_budget.cpp',
                         ROOT / 'android/src/main/cpp/session_cache_coordinator.cpp',
                         ROOT / 'android/src/main/cpp/session_origin_guard.cpp',
                         ROOT / 'android/src/main/cpp/session_http_response.cpp',
                         ROOT / 'android/src/main/cpp/session_gst_sparse_proxy.c',
                         ROOT / 'android/src/main/cpp/session_gst_sparse_proxy.h',
                         ROOT / 'android/src/main/cpp/session_avc_access_unit.cpp',
                         ROOT / 'android/src/main/cpp/session_avc_access_unit.h',
                         ROOT / 'android/src/main/cpp/session_text_range_fetch.cpp',
                         ROOT / 'android/src/main/cpp/session_text_range_fetch.h',
                         ROOT / 'android/src/main/cpp/session_text_index.cpp',
                         ROOT / 'android/src/main/cpp/session_text_index.h',
                         ROOT / 'android/src/main/cpp/session_text_index_capture.cpp',
                         ROOT / 'android/src/main/cpp/session_text_index_capture.h',
                         ROOT / 'android/src/main/cpp/session_cache_progress.cpp',
                         ROOT / 'android/src/main/cpp/session_cache_progress.h']
        result['source_sha256'] = {str(p.relative_to(ROOT)): digest(p) for p in sources}
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in cache_sources})
        for path in (ROOT / 'android/src/main/cpp/session_qtdemux_index.h',
                     ROOT / 'android/src/main/cpp/session_qtdemux_index_impl.h',
                     ROOT / 'android/src/main/cpp/session_wide_time.h',
                     ROOT / 'android/src/main/cpp/session_qtdemux_text_index.h',
                     ROOT / 'android/src/main/cpp/session_qtdemux_text_index_impl.h',
                     ROOT / 'android/src/main/cpp/session_qtdemux_text_cursor_impl.h',
                     ROOT / 'android/src/main/cpp/session_cache_invalidation.h'):
            result['source_sha256'][str(path.relative_to(ROOT))] = digest(path)
        artifact_libs = ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so') if args.artifact_text_components else ('libc++_shared.so', 'libgstreamer_android.so')
        with zipfile.ZipFile(args.artifact) as aar:
            for name in artifact_libs:
                (out / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
        result['gstreamer_sha256'] = digest(out / 'libgstreamer_android.so')
        if args.artifact_text_components: result['playback_native_sha256'] = digest(out / 'libplayback_native.so')
        run([cc, '-std=c11', '-fPIC', *(['-DPLAYBACK_TEXT_INDEX_TRACE=1'] if args.trace_text_index_rejection else []), *flags, '-c', sources[0], '-o', out / 'qtdemux.o'])
        run([cc, '-std=c11', '-fPIC', *flags, '-c', cache_sources[0], '-o', out / 'downloadbuffer.o'])
        run([ndk / 'llvm-ar.exe', 'x', upstream / 'lib/gstreamer-1.0/libgstcoreelements.a', 'gstsparsefile.c.o'], cwd=out)
        libs = [upstream / 'lib/gstreamer-1.0/libgstisomp4.a', upstream / 'lib/libgstpbutils-1.0.a',
                upstream / 'lib/libgstriff-1.0.a', upstream / 'lib/libgsttag-1.0.a']
        run([cxx, '-std=c++17', '-shared', '-fPIC', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1',
             *(['-DPLAYBACK_TEST_FETCH_WORKER=1'] if args.text_worker_probe else []),
             '-Wl,--no-undefined', *flags, sources[2], cache_sources[1], cache_sources[2], cache_sources[4], cache_sources[5], cache_sources[6], cache_sources[7], cache_sources[8], cache_sources[9], cache_sources[12], cache_sources[20],
             *([] if args.artifact_text_components else [cache_sources[14], cache_sources[16], cache_sources[18]]),
             out / 'qtdemux.o', out / 'downloadbuffer.o', out / 'gstsparsefile.c.o', *libs,
             '-L', out, *(['-lplayback_native'] if args.artifact_text_components else []), '-lgstreamer_android', '-lz', '-llog', '-ldl', '-o', out / 'libsession_qtdemux_probe.so'])
        classes = out / 'classes'
        classes.mkdir()
        java = [sources[3], *sorted((ROOT / '.upstream/java').rglob('*.java'))]
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android, '-d', classes, *java])
        run([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', android, '--output', out / 'probe.jar',
             *sorted(classes.rglob('*.class'))])
        remote = '/data/local/tmp/playback-qtdemux-' + out.name
        result['remote'] = remote
        run(adb + ['shell', 'mkdir', '-p', remote])
        device_inputs = [out / 'libc++_shared.so', out / 'libgstreamer_android.so',
                         out / 'libsession_qtdemux_probe.so', out / 'probe.jar']
        if args.artifact_text_components: device_inputs.append(out / 'libplayback_native.so')
        if not args.http:
            device_inputs.append(args.fixture)
        for path in device_inputs:
            target = remote + '/' + path.name
            run(adb + ['push', path, target])
            if run(adb + ['shell', 'sha256sum', target]).split()[0] != digest(path):
                raise RuntimeError('device artifact mismatch: ' + path.name)
        input_path = remote + '/' + args.fixture.name
        if args.http:
            result['scope'] = 'isolated HTTP MP4 and test cache/demux; not production playback or UI'

            class Handler(BaseHTTPRequestHandler):
                protocol_version = 'HTTP/1.1'
                def log_message(self, *_): pass
                def do_GET(self):
                    match = re.fullmatch(r'bytes=(\d+)-(\d*)', self.headers.get('Range', ''))
                    size = args.fixture.stat().st_size
                    start = int(match[1]) if match else 0
                    end = min(int(match[2]) if match and match[2] else size - 1, size - 1)
                    row = {'start': start, 'end': end, 'sent': 0, 'range': bool(match),
                           'text_probe': bool(match and match[2])}
                    with request_lock:
                        row['text_ordinal'] = 1 + sum(bool(item.get('text_probe')) for item in requests) if row['text_probe'] else 0
                        requests.append(row)
                    if start > end:
                        self.send_response(416); self.send_header('Content-Length', '0'); self.end_headers(); return
                    ignored = row['text_probe'] and args.text_range_fault in ('ignore-range', 'ignored-changed-etag')
                    body_start, body_end = (0, size - 1) if ignored else (start, end)
                    row['status'] = 200 if ignored or not match else 206
                    self.send_response(row['status'])
                    self.send_header('Content-Length', str(body_end - body_start + 1))
                    self.send_header('Accept-Ranges', 'bytes')
                    self.send_header('ETag', '"fixture-v2"' if row['text_probe'] and args.text_range_fault in ('changed-etag', 'ignored-changed-etag') else
                                     'W/"fixture-v1"' if row['text_probe'] and args.text_range_fault == 'weak-etag' else '"fixture-v1"')
                    total = size + 1 if row['text_probe'] and args.text_range_fault == 'length-conflict' else size
                    if match and not ignored: self.send_header('Content-Range', f'bytes {start}-{end}/{total}')
                    self.send_header('Connection', 'close'); self.end_headers()
                    try:
                        with args.fixture.open('rb') as file:
                            file.seek(body_start)
                            if row['text_probe'] and (args.text_range_fault == 'stall' or
                                    args.text_range_fault == 'replace' and row['text_ordinal'] == 1):
                                time.sleep(3)
                            while row['sent'] < body_end - body_start + 1:
                                chunk = file.read(min(8192, body_end - body_start + 1 - row['sent']))
                                if not chunk: break
                                self.wfile.write(chunk); self.wfile.flush(); row['sent'] += len(chunk)
                                if args.phases: time.sleep(len(chunk) / (256 * 1024))
                    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                        row['cancelled'] = True
                    finally:
                        self.close_connection = True

            server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
            server.daemon_threads = True
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            port = server.server_port
            run(adb + ['reverse', f'tcp:{port}', f'tcp:{port}'])
            input_path = f'http://127.0.0.1:{port}/sample.mp4'
        environment = ['LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/probe.jar']
        if args.phases: environment.append('PLAYBACK_TEST_PHASES=1')
        if args.guarded: environment.append('PLAYBACK_TEST_GUARDED=1')
        if args.production_index: environment.append('PLAYBACK_TEST_PRODUCTION_INDEX=1')
        if args.avc_observe: environment.append('PLAYBACK_TEST_AVC_OBSERVE=1')
        if args.text_index_probe:
            environment.extend(['PLAYBACK_TEST_TEXT_INDEX=1', 'PLAYBACK_TEST_TEXT_POSITION_MS=' + str(args.text_index_position_ms),
                                'PLAYBACK_TEST_TEXT_EXPECTED_COUNT=' + str(args.text_index_expected_count)])
        if args.text_range_probe:
            environment.extend(['PLAYBACK_TEST_TEXT_RANGE=1', 'PLAYBACK_TEST_TEXT_TOTAL=' + str(args.fixture.stat().st_size)])
        if args.text_range_fault: environment.append('PLAYBACK_TEST_TEXT_RANGE_FAULT=' + args.text_range_fault)
        if args.text_worker_probe: environment.append('PLAYBACK_TEST_TEXT_WORKER=1')
        if args.text_range_playback: environment.append('PLAYBACK_TEST_TEXT_RANGE_PLAYBACK=1')
        if args.text_capture_probe: environment.append('PLAYBACK_TEST_TEXT_CAPTURE=1')
        if args.text_capture_timing: environment.append('PLAYBACK_TEST_TEXT_CAPTURE_TIMING=1')
        if args.trace_text_index_rejection: environment.append('PLAYBACK_TEST_TEXT_INDEX_REJECTION=1')
        if args.text_lookup_timing: environment.append('PLAYBACK_TEST_TEXT_LOOKUP_TIMING=1')
        if args.text_buffer_timing: environment.append('PLAYBACK_TEST_TEXT_BUFFER_TIMING=1')
        if args.text_cursor_probe: environment.append('PLAYBACK_TEST_TEXT_CURSOR=1')
        if args.text_chunked_capture: environment.append('PLAYBACK_TEST_TEXT_CHUNK_CAPTURE=1')
        if args.text_chunked_capture: environment.append('PLAYBACK_TEST_TEXT_CHUNK_BUDGET=' + str(args.text_chunk_budget))
        if args.text_chunked_stop: environment.append('PLAYBACK_TEST_TEXT_CHUNK_STOP=1')
        output = run(adb + ['shell', 'env', *environment,
                            'timeout', '90' if args.phases else '30', 'app_process', '/system/bin',
                            'com.ai.playback.internal.SessionQTDemuxProbe', remote,
                            input_path, remote + '/samples.tsv'], 100 if args.phases else 40, out / 'probe.log')
        if args.text_chunked_stop:
            if 'PASS stopped pending text capture' not in output:
                raise AssertionError('pending text capture did not stop and release')
            result.update(result='PASS', output=output.strip())
            return
        if 'PASS qtdemux index' not in output:
            raise AssertionError('probe did not report PASS')
        if args.phases and 'PASS cache snapshot A-B-A' not in output:
            raise AssertionError('cache snapshot phases did not report PASS')
        if args.avc_observe and 'PASS AVC encoded buffer matches container index' not in output:
            raise AssertionError('AVC observation did not report PASS')
        if args.text_index_probe:
            if args.text_cursor_probe and 'PASS incremental text cursor matches full index' not in output:
                raise AssertionError('incremental text cursor differs from full index')
            if args.text_capture_probe and 'PASS captured source-owned text index' not in output:
                raise AssertionError('source-owned subtitle index was not captured')
            if args.text_chunked_capture and not re.search(r'TEXT_CHUNK_CAPTURE chunks=\d+ samples=\d+ max_us=\d+', output):
                raise AssertionError('incremental source capture timing not reported')
            if args.text_require_frame_progress:
                frames = re.search(r'TEXT_CHUNK_VIDEO_FRAMES start=(\d+) completed=(\d+)', output)
                if not frames or int(frames.group(2)) - int(frames.group(1)) < 2:
                    raise AssertionError('fewer than two video frames advanced while subtitle capture was pending')
            if args.text_capture_timing and not args.text_chunked_capture and not re.search(r'TEXT_CAPTURE_TIMING attempt=\d+ samples=\d+ success=1 elapsed_us=\d+', output):
                raise AssertionError('successful capture timing not reported')
            if args.text_lookup_timing and len(re.findall(r'TEXT_LOOKUP_TIMING track=\d+ elapsed_us=\d+', output)) != args.text_index_expected_count:
                raise AssertionError('single-sample lookup timings not reported for all expected tracks')
            if args.text_buffer_timing and not re.search(r'TEXT_BUFFER_TIMING samples=\d+ buffer_us=\d+ build_us=\d+', output):
                raise AssertionError('buffered metadata timing not reported')
            if args.text_range_playback and 'PASS main video seek and independent subtitle request' not in output:
                raise AssertionError('main video did not advance through the independent subtitle read')
            if f'PASS text sample lookup count={args.text_index_expected_count}' not in output:
                raise AssertionError('text sample lookup did not report PASS')
            rows = re.findall(r'TEXT_SAMPLE track=(\d+) stream=(\S+) offset=(\d+) size=(\d+) start_ns=(-?\d+) end_ns=(-?\d+)', output)
            reference = json.loads(run(['ffprobe', '-v', 'error', '-select_streams', 's', '-show_entries',
                                        'packet=stream_index,pts_time,duration_time,pos,size', '-of', 'json', args.fixture]))
            expected = []
            for packet in reference['packets']:
                start = round(float(packet['pts_time']) * 1_000_000_000)
                end = start + round(float(packet['duration_time']) * 1_000_000_000)
                if start <= args.text_index_position_ms * 1_000_000 < end:
                    expected.append((int(packet['pos']), int(packet['size']), start, end))
            actual = [(int(row[2]), int(row[3]), int(row[4]), int(row[5])) for row in rows]
            if len(set(row[1] for row in rows)) != args.text_index_expected_count or len(set(row[0] for row in rows)) != args.text_index_expected_count or sorted(actual) != sorted(expected):
                raise AssertionError(f'text index differs from ffprobe: actual={actual}, expected={expected}')
            result['text_samples'] = actual
            if args.text_range_probe:
                if args.text_range_fault:
                    marker = ('PASS detected inconsistent text response' if args.text_range_fault in ('changed-etag', 'ignored-changed-etag', 'length-conflict') else
                              'PASS replaced stalled text range' if args.text_range_fault == 'replace' else
                              'PASS cancelled stalled text range' if args.text_range_fault == 'stall' else
                              f'PASS rejected text range fault={args.text_range_fault}')
                    if marker not in output:
                        raise AssertionError('invalid text response was not rejected')
                    text_requests = [row for row in requests if row.get('text_probe')]
                    required = 2 if args.text_range_fault == 'replace' else 1
                    if len(text_requests) != required or not all(row['range'] for row in text_requests):
                        raise AssertionError(f'fault probe requests differ from expectation: {text_requests}')
                    if args.text_range_fault == 'replace':
                        match = re.search(r'TEXT_RANGE offset=(\d+) size=(\d+) hex=([0-9a-f]+)', output)
                        if not match or (int(match[1]), int(match[2])) != (expected[1][0], expected[1][1]):
                            raise AssertionError('replacement returned an unexpected sample')
                        with args.fixture.open('rb') as fixture:
                            fixture.seek(int(match[1]))
                            if bytes.fromhex(match[3]) != fixture.read(int(match[2])):
                                raise AssertionError('replacement returned different bytes')
                else:
                    match = re.search(r'TEXT_RANGE offset=(\d+) size=(\d+) hex=([0-9a-f]+)', output)
                    if not match or 'PASS isolated bounded text range' not in output:
                        raise AssertionError('bounded text request did not report PASS')
                    offset, size = int(match[1]), int(match[2])
                    if (offset, size) not in [(row[0], row[1]) for row in expected]:
                        raise AssertionError('retrieved text is not an expected indexed sample')
                    with args.fixture.open('rb') as fixture:
                        fixture.seek(offset)
                        if bytes.fromhex(match[3]) != fixture.read(size):
                            raise AssertionError('bounded text response differs from fixture bytes')
                    text_requests = [row for row in requests if row.get('text_probe')]
                    if len(text_requests) != 1 or not text_requests[0]['range'] or text_requests[0]['start'] != offset or text_requests[0]['end'] != offset + size - 1:
                        raise AssertionError(f'text source did not make exactly one bounded request: {text_requests}')
        run(adb + ['pull', remote + '/samples.tsv', out / 'samples.tsv'])
        actual, expected = tracks(out / 'samples.tsv'), tracks(args.reference)
        result['sample_counts'] = {kind: len(samples) for kind, samples in actual.items()}
        for kind in ('V', 'A'):
            if len(actual[kind]) != len(expected[kind]):
                raise AssertionError(f'{kind} count mismatch: {len(actual[kind])} != {len(expected[kind])}')
            for index, (left, right) in enumerate(zip(actual[kind], expected[kind])):
                if left != right:
                    raise AssertionError(f'{kind} sample {index} mismatch: qtdemux={left}, ffprobe={right}')
        result.update(result='PASS', output=output.strip(), index_sha256=digest(out / 'samples.tsv'))
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        if port is not None:
            cleanup = subprocess.run(adb + ['reverse', '--remove', f'tcp:{port}'], stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, timeout=15)
            result['reverse_cleanup_exit_code'] = cleanup.returncode
        if server is not None:
            server.shutdown(); server.server_close()
        if thread is not None:
            thread.join(timeout=5)
        if requests:
            (out / 'requests.json').write_text(json.dumps(requests, indent=2), encoding='utf-8')
        (out / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
