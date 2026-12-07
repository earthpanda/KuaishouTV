"""Check live HLS fragment 404 handling using the specified production AAR.

Runs a shell-only JNI verifier against a local HTTP server; no app is installed.
The server serves several valid segments followed by a missing segment. Passing
requires one 404 request and a terminal source error with the 404 diagnostic.
"""
import argparse
from contextlib import ExitStack, redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
from pathlib import Path
import re
import subprocess
import sys
from threading import Event, Thread
import time
import uuid

from local_playback_fixture import digest, generate
import run_local_playback_test as local
import run_network_playback_test as net

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, required=True)
    parser.add_argument('--status', type=int, choices=(200, 403, 404, 500), default=404,
                        help='segment response; 200 and non-404 errors are controls')
    parser.add_argument('--repeat', type=int, choices=range(1, 51), default=1,
                        help='number of consecutive player sessions')
    parser.add_argument('--switch', action='store_true', help='replace the source while a fragment response is pending')
    args = parser.parse_args()
    out = ROOT / 'build/verification/hls-404' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    fixture_dir = ROOT / 'build/local-playback-test/fixtures'
    generate(fixture_dir)
    subprocess.run(['ffmpeg', '-y', '-v', 'error', '-stream_loop', '5', '-i', str(fixture_dir / 'h264.mp4'),
                    '-t', '12', '-an', '-c:v', 'libx264', '-g', '30', '-keyint_min', '30',
                    '-sc_threshold', '0', '-f', 'hls', '-hls_time', '2', '-hls_list_size', '0',
                    '-hls_segment_filename', str(out / 'seg%02d.ts'), str(out / 'generated.m3u8')], check=True)
    playlist = (out / 'generated.m3u8').read_text(encoding='utf-8').replace('#EXT-X-ENDLIST', '')
    segments = sorted(out.glob('seg*.ts'))
    if len(segments) < 5:
        raise RuntimeError('fixture must contain at least five HLS segments')
    missing = '/' + segments[-1].name
    events = []
    pending, unblock = Event(), Event()
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_): pass
        def do_GET(self):
            path = self.path.split('?', 1)[0]
            if path == '/control/pending':
                body, status, content = (b'1' if pending.is_set() else b'0'), 200, 'text/plain'
            elif path == '/control/unblock':
                unblock.set()
                body, status, content = b'', 200, 'text/plain'
            elif path.startswith('/control/round-'):
                body, status, content = b'', 200, 'text/plain'
            elif path == '/live.m3u8':
                body, status, content = playlist.encode(), 200, 'application/vnd.apple.mpegurl'
            elif path == '/healthy.mp4':
                body, status, content = (fixture_dir / 'h264.mp4').read_bytes(), 200, 'video/mp4'
            elif path == missing:
                if args.switch:
                    pending.set()
                    unblock.wait(15)
                status = args.status
                body = segments[-1].read_bytes() if status == 200 else b''
                content = 'video/mp2t' if status == 200 else 'text/plain'
            elif path.startswith('/seg') and (out / path[1:]).is_file():
                body, status, content = (out / path[1:]).read_bytes(), 200, 'video/mp2t'
            else:
                body, status, content = b'', 404, 'text/plain'
            events.append({'path': path, 'status': status, 'time': time.monotonic()})
            self.send_response(status)
            self.send_header('Content-Type', content)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            try: self.wfile.write(body)
            except OSError: pass
    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    server.daemon_threads = True
    worker = Thread(target=server.serve_forever, daemon=True)
    worker.start()
    source = ROOT / 'android/src/test/device/NativeCompatibilitySession.java'
    text = source.read_text(encoding='utf-8')
    start = text.index('    private static void network(String directory, Output output)')
    end = text.index('    private static void networkControl(', start)
    replacement = '''    private static void network(String directory, Output output) throws Exception {
      for (int round = 1; round <= TEST_ROUNDS; ++round) {
        networkControl(System.getenv("PLAYBACK_NETWORK_BASE"), "round-" + round);
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            check(s.nativeLoad(h, 1, -1, System.getenv("PLAYBACK_NETWORK_BASE") + "/live.m3u8", false, 1, 0, true, 0), "HLS load admitted");
            String error = s.testErrors.poll(25, TimeUnit.SECONDS);
            if (error != null) {
                boolean consumed = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!consumed && System.nanoTime() < deadline) {
                    long[] event = s.events.poll(50, TimeUnit.MILLISECONDS);
                    if (event != null && event[0] == 1 && event[1] == 8) consumed = true;
                }
                check(consumed, "reported error must also reach the event queue");
            }
            System.out.println("HLS_404_OBSERVED round=" + round + " error=" + error + " phase=" + s.currentPhase + " frames=" + output.nonblack.get());
        } finally { release(s, h, 1); }
      }
    }

'''
    replacement = replacement.replace('TEST_ROUNDS', str(args.repeat))
    if args.switch:
        if args.repeat != 1 or args.status != 404:
            parser.error('--switch requires a single 404 scenario')
        replacement = '''    private static void network(String directory, Output output) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output), generation = 1;
        String base = System.getenv("PLAYBACK_NETWORK_BASE");
        try {
            check(s.nativeLoad(h, 1, -1, base + "/live.m3u8", false, 1, 0, true, 0), "HLS load admitted");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean pending = false;
            while (!pending && System.nanoTime() < deadline) {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(base + "/control/pending").openConnection();
                try { pending = conn.getInputStream().read() == '1'; } finally { conn.disconnect(); }
                if (!pending) Thread.sleep(20);
            }
            check(pending, "fragment response must be pending before switch");
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 2, -1, base + "/healthy.mp4", false, 1, 0, true, 0), "replacement load admitted");
            generation = 2;
            s.awaitFor(1, PLAYING, 2, 12);
            output.pictureAfter(before);
            networkControl(base, "unblock");
            Thread.sleep(500);
            errors(s, 2);
            System.out.println("HLS_404_SWITCH result=PASS");
        } finally { networkControl(base, "unblock"); release(s, h, generation); }
    }

'''
    copied = out / 'NativeCompatibilitySession.java'
    copied.write_text(text[:start] + replacement + text[end:], encoding='utf-8')
    original_sources, original_argv = local.native_java_sources, sys.argv
    local.native_java_sources = lambda: [copied if path == source else path for path in original_sources()]
    adb = ['adb', '-s', args.device]
    capture = io.StringIO()
    failure = None
    try:
        with ExitStack() as stack:
            http, tls, bad, _ = stack.enter_context(net.servers(adb, fixture_dir / 'h264.mp4', out))
            port = server.server_port
            net.command(adb + ['reverse', f'tcp:{port}', f'tcp:{port}'], timeout=15)
            stack.callback(net.command, adb + ['reverse', '--remove', f'tcp:{port}'], timeout=15)
            sys.argv = ['probe', '--sdk', str(args.sdk), '--device', args.device, '--artifact', str(args.artifact),
                        '--section', 'network', '--network-base', f'http://127.0.0.1:{port}',
                        '--tls-base', f'https://localhost:{tls}', '--untrusted-tls-base', f'https://localhost:{bad}',
                        '--test-ca-file', str(out / 'trusted.crt')]
            try:
                with redirect_stdout(capture): local.main()
            except RuntimeError as error: failure = str(error)
    finally:
        local.native_java_sources, sys.argv = original_sources, original_argv
        server.shutdown()
        server.server_close()
        worker.join()
        (out / 'probe.log').write_text(capture.getvalue(), encoding='utf-8')
        (out / 'requests.json').write_text(json.dumps(events, indent=2), encoding='utf-8')
    observed = capture.getvalue()
    missing_requests = [event for event in events if event['path'] == missing and event['status'] == args.status]
    matched = re.findall(r'HLS_404_OBSERVED round=(\d+) error=(.*?) phase=(\d+) frames=(\d+)', observed)
    reached = bool(missing_requests) and any(event['path'].startswith('/seg') and event['status'] == 200 for event in events)
    markers = [i for i, event in enumerate(events) if event['path'].startswith('/control/round-')]
    requests_per_round = [sum(event['path'] == missing and event['status'] == args.status for event in events[start:end])
                          for start, end in zip(markers, markers[1:] + [len(events)])]
    correct_rounds = [int(row[0]) for row in matched] == list(range(1, args.repeat + 1))
    if args.switch:
        passed = failure is None and pending.is_set() and 'HLS_404_SWITCH result=PASS' in observed and any(event['path'] == '/healthy.mp4' and event['status'] == 200 for event in events)
    elif args.status == 404:
        passed = failure is None and reached and correct_rounds and requests_per_round == [1] * args.repeat and all(row[1] == '1\t0\thttp_404' for row in matched)
    elif args.status == 200:
        passed = failure is None and reached and correct_rounds and all(row[1] == 'null' and int(row[3]) > 0 for row in matched)
    else:
        passed = failure is None and reached and correct_rounds and all('http_404' not in row[1] for row in matched)
    result = {'passed': passed, 'response_status': args.status, 'rounds': len(matched), 'segment_requests': len(missing_requests), 'failure': failure,
              'artifact_sha256': digest(args.artifact), 'fixture_sha256': digest(segments[0])}
    (out / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('HLS 404 probe:', out, result, flush=True)
    if not passed: raise SystemExit('HLS 404 behavior did not meet the terminal-error contract')


if __name__ == '__main__': main()
