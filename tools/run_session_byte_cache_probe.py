"""Test the session cache and a source-built GStreamer downloadbuffer in isolation.

This is an isolated feasibility probe, not a production-JNI or UI test.
It can exercise synthetic bytes or a real MP4 with playbin and fake sinks.
It does not install an app, start Gradle, or change device settings.
"""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import socket
import subprocess
import threading
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=60, log=None, cwd=None):
    proc = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=timeout, cwd=cwd)
    text = proc.stdout.decode('utf-8', errors='replace')
    if log is not None:
        log.write_text(text, encoding='utf-8')
    if proc.returncode:
        raise RuntimeError(f'command failed ({proc.returncode}): {text[-4000:]}')
    return text


def digest(path):
    hasher = hashlib.sha256()
    with path.open('rb') as source:
        for part in iter(lambda: source.read(1024 * 1024), b''):
            hasher.update(part)
    return hasher.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--http', action='store_true', help='use a controlled HTTP Range source for the downloadbuffer probe')
    parser.add_argument('--eof', action='store_true', help='check for refetch loops at EOF after eviction')
    parser.add_argument('--protect', action='store_true', help='check eviction protects the active read block')
    parser.add_argument('--changed-origin', action='store_true', help='test blocking a changed HTTP representation')
    parser.add_argument('--guarded', action='store_true', help='use the source identity guard in the actual test cache')
    parser.add_argument('--unbound', action='store_true', help='check the proxy delegates to the original sparse file')
    parser.add_argument('--baseline', action='store_true', help='use the original downloadbuffer in the unbound scenario')
    parser.add_argument('--bind-failure', action='store_true', help='check cache attachment failure cleanup')
    parser.add_argument('--production-bridge', action='store_true', help='bind the downloadbuffer from the supplied AAR')
    parser.add_argument('--real-http-hook', action='store_true', help='observe request identities from the AAR HTTP source')
    parser.add_argument('--sdk-http-pipeline', action='store_true', help='bind the SDK session to the HTTP source and test cache')
    parser.add_argument('--sdk-mp4', action='store_true', help='bind the SDK session in an isolated MP4 playbin')
    parser.add_argument('--fallback-probe', action='store_true', help='inject a changed HTTP validator and probe fallback')
    parser.add_argument('--fallback-initial', action='store_true', help='probe fallback for a source without a strong validator')
    parser.add_argument('--fallback-rate', action='store_true', help='check rate and audio controls during fallback')
    parser.add_argument('--fallback-latest', action='store_true', help='replace an in-flight fallback seek target')
    parser.add_argument('--inject-stale', action='store_true', help='inject an older request buffer into the actual cache element')
    parser.add_argument('--sdk-http-404', action='store_true', help='verify HTTP failure is not treated as cache fallback')
    parser.add_argument('--aar-cache', action='store_true', help='use downloadbuffer from the supplied AAR')
    parser.add_argument('--mp4', type=Path, help='run isolated playbin against this MP4 through HTTP')
    args = parser.parse_args()
    if args.guarded and (not (args.http or args.mp4) or args.changed_origin):
        parser.error('--guarded requires --http or --mp4 and cannot be combined with --changed-origin')
    if args.unbound and (not args.http or args.eof or args.protect or args.changed_origin or args.mp4 or args.guarded):
        parser.error('--unbound requires --http and cannot be combined with other scenarios')
    if args.baseline and not args.unbound:
        parser.error('--baseline requires --unbound')
    if args.bind_failure and (args.http or args.eof or args.protect or args.changed_origin or args.mp4 or args.guarded or args.unbound):
        parser.error('--bind-failure is an independent local test')
    if args.production_bridge and (not args.mp4 or not args.guarded):
        parser.error('--production-bridge requires --mp4 and --guarded')
    if args.real_http_hook and not args.unbound:
        parser.error('--real-http-hook requires --http --unbound')
    if args.sdk_http_pipeline and (not args.http or args.unbound or args.guarded or args.changed_origin or args.mp4):
        parser.error('--sdk-http-pipeline requires --http without the other binding modes')
    if args.sdk_mp4 and (not args.mp4 or args.guarded or args.production_bridge):
        parser.error('--sdk-mp4 requires --mp4 without the other binding modes')
    if args.fallback_probe and not args.sdk_mp4:
        parser.error('--fallback-probe requires --sdk-mp4')
    if args.fallback_initial and (not args.sdk_mp4 or args.fallback_probe):
        parser.error('--fallback-initial requires --sdk-mp4 without --fallback-probe')
    if args.fallback_rate and not args.fallback_probe:
        parser.error('--fallback-rate requires --fallback-probe')
    if args.fallback_latest and not args.fallback_probe:
        parser.error('--fallback-latest requires --fallback-probe')
    if args.inject_stale and not args.sdk_http_pipeline:
        parser.error('--inject-stale requires --sdk-http-pipeline')
    if args.sdk_http_404 and (not args.sdk_http_pipeline or args.inject_stale):
        parser.error('--sdk-http-404 requires --sdk-http-pipeline without --inject-stale')
    if args.aar_cache and not args.sdk_http_pipeline:
        parser.error('--aar-cache requires --sdk-http-pipeline')
    out = ROOT / 'build/verification/session-cache' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    remote = '/data/local/tmp/playback-session-cache-' + out.name
    adb = ['adb', '-s', args.device]
    result = {'device': args.device, 'artifact': str(args.artifact.resolve()),
              'artifact_sha256': digest(args.artifact), 'remote': remote,
              'scope': 'test-only byte cache and source-built downloadbuffer; not production SDK or UI integration'}
    server = None
    thread = None
    reverse_port = None
    requests = []
    try:
        ndk = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin'
        cc, cxx = ndk / 'aarch64-linux-android26-clang.cmd', ndk / 'aarch64-linux-android26-clang++.cmd'
        android = args.sdk / 'platforms/android-35/android.jar'
        d8 = args.sdk / 'build-tools/35.0.0/d8.bat'
        upstream = ROOT / '.upstream/android/arm64'
        includes = [ROOT / 'third_party/gstreamer/subprojects/gstreamer', upstream / 'include',
                    upstream / 'include/gstreamer-1.0', upstream / 'include/glib-2.0',
                    upstream / 'lib/glib-2.0/include', upstream / 'lib/gstreamer-1.0/include']
        include_flags = [item for path in includes for item in ('-I', path)]
        sources = [ROOT / 'android/src/main/cpp/session_byte_cache.cpp',
                   ROOT / 'android/src/main/cpp/session_byte_cache.h',
                   ROOT / 'android/src/test/cpp/session_byte_cache_test.cpp',
                   ROOT / 'android/src/test/cpp/session_downloadbuffer_probe.c',
                   ROOT / 'android/src/test/cpp/session_downloadbuffer_probe_test.cpp',
                   ROOT / 'android/src/test/cpp/session_sparse_file_probe.cpp',
                   ROOT / 'android/src/test/cpp/session_sparse_file_probe.h',
                   ROOT / 'android/src/test/device/SessionDownloadBufferProbe.java']
        guard_sources = [ROOT / 'android/src/main/cpp/session_origin_guard.cpp',
                         ROOT / 'android/src/main/cpp/session_origin_guard.h',
                         ROOT / 'android/src/test/cpp/session_origin_guard_test.cpp']
        sparse_sources = [ROOT / 'android/src/main/cpp/session_sparse_cache.cpp',
                          ROOT / 'android/src/main/cpp/session_sparse_cache.h',
                          ROOT / 'android/src/test/cpp/session_sparse_cache_test.cpp']
        budget_sources = [ROOT / 'android/src/main/cpp/session_cache_budget.cpp',
                          ROOT / 'android/src/main/cpp/session_cache_budget.h']
        coordinator_sources = [ROOT / 'android/src/main/cpp/session_cache_coordinator.cpp',
                               ROOT / 'android/src/main/cpp/session_cache_coordinator.h',
                               ROOT / 'android/src/test/cpp/session_cache_coordinator_test.cpp']
        progress_sources = [ROOT / 'android/src/main/cpp/session_cache_progress.cpp',
                            ROOT / 'android/src/main/cpp/session_cache_progress.h',
                            ROOT / 'android/src/test/cpp/session_cache_progress_test.cpp']
        http_sources = [ROOT / 'android/src/main/cpp/session_http_response.cpp',
                        ROOT / 'android/src/main/cpp/session_http_response.h']
        proxy_sources = [ROOT / 'android/src/main/cpp/session_gst_sparse_proxy.c',
                         ROOT / 'android/src/main/cpp/session_gst_sparse_proxy.h',
                         ROOT / 'android/src/test/cpp/session_gst_sparse_proxy_test.c']
        binding_sources = [ROOT / 'android/src/main/cpp/session_gst_cache_binding.cpp',
                           ROOT / 'android/src/main/cpp/session_gst_cache_binding.h',
                           ROOT / 'android/src/test/cpp/session_gst_cache_binding_test.cpp']
        source_bridge = ROOT / 'android/src/main/cpp/session_http_source_bridge.h'
        recovery_sources = [ROOT / 'android/src/main/cpp/session_cache_recovery.cpp',
                            ROOT / 'android/src/main/cpp/session_cache_recovery.h']
        timeline_sources = [ROOT / 'android/src/main/cpp/session_timeline_map.cpp',
                            ROOT / 'android/src/main/cpp/session_timeline_map.h',
                            ROOT / 'android/src/test/cpp/session_timeline_map_test.cpp',
                            ROOT / 'android/src/main/cpp/session_access_index.h',
                            ROOT / 'android/src/main/cpp/session_cache_playback_gate.h']
        index_sources = [ROOT / 'android/src/main/cpp/session_media_index.cpp',
                         ROOT / 'android/src/main/cpp/session_media_index.h',
                         ROOT / 'android/src/main/cpp/session_avc_access_unit.cpp',
                         ROOT / 'android/src/main/cpp/session_avc_access_unit.h',
                         ROOT / 'android/src/main/cpp/session_cached_avc_scanner.cpp',
                         ROOT / 'android/src/main/cpp/session_cached_avc_scanner.h',
                         ROOT / 'android/src/main/cpp/session_aac_config.cpp',
                         ROOT / 'android/src/main/cpp/session_aac_config.h',
                         ROOT / 'android/src/main/cpp/session_cache_write_queue.h',
                         ROOT / 'android/src/main/cpp/session_qtdemux_index.h']
        audio_evidence_sources = [ROOT / 'android/src/main/cpp/session_audio_evidence.cpp',
                                  ROOT / 'android/src/main/cpp/session_audio_evidence.h',
                                  ROOT / 'android/src/test/cpp/session_audio_evidence_test.cpp']
        result['source_sha256'] = {str(p.relative_to(ROOT)): digest(p) for p in sources}
        invalidation = ROOT / 'android/src/main/cpp/session_cache_invalidation.h'
        result['source_sha256'][str(invalidation.relative_to(ROOT))] = digest(invalidation)
        write_observer = ROOT / 'android/src/main/cpp/session_cache_write_observer.h'
        result['source_sha256'][str(write_observer.relative_to(ROOT))] = digest(write_observer)
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in guard_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in sparse_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in budget_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in coordinator_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in progress_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in http_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in proxy_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in binding_sources})
        result['source_sha256'][str(source_bridge.relative_to(ROOT))] = digest(source_bridge)
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in recovery_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in timeline_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in index_sources})
        result['source_sha256'].update({str(p.relative_to(ROOT)): digest(p) for p in audio_evidence_sources})
        result['upstream_source_sha256'] = digest(ROOT / 'third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstdownloadbuffer.c')
        with zipfile.ZipFile(args.artifact) as aar:
            for name in ('libc++_shared.so', 'libgstreamer_android.so'):
                (out / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
        result['gstreamer_sha256'] = digest(out / 'libgstreamer_android.so')
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1', '-static-libstdc++',
             sources[0], sources[2], '-o', out / 'session-byte-cache-test'], 90)
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             sources[0], sparse_sources[0], budget_sources[0], sparse_sources[2], '-o', out / 'session-sparse-cache-test'], 90)
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1', '-static-libstdc++',
             sources[0], sparse_sources[0], budget_sources[0], guard_sources[0], coordinator_sources[0], progress_sources[0],
             timeline_sources[0], coordinator_sources[2],
             '-o', out / 'session-cache-coordinator-test'], 90)
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1', '-static-libstdc++',
             progress_sources[0], progress_sources[2], '-o', out / 'session-cache-progress-test'], 90)
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             guard_sources[0], http_sources[0], guard_sources[2], '-o', out / 'session-origin-guard-test'], 90)
        run([cxx, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1', '-static-libstdc++',
             timeline_sources[0], timeline_sources[2], '-o', out / 'session-timeline-map-test'], 90)
        run([cc, '-std=c11', '-fPIC', '-DPLAYBACK_DIAGNOSTICS=1', *include_flags, '-c', sources[3], '-o', out / 'downloadbuffer-probe.o'], 90)
        run([ndk / 'llvm-ar.exe', 'x', upstream / 'lib/gstreamer-1.0/libgstcoreelements.a', 'gstsparsefile.c.o'], 90, cwd=out)
        run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror', *include_flags, proxy_sources[2],
             out / 'gstsparsefile.c.o', '-L', out, '-lgstreamer_android', '-llog', '-o', out / 'session-gst-proxy-test'], 90)
        run([cxx, '-std=c++17', '-shared', '-fPIC', '-Wall', '-Wextra', '-Werror', '-DPLAYBACK_DIAGNOSTICS=1', *include_flags,
             sources[0], sparse_sources[0], budget_sources[0], guard_sources[0], coordinator_sources[0], progress_sources[0], http_sources[0],
             binding_sources[0], binding_sources[2], recovery_sources[0], sources[5], sources[4],
             audio_evidence_sources[0], audio_evidence_sources[2], timeline_sources[0],
             index_sources[0], index_sources[2], index_sources[4], index_sources[6],
             out / 'downloadbuffer-probe.o', out / 'gstsparsefile.c.o',
             '-L', out, '-lgstreamer_android', '-llog', '-o', out / 'libsession_download_probe.so'], 90)
        classes = out / 'classes'; classes.mkdir()
        java = [sources[7], *sorted((ROOT / '.upstream/java').rglob('*.java'))]
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android, '-d', classes, *java], 90)
        run([d8, '--lib', android, '--output', out / 'download-probe.jar', *sorted(classes.rglob('*.class'))], 90)
        run(adb + ['shell', 'mkdir', '-p', remote])
        for name in ('session-byte-cache-test', 'session-sparse-cache-test', 'session-cache-coordinator-test', 'session-cache-progress-test', 'session-origin-guard-test', 'session-timeline-map-test', 'session-gst-proxy-test', 'libc++_shared.so', 'libgstreamer_android.so',
                     'libsession_download_probe.so', 'download-probe.jar'):
            run(adb + ['push', out / name, remote + '/' + name], 90)
            actual = run(adb + ['shell', 'sha256sum', remote + '/' + name]).split()[0]
            if actual != digest(out / name): raise RuntimeError('device artifact mismatch: ' + name)
        run(adb + ['shell', 'chmod', '700', remote + '/session-byte-cache-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-sparse-cache-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-cache-coordinator-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-cache-progress-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-gst-proxy-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-origin-guard-test'])
        run(adb + ['shell', 'chmod', '700', remote + '/session-timeline-map-test'])
        primitive = run(adb + ['shell', 'timeout', '20', remote + '/session-byte-cache-test'], 30)
        (out / 'primitive.log').write_text(primitive, encoding='utf-8')
        if 'PASS session byte cache' not in primitive: raise AssertionError('byte cache did not report PASS')
        sparse = run(adb + ['shell', 'timeout', '20', remote + '/session-sparse-cache-test'], 30,
                     out / 'sparse-cache.log')
        if 'PASS sparse session cache' not in sparse: raise AssertionError('sparse cache did not report PASS')
        coordinator = run(adb + ['shell', 'timeout', '20', remote + '/session-cache-coordinator-test'], 30,
                          out / 'cache-coordinator.log')
        if 'PASS session coordinator' not in coordinator: raise AssertionError('session coordinator did not report PASS')
        progress = run(adb + ['shell', 'timeout', '20', remote + '/session-cache-progress-test'], 30,
                       out / 'cache-progress.log')
        if 'PASS session cache progress wakeup' not in progress: raise AssertionError('session progress did not report PASS')
        proxy = run(adb + ['shell', 'env', 'LD_LIBRARY_PATH=' + remote, 'timeout', '20', remote + '/session-gst-proxy-test'],
                    30, out / 'gst-proxy.log')
        if 'PASS sparse proxy' not in proxy: raise AssertionError('sparse proxy did not report PASS')
        guard = run(adb + ['shell', 'timeout', '20', remote + '/session-origin-guard-test'], 30,
                    out / 'origin-guard.log')
        if 'PASS session origin guard' not in guard: raise AssertionError('origin guard did not report PASS')
        timeline = run(adb + ['shell', 'timeout', '20', remote + '/session-timeline-map-test'], 30,
                       out / 'timeline-map.log')
        if 'PASS session timeline mapping' not in timeline: raise AssertionError('timeline map did not report PASS')
        env = ['LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/download-probe.jar']
        if args.eof:
            env.append('PLAYBACK_TEST_CACHE_EOF=1')
        if args.protect:
            env.append('PLAYBACK_TEST_PROTECTED_READ=1')
        if args.changed_origin:
            env.append('PLAYBACK_TEST_ORIGIN_CHANGE=1')
        if args.guarded:
            env.append('PLAYBACK_TEST_GUARDED=1')
        if args.unbound:
            env.append('PLAYBACK_TEST_PROXY_UNBOUND=1')
        if args.real_http_hook:
            env.append('PLAYBACK_TEST_REAL_HTTP_HOOK=1')
        if args.sdk_http_pipeline:
            env.append('PLAYBACK_TEST_SDK_HTTP_PIPELINE=1')
        if args.sdk_mp4:
            env.append('PLAYBACK_TEST_SDK_MP4=1')
        if args.fallback_probe:
            env.append('PLAYBACK_TEST_FALLBACK=1')
        if args.fallback_initial:
            env.append('PLAYBACK_TEST_FALLBACK_INITIAL=1')
        if args.fallback_rate:
            env.append('PLAYBACK_TEST_FALLBACK_RATE=1')
        if args.fallback_latest:
            env.append('PLAYBACK_TEST_FALLBACK_LATEST=1')
        if args.inject_stale:
            env.append('PLAYBACK_TEST_INJECT_STALE=1')
        if args.sdk_http_404:
            env.append('PLAYBACK_TEST_SDK_HTTP_404=1')
        if args.aar_cache:
            env.append('PLAYBACK_TEST_AAR_CACHE=1')
        if args.baseline:
            env.append('PLAYBACK_TEST_PROXY_BASELINE=1')
        if args.bind_failure:
            env.append('PLAYBACK_TEST_BIND_FAILURE=1')
        if args.production_bridge:
            env.append('PLAYBACK_TEST_PRODUCTION_BRIDGE=1')
        if args.http or args.mp4 or args.changed_origin:
            media = args.mp4.resolve() if args.mp4 else out / 'source.bin'
            if not args.mp4:
                with media.open('wb') as file:
                    for block in range(256):
                        file.write(bytes((block * 37 + i * 7 + 11) & 255 for i in range(65536)))
            result['fixture_sha256'] = digest(media)

            class Handler(BaseHTTPRequestHandler):
                protocol_version = 'HTTP/1.1'
                def log_message(self, *_): pass
                def do_GET(self):
                    match = re.fullmatch(r'bytes=(\d+)-(\d*)', self.headers.get('Range', ''))
                    start = int(match[1]) if match else 0
                    end = min(int(match[2]) if match and match[2] else media.stat().st_size - 1,
                              media.stat().st_size - 1)
                    row = {'start': start, 'end': end, 'sent': 0, 'range': bool(match)}
                    requests.append(row)
                    if args.sdk_http_404:
                        self.send_response(404); self.send_header('Content-Length', '0'); self.end_headers(); return
                    if start > end:
                        self.send_response(416); self.send_header('Content-Length', '0'); self.end_headers(); return
                    self.send_response(206 if match else 200)
                    self.send_header('Content-Length', str(end - start + 1))
                    self.send_header('Accept-Ranges', 'bytes')
                    changed = (args.changed_origin or args.fallback_probe) and start >= 8 * 1024 * 1024
                    self.send_header('ETag', 'W/"fixture"' if args.fallback_initial else
                                     '"fixture-v2"' if changed else '"fixture-v1"')
                    if match: self.send_header('Content-Range', f'bytes {start}-{end}/{media.stat().st_size}')
                    self.send_header('Connection', 'close'); self.end_headers()
                    try:
                        with media.open('rb') as file:
                            file.seek(start)
                            while row['sent'] < end - start + 1:
                                chunk = file.read(min(8192, end - start + 1 - row['sent']))
                                if not chunk: break
                                if changed and args.changed_origin:
                                    chunk = bytes(value ^ 0x80 for value in chunk)
                                self.wfile.write(chunk); self.wfile.flush(); row['sent'] += len(chunk)
                                if args.mp4 or args.changed_origin:
                                    time.sleep(len(chunk) / (1024 * 1024))
                    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, socket.timeout):
                        row['cancelled'] = True
                    finally:
                        self.close_connection = True

            server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
            server.daemon_threads = True
            thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
            reverse_port = server.server_port
            run(adb + ['reverse', f'tcp:{reverse_port}', f'tcp:{reverse_port}'])
            env.append(f'PLAYBACK_TEST_{"MP4" if args.mp4 else "CACHE"}_URL=http://127.0.0.1:{reverse_port}/source.bin')
        integration = run(adb + ['shell', 'timeout', '75' if args.mp4 else '30', 'env', *env, 'app_process', '/system/bin',
                                 'com.ai.playback.internal.SessionDownloadBufferProbe', remote], 85 if args.mp4 else 40,
                          out / 'downloadbuffer.log')
        if 'PASS session audio evidence' not in integration:
            raise AssertionError('audio evidence did not report PASS')
        expected = ('PASS HTTP 404 remains a source failure' if args.sdk_http_404 else
                    'PASS initial uncacheable origin falls back' if args.fallback_initial else
                    'PASS failed cache attach releases adapter, fd and temporary file' if args.bind_failure else
                    'PASS unbound downloadbuffer retains original sparse behavior' if args.unbound else
                    'PASS playbin MP4 A-B-A output' if args.mp4 else
                    'PASS changed origin blocks cache write' if args.changed_origin else
                    'PASS upstream downloadbuffer A-B-A and eviction')
        if expected not in integration:
            raise AssertionError('probe did not report PASS')
        if args.fallback_probe and 'PASS cache failure fallback preserves paused intent and target' not in integration:
            raise AssertionError('fallback probe did not report PASS')
        if args.sdk_http_404 and len(requests) != 1:
            raise AssertionError(f'HTTP 404 unexpectedly retried {len(requests)} times')
        if 'PASS GST cache binding' not in integration:
            raise AssertionError('GST cache binding did not report PASS')
        if args.guarded and args.mp4 and 'PASS session cache survives element recreation' not in integration:
            raise AssertionError('cache session recreation did not report PASS')
        if args.http and not args.mp4 and not args.sdk_http_404:
            if not any(row['start'] == 0 for row in requests) or not any(row['start'] >= 8 * 1024 * 1024 for row in requests):
                raise AssertionError('server did not observe both initial and distant Range reads')
        if args.http or args.mp4 or args.changed_origin:
            result['http_requests'] = requests
        result['result'] = 'PASS'
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        if reverse_port is not None:
            cleanup = subprocess.run(adb + ['reverse', '--remove', f'tcp:{reverse_port}'], stdout=subprocess.PIPE,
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
