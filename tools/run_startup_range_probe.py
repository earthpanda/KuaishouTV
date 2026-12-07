"""Compare initial playback of a tail-index MP4 with and without HTTP Range.

Uses the supplied production AAR and an isolated shell process; installs no app.
Both cases require a decoded frame during initial playback without a user seek.
"""
import argparse
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler
import io
import json
from pathlib import Path
import subprocess
import sys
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
    args = parser.parse_args()
    out = ROOT / 'build/verification/startup-range' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    fixtures = ROOT / 'build/local-playback-test/fixtures'
    generate(fixtures)
    media = out / 'tail-index.mp4'
    subprocess.run(['ffmpeg', '-y', '-v', 'error', '-i', str(fixtures / 'long-supported.mp4'),
                    '-c', 'copy', '-movflags', '-faststart', str(media)], check=True)
    source = ROOT / 'android/src/test/device/NativeCompatibilitySession.java'
    data = source.read_text(encoding='utf-8')
    start = data.index('    private static void network(String directory, Output output)')
    end = data.index('    private static void networkControl(', start)
    replacement = '''    private static void network(String directory, Output output) throws Exception {
        NativeSession s = new NativeSession();
        long h = create(s, output);
        try {
            int before = output.nonblack.get();
            check(s.nativeLoad(h, 1, -1, System.getenv("PLAYBACK_NETWORK_BASE") + "/media.mp4", false, 1, 0, true, 0), "startup admitted");
            s.await(1, PLAYING, 1);
            output.pictureAfter(before);
            errors(s, 1);
            System.out.println("STARTUP_NO_USER_SEEK result=PASS");
        } finally { release(s, h, 1); }
    }

'''
    copied_source = out / 'NativeCompatibilitySession.java'
    copied_source.write_text(data[:start] + replacement + data[end:], encoding='utf-8')
    original_sources = local.native_java_sources
    original_parse = BaseHTTPRequestHandler.parse_request
    original_argv = sys.argv
    local.native_java_sources = lambda: [copied_source if path == source else path for path in original_sources()]
    results = {}
    try:
        for mode in ('range-supported', 'range-ignored'):
            case = out / mode
            case.mkdir()
            ignored = []
            def parse(handler):
                ok = original_parse(handler)
                if ok and mode == 'range-ignored' and handler.path == '/media.mp4' and handler.headers.get('Range'):
                    ignored.append(handler.headers.get('Range'))
                    del handler.headers['Range']
                return ok
            BaseHTTPRequestHandler.parse_request = parse
            adb = ['adb', '-s', args.device]
            captured = io.StringIO()
            failure = None
            with net.servers(adb, media, case) as (http, tls, bad, events):
                sys.argv = ['probe', '--sdk', str(args.sdk), '--device', args.device, '--artifact', str(args.artifact),
                            '--section', 'network', '--network-base', f'http://127.0.0.1:{http}',
                            '--tls-base', f'https://localhost:{tls}', '--untrusted-tls-base', f'https://localhost:{bad}',
                            '--test-ca-file', str(case / 'trusted.crt')]
                try:
                    with redirect_stdout(captured):
                        local.main()
                except RuntimeError as error:
                    failure = str(error)
                finally:
                    (case / 'requests.json').write_text(json.dumps({'requests': events, 'ignored_ranges': ignored}, indent=2), encoding='utf-8')
                    (case / 'probe.log').write_text(captured.getvalue(), encoding='utf-8')
            output = captured.getvalue()
            if mode == 'range-supported':
                passed = failure is None and 'STARTUP_NO_USER_SEEK result=PASS' in output and any(
                    row.get('status') == 206 and row.get('start', 0) > 0 for row in events)
            else:
                passed = failure is None and 'STARTUP_NO_USER_SEEK result=PASS' in output
            results[mode] = {'passed': passed, 'ignored_ranges': ignored, 'failure': failure}
    finally:
        local.native_java_sources = original_sources
        BaseHTTPRequestHandler.parse_request = original_parse
        sys.argv = original_argv
    results['artifact_sha256'] = digest(args.artifact)
    results['fixture_sha256'] = digest(media)
    (out / 'result.json').write_text(json.dumps(results, indent=2), encoding='utf-8')
    print('Startup Range comparison completed:', out, flush=True)
    if not all(results[mode]['passed'] for mode in ('range-supported', 'range-ignored')):
        raise SystemExit('Startup compatibility check failed; inspect result.json and each probe.log')


if __name__ == '__main__':
    main()
