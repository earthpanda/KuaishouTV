"""Explicit on-device network MP4 acceptance against isolated HTTP/TLS fault servers.

Runs production JNI from the specified artifact. Does not install an app or alter
Android trust/power/log settings. The extra test CA exists only in shell ART's scratch store.
Public API/Android cleartext admission is verified separately by the Maven sample.
"""
import argparse
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import select
import shutil
import socket
import ssl
import subprocess
import sys
from threading import Event, Lock, Thread
import time
import uuid

from local_playback_fixture import digest, generate
from run_sdk_sample_test import command, keep_awake, write_json

ROOT = Path(__file__).resolve().parents[1]


@contextmanager
def media_server(media, events, lock, certificate=None, key=None, cache_probe=False, weak_cache=False, changed_cache=False, fast_scrub=False, weak_on_seek=False, unthrottled=False, ignore_text_range=False, pace_ignored_text=False, text_response_changed=False, scrub_media=None, test_scrub_delay=None, test_stall_prefix=0, test_rebind_change=False, missing_validator=False, ignore_video_range=False):
    scrub_media = scrub_media if scrub_media is not None else media.parent / 'long-supported.mp4'
    stopping = Event()
    scrub_slow = Event()
    scrub_stalled = Event()
    scrub_unthrottled = Event()
    origin_changed = Event()
    video_ranges_restored = Event()
    distant_seek_seen = Event()
    text_stalled = Event()
    text_pending = Event()
    text_weak = Event()
    loop_stalled = Event()
    active = set()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *_): pass

        def do_GET(self):
            path = self.path.split('?', 1)[0]
            row = dict(path=path, range=self.headers.get('Range', ''), status=0, closed=False)
            with lock:
                events.append(row)
                active.add(self.connection)
            try:
                if path == '/control/test-change-origin' and test_rebind_change:
                    origin_changed.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/restore-video-range' and ignore_video_range:
                    video_ranges_restored.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/text-weak':
                    text_weak.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/test-unthrottled':
                    scrub_unthrottled.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path in ('/control/rebind-pending', '/control/mark-stop', '/control/rebind-cancelled'):
                    with lock:
                        marker = max((i for i, item in enumerate(events)
                                      if item.get('path') == '/control/mark-rebind'), default=-1)
                        candidates = [item for item in events[marker + 1:]
                                      if marker >= 0 and item.get('path') == '/scrub.mp4' and
                                      item.get('status') in (200, 206)]
                        if path.endswith('pending') or path.endswith('mark-stop'):
                            pending = [item for item in candidates if not item.get('closed')]
                            for item in pending:
                                item['test_pending_at_stop' if path.endswith('mark-stop')
                                     else 'test_observed_rebind_pending'] = True
                            found = bool(pending)
                        else:
                            found = any(item.get('test_pending_at_stop') and item.get('peer_cancelled')
                                        for item in candidates)
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '1'); self.end_headers()
                    self.wfile.write(b'1' if found else b'0'); self.wfile.flush()
                    return
                if path == '/control/loop-stall':
                    loop_stalled.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/loop-pending':
                    with lock:
                        pending = any(item.get('test_loop_stalled') and not item.get('closed') for item in events)
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '1'); self.end_headers()
                    self.wfile.write(b'1' if pending else b'0'); self.wfile.flush()
                    return
                if path == '/control/text-block':
                    text_pending.clear(); text_stalled.set()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/text-unblock':
                    text_stalled.clear()
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/text-pending':
                    payload = b'1' if text_pending.is_set() else b'0'
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '1'); self.end_headers()
                    self.wfile.write(payload); self.wfile.flush()
                    return
                if path == '/control/mark-blank':
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/control/blank-complete':
                    with lock:
                        marker = max((i for i, item in enumerate(events) if item.get('path') == '/control/mark-blank'), default=-1)
                        complete = marker >= 0 and any(item.get('path') == '/scrub.mp4' and item.get('status') == 206 and
                            item.get('end', 0) - item.get('start', 0) + 1 == 2 and item.get('sent') == 2 and item.get('closed')
                            for item in events[marker + 1:])
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '1'); self.end_headers()
                    self.wfile.write(b'1' if complete else b'0'); self.wfile.flush()
                    return
                if path in ('/control/text-long-pending', '/control/text-long-cancelled'):
                    with lock:
                        matches = [item for item in events if item.get('path') == '/scrub.mp4' and
                                   item.get('test_text_stalled') and item.get('end', 0) - item.get('start', 0) + 1 == 13]
                        value = any(item.get('peer_cancelled') if path.endswith('cancelled') else not item['closed']
                                    for item in matches)
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', '1'); self.end_headers()
                    self.wfile.write(b'1' if value else b'0'); self.wfile.flush()
                    return
                if path == '/control/blocked-count':
                    with lock:
                        payload = str(sum(item['path'] == '/blocked.mp4' and item.get('blocked_ready', False)
                                          for item in events)).encode('ascii')
                    row['status'] = 200
                    self.send_response(200); self.send_header('Content-Length', str(len(payload))); self.end_headers()
                    self.wfile.write(payload); self.wfile.flush()
                    return
                if cache_probe and path in ('/control/mark-return', '/control/mark-reopen', '/control/mark-retry-again', '/control/mark-external-reseek',
                                            '/control/mark-pause-start', '/control/mark-pause-end',
                                            '/control/mark-a', '/control/mark-a-done', '/control/mark-b',
                                            '/control/mark-b-ready', '/control/mark-b-prefetched',
                                            '/control/mark-b-offline-start', '/control/mark-b-offline-end',
                                            '/control/mark-audio-online', '/control/mark-audio-offline-start',
                                            '/control/mark-audio-offline-end',
                                            '/control/mark-eof', '/control/mark-eof-done', '/control/mark-rebind'):
                    row['status'] = 200
                    with lock:
                        row['transfers'] = [
                            dict(start=item.get('start'), sent=item.get('sent', 0), status=item.get('status'))
                            for item in events if item.get('path') == '/scrub.mp4'
                        ]
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path in ('/control/slow', '/control/fast', '/control/stall', '/control/unstall'):
                    if path.endswith('/slow'): scrub_slow.set()
                    elif path.endswith('/fast'): scrub_slow.clear()
                    elif path.endswith('/stall'): scrub_stalled.set()
                    else: scrub_stalled.clear()
                    row['status'] = 200
                    if cache_probe and path.endswith('/stall'):
                        with lock:
                            row['transfers'] = [dict(start=item.get('start'), sent=item.get('sent', 0),
                                                     status=item.get('status'))
                                                for item in events if item.get('path') == '/scrub.mp4']
                    self.send_response(200); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/missing.mp4':
                    row['status'] = 404
                    self.send_response(404); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                if path == '/redirect.mp4':
                    row['status'] = 302
                    self.send_response(302)
                    self.send_header('Location', '/redirect-target.mp4')
                    self.send_header('Content-Length', '0'); self.end_headers()
                    return
                data = (scrub_media if path == '/scrub.mp4' else media).read_bytes()
                start, end = 0, len(data)-1
                match = re.fullmatch(r'bytes=(\d+)-(\d*)', row['range'])
                if path == '/scrub.mp4' and match and int(match.group(1)) >= 8 * 1024 * 1024:
                    distant_seek_seen.set()
                    if ignore_video_range and not video_ranges_restored.is_set():
                        row['test_video_range_ignored'] = True
                        match = None
                if match and match.group(2) and ignore_text_range and distant_seek_seen.is_set():
                    row['test_text_range_ignored'] = True
                    match = None
                if match:
                    start = int(match[1]); end = min(int(match[2]) if match[2] else end, end)
                if start > end:
                    row['status'] = 416
                    self.send_response(416); self.send_header('Content-Length', '0'); self.end_headers()
                    return
                status = 206 if match else 200
                row.update(status=status, start=start, end=end)
                if path == '/scrub.mp4' and match and not match.group(2) and 0 < start < 8 * 1024 * 1024 and loop_stalled.is_set():
                    row['test_loop_stalled'] = True
                    while loop_stalled.is_set() and not stopping.is_set():
                        ready, _, _ = select.select([self.connection], [], [], .1)
                        if ready and not self.connection.recv(1, socket.MSG_PEEK):
                            row['peer_cancelled'] = True
                            return
                self.send_response(status)
                self.send_header('Content-Type', 'video/mp4')
                self.send_header('Accept-Ranges', 'bytes')
                if cache_probe and path == '/scrub.mp4':
                    if (weak_cache and not missing_validator) or text_weak.is_set() or (weak_on_seek and start >= 8 * 1024 * 1024):
                        row['test_weak_identity'] = True
                    if missing_validator:
                        row['test_missing_validator'] = True
                    if changed_cache and not test_rebind_change and start >= 8 * 1024 * 1024:
                        origin_changed.set()
                    row['test_source_version'] = 2 if changed_cache and origin_changed.is_set() else 1
                    if text_response_changed and row.get('test_text_range_ignored'):
                        row['test_text_version_changed'] = True
                    if not missing_validator:
                        self.send_header('ETag', '"session-fixture-text-v2"' if row.get('test_text_version_changed') else
                                         'W/"session-fixture"' if weak_cache or text_weak.is_set() else
                                         'W/"session-fixture-v1"' if weak_on_seek and start >= 8 * 1024 * 1024 else
                                         '"session-fixture-v2"' if changed_cache and origin_changed.is_set() else '"session-fixture-v1"')
                self.send_header('Content-Length', str(end-start+1))
                self.send_header('Connection', 'close')
                if match: self.send_header('Content-Range', f'bytes {start}-{end}/{len(data)}')
                self.end_headers()
                if path == '/scrub.mp4' and match and match.group(2) and text_stalled.is_set():
                    text_pending.set()
                    row['test_text_stalled'] = True
                    while text_stalled.is_set() and not stopping.is_set():
                        ready, _, _ = select.select([self.connection], [], [], .1)
                        if ready and not self.connection.recv(1, socket.MSG_PEEK):
                            row['peer_cancelled'] = True
                            return
                if path in ('/blocked.mp4', '/timeout.mp4'):
                    with lock: row['blocked_ready'] = True
                    deadline = time.monotonic()+(35 if path == '/timeout.mp4' else 20)
                    while not stopping.is_set() and time.monotonic() < deadline:
                        ready, _, _ = select.select([self.connection], [], [], .05)
                        if ready and not self.connection.recv(1, socket.MSG_PEEK):
                            row['peer_cancelled'] = True
                            break
                    return
                if path == '/slow.mp4': stopping.wait(1.5)
                if path == '/cut.mp4':
                    self.wfile.write(data[start:start+1024]); self.wfile.flush()
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                if path == '/scrub.mp4':
                    offset = start
                    while offset <= end and not stopping.is_set():
                        allow_test_prefix = scrub_stalled.is_set() and test_stall_prefix and start == 0 and row.get('sent', 0) < test_stall_prefix
                        if scrub_stalled.is_set() and not allow_test_prefix:
                            ready, _, _ = select.select([self.connection], [], [], .2)
                            if ready and not self.connection.recv(1, socket.MSG_PEEK):
                                row['peer_cancelled'] = True
                                break
                            continue
                        slow = scrub_slow.is_set()
                        # Keep the final accurate seek pending past five seconds on
                        # this fixture while still delivering bytes continuously.
                        count = min(8192, test_stall_prefix - row.get('sent', 0)) if allow_test_prefix else 256 if slow else 8192
                        if allow_test_prefix: row['test_stall_prefix'] = True
                        part = data[offset:min(offset+count, end+1)]
                        self.wfile.write(part); self.wfile.flush()
                        offset += len(part)
                        row['sent'] = row.get('sent', 0) + len(part)
                        if slow: row['slow_bytes'] = row.get('slow_bytes', 0) + len(part)
                        if pace_ignored_text and row.get('test_text_range_ignored'):
                            stopping.wait(.005)
                        elif slow or not (unthrottled or scrub_unthrottled.is_set()):
                            stopping.wait(.2 if slow else test_scrub_delay if test_scrub_delay is not None else .001 if fast_scrub else .04)
                else:
                    self.wfile.write(data[start:end+1]); self.wfile.flush()
            except (OSError, ssl.SSLError):
                row['peer_cancelled'] = True
            finally:
                self.close_connection = True
                row['closed_at_monotonic_ns'] = time.monotonic_ns()
                row['closed'] = True
                with lock: active.discard(self.connection)

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    server.daemon_threads = True
    if certificate:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(certificate, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_port
    finally:
        stopping.set()
        with lock:
            for connection in list(active):
                try: connection.shutdown(socket.SHUT_RDWR)
                except OSError: pass
        server.shutdown(); server.server_close(); thread.join(timeout=3)
        assert not thread.is_alive(), 'test HTTP server did not exit'


@contextmanager
def servers(adb, media, output, cache_probe=False, weak_cache=False, changed_cache=False, fast_scrub=False, weak_on_seek=False, unthrottled=False, ignore_text_range=False, pace_ignored_text=False, text_response_changed=False):
    openssl = shutil.which('openssl')
    if not openssl: raise RuntimeError('OpenSSL executable required to create isolated TLS fixtures')
    for name in ('trusted', 'untrusted'):
        command([openssl, 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2',
                 '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost',
                 '-keyout', output / (name+'.key'), '-out', output / (name+'.crt')], log=output/(name+'-certificate.log'))
    events, lock = [], Lock()
    with ExitStack() as stack:
        http = stack.enter_context(media_server(media, events, lock, cache_probe=cache_probe,
                                               weak_cache=weak_cache, changed_cache=changed_cache, fast_scrub=fast_scrub, weak_on_seek=weak_on_seek, unthrottled=unthrottled, ignore_text_range=ignore_text_range, pace_ignored_text=pace_ignored_text, text_response_changed=text_response_changed))
        tls = stack.enter_context(media_server(media, events, lock, output/'trusted.crt', output/'trusted.key'))
        bad = stack.enter_context(media_server(media, events, lock, output/'untrusted.crt', output/'untrusted.key'))
        for port in (http, tls, bad):
            command(adb+['reverse', f'tcp:{port}', f'tcp:{port}'], timeout=15)
            stack.callback(command, adb+['reverse', '--remove', f'tcp:{port}'], timeout=15)
        yield http, tls, bad, events


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--dense-text-fixture', type=Path, help='use the independently checked dense subtitle MP4 for a playback timing probe')
    parser.add_argument('--dense-text-capture', choices=('off', '8', '256'), default='off', help='test-only subtitle index capture budget')
    parser.add_argument('--dense-text-observe-partial', action='store_true', help='observe an unfinished dense index on stop without claiming completion')
    parser.add_argument('--dense-text-select', action='store_true', help='select the second subtitle track during dense playback')
    parser.add_argument('--dense-text-switch', action='store_true', help='switch sources while the dense index is unfinished')
    parser.add_argument('--dense-text-early-seek', action='store_true', help='seek while the dense subtitle index is still incomplete')
    parser.add_argument('--dense-text-long-restore', action='store_true', help='restore a spanning cue after the dense index completes')
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT/'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--reuse-device-fixtures', action='store_true', help='reuse only hash-matching local device fixtures')
    parser.add_argument('--trace-controls', action='store_true', help='isolated test-process diagnostics, never SDK logging defaults')
    parser.add_argument('--probe-buffer', action='store_true', help='inspect real GStreamer buffering time queries')
    parser.add_argument('--scrub-only', action='store_true', help='exercise slow latest-target wait and replacement')
    parser.add_argument('--loop-control', action='store_true', help='compare network loop without cache')
    parser.add_argument('--loop-rate-control', action='store_true', help='compare 2x-to-1x loop transition without cache')
    parser.add_argument('--trace-queue', action='store_true', help='test-process-only queue2 diagnostics')
    parser.add_argument('--trace-demux-late', action='store_true', help='enable demux diagnostics after initial index')
    parser.add_argument('--fast-loop', action='store_true', help='use a faster controlled source for an additional loop comparison')
    parser.add_argument('--cache-probe', action='store_true', help='enable isolated SDK cache integration probe')
    parser.add_argument('--cache-index-probe', action='store_true', help='also observe production demux index in SDK playback')
    parser.add_argument('--cache-index-evict', action='store_true', help='verify displayed ranges follow actual cache eviction')
    parser.add_argument('--cache-index-interrupt', choices=('stop', 'load'), help='stop or replace source during index work')
    parser.add_argument('--cache-index-fallback', action='store_true', help='verify cached ranges are withdrawn when the source changes')
    parser.add_argument('--cache-index-open-fixture', type=Path, help='20-second open-GOP H.264/AAC fixture for access-point verification')
    parser.add_argument('--cache-index-unsupported-fixture', type=Path, help='20-second 44.1 kHz AAC fixture for unknown-range verification')
    parser.add_argument('--cache-index-unwatched', action='store_true', help='verify cached access points before seeking or playing them')
    parser.add_argument('--cache-index-fast', action='store_true', help='exercise cached access with a faster controlled source')
    parser.add_argument('--cache-index-overflow', action='store_true', help='hold the scanner until its bounded queue fills, then stop')
    parser.add_argument('--cache-index-overflow-resume', action='store_true', help='resume the full scanner and verify a new seek before stopping')
    parser.add_argument('--cache-index-no-backfill', action='store_true', help='negative control for the overflow resume test')
    parser.add_argument('--cache-index-overflow-fallback', action='store_true', help='verify cached seek when optional backfill is unavailable')
    parser.add_argument('--cache-origin-changed', action='store_true', help='verify changed origin stops and requires reopening')
    parser.add_argument('--cache-origin-changed-playing', action='store_true', help='exercise changed origin while playing')
    parser.add_argument('--cache-audio-fallback', action='store_true', help='verify recovery after selecting a second audio track')
    parser.add_argument('--cache-audio-fixture-control', action='store_true', help='use the same two-track fixture with the default track for a fallback control')
    parser.add_argument('--cache-audio-control-fast', action='store_true', help='run the default-track fixture control with the fast controlled source')
    parser.add_argument('--cache-audio-fast', action='store_true', help='repeat audio fallback with a fast controlled source')
    parser.add_argument('--cache-audio-after-seek', action='store_true', help='diagnostic: restore the second track after fallback seek completes')
    parser.add_argument('--cache-audio-slow-wait', action='store_true', help='separate slow-source recovery check with continued network progress')
    parser.add_argument('--cache-audio-interrupt', choices=('play-rate-pause', 'play-rate-stop', 'play-rate-load'), help='inject a lifecycle command during second-track fallback')
    parser.add_argument('--cache-external-subtitle-fallback', action='store_true', help='exercise selected external subtitles during fallback')
    parser.add_argument('--cache-embedded-subtitle-fallback', action='store_true', help='exercise selected embedded subtitles during fallback')
    parser.add_argument('--cache-embedded-reselect-control', action='store_true', help='diagnose manual subtitle reselection after fallback')
    parser.add_argument('--cache-embedded-reselect-before-seek', action='store_true', help='diagnose subtitle reselection before the post-fallback seek')
    parser.add_argument('--cache-embedded-reset-graph', action='store_true', help='diagnose releasing subtitle graph bindings after READY')
    parser.add_argument('--cache-embedded-no-fault-control', action='store_true', help='validate the same embedded subtitle fixture without injecting a fault')
    parser.add_argument('--cache-embedded-no-cache-control', action='store_true', help='compare the same subtitle seeks with ordinary HTTP and no session cache')
    parser.add_argument('--cache-embedded-long-cue', action='store_true', help='check a long subtitle spanning a distant ordinary HTTP seek')
    parser.add_argument('--diagnostic-text-index-capture', action='store_true', help='compare selected track with captured production demux text index')
    parser.add_argument('--diagnostic-text-origin', action='store_true', help='observe actual source HTTP identity')
    parser.add_argument('--diagnostic-text-restore', action='store_true', help='test isolated selected-cue restoration')
    parser.add_argument('--diagnostic-sparse-text-seek', action='store_true', help='enable candidate sparse-text seek in debug native test process')
    parser.add_argument('--diagnostic-bounded-sparse', action='store_true', help='apply the test-only sparse-text backtrack limit')
    parser.add_argument('--diagnostic-placeholder-gap', action='store_true', help='diagnose suppressing tagged qtdemux placeholder GAP events')
    parser.add_argument('--bounded-sparse-control', action='store_true', help='probe a bounded sparse-text seek without independent seek-time restoration')
    parser.add_argument('--bounded-sparse-scrub', action='store_true', help='use final scrub preroll with bounded sparse seek')
    parser.add_argument('--bounded-sparse-drop-gap', action='store_true', help='diagnose whether subtitle GAP consumes paused preroll')
    parser.add_argument('--bounded-sparse-weak-after-selection', action='store_true', help='switch to weak ETag before the bounded seek')
    parser.add_argument('--bounded-sparse-next-cue', action='store_true', help='verify later subtitle after a weak-origin distant seek')
    parser.add_argument('--diagnostic-text-status', action='store_true', help='probe temporary unknown-subtitle status around the weak-origin seek')
    parser.add_argument('--diagnostic-blank-status', action='store_true', help='verify an actual empty tx3g sample resolves subtitle status')
    parser.add_argument('--diagnostic-chunked-text', action='store_true', help='use incremental text index capture in this isolated test')
    parser.add_argument('--baseline-weak-next', action='store_true', help='verify next weak-origin subtitle with the original demux seek and GAP behavior')
    parser.add_argument('--baseline-strong-restore', action='store_true', help='restore strong-origin subtitles with the original demux seek and GAP behavior')
    parser.add_argument('--baseline-no-sparse-text-seek', action='store_true', help='compare long-cue behavior without the candidate demux seek')
    parser.add_argument('--long-cue-unthrottled-control', action='store_true', help='compare long-cue playback without server pacing')
    parser.add_argument('--observe-late-playing', action='store_true', help='observe slow playback after the original deadline without changing the failure')
    parser.add_argument('--long-cue-video-control', action='store_true', help='compare only video seek on the long-cue fixture')
    parser.add_argument('--long-cue-selection-control', action='store_true', help='observe the second long cue after initial selection')
    parser.add_argument('--long-cue-after-seek', action='store_true', help='verify the selected long cue after seeking from a gap')
    parser.add_argument('--long-cue-direct-seek', action='store_true', help='use normal accurate seek for the long-cue check')
    parser.add_argument('--long-cue-playing-seek', action='store_true', help='keep playback running throughout direct seeks')
    parser.add_argument('--long-cue-blocked-cancel', action='store_true', help='stop while the independent text response is stalled')
    parser.add_argument('--formal-text', choices=('strong', 'weak', 'baseline'), help='verify production subtitle recovery or selection baseline')
    parser.add_argument('--formal-interrupt', choices=('stop', 'load', 'release', 'seek', 'rejected'), help='exercise a blocked production subtitle request')
    parser.add_argument('--formal-fallback', action='store_true', help='use production subtitle recovery with an injected cache failure')
    parser.add_argument('--formal-fallback-weak', action='store_true', help='verify weak identity after an injected cache failure')
    parser.add_argument('--long-cue-blocked-load', action='store_true', help='replace source while the independent text response is stalled')
    parser.add_argument('--long-cue-blocked-release', action='store_true', help='release while the independent text response is stalled')
    parser.add_argument('--long-cue-rejected-selection', action='store_true', help='keep a pending cue when an invalid subtitle selection is rejected')
    parser.add_argument('--long-cue-blocked-replace', action='store_true', help='replace a seek while its text response is stalled')
    parser.add_argument('--long-cue-origin-invalidated', action='store_true', help='invalidate the observed origin while a text response is stalled')
    parser.add_argument('--long-cue-surface-detach', action='store_true', help='detach the output while a text response is stalled')
    parser.add_argument('--long-cue-surface-weak', action='store_true', help='switch the origin to weak identity before reattaching output')
    parser.add_argument('--long-cue-surface-next', action='store_true', help='verify current and later subtitles after strong-identity reattachment')
    parser.add_argument('--surface-rejected-seek', action='store_true', help='verify a rejected seek while detached does not cancel subtitle restoration')
    parser.add_argument('--surface-track-unconfirmed', action='store_true', help='hold track confirmation after output reattachment')
    parser.add_argument('--surface-at-start', action='store_true', help='reattach at zero and verify the selected subtitle track')
    parser.add_argument('--surface-external', action='store_true', help='reattach with an external subtitle selected')
    parser.add_argument('--surface-external-control', action='store_true', help='compare external reattachment without text recovery diagnostics')
    parser.add_argument('--external-actual-frame', action='store_true', help='check external subtitle against the actual reattached frame without asserting exact frame retention')
    parser.add_argument('--observe-late-surface', action='store_true', help='observe output after the original surface deadline without changing the failure')
    parser.add_argument('--surface-default-selector', action='store_true', help='use the normal selector activation for the surface scenario')
    parser.add_argument('--long-cue-short-before', action='store_true', help='also verify a short cue and the following gap')
    parser.add_argument('--long-cue-stable-origin', action='store_true', help='keep the long-cue source strong ETag across seeks')
    parser.add_argument('--long-cue-weak-origin-control', action='store_true', help='verify weak identity never restores a stale text sample')
    parser.add_argument('--long-cue-text-range-ignored', action='store_true', help='make the server ignore only bounded text Range requests')
    parser.add_argument('--pace-ignored-text', action='store_true', help='pace ignored text responses to observe connection cancellation')
    parser.add_argument('--text-response-changed', action='store_true', help='change only the independent text response ETag')
    parser.add_argument('--diagnostic-text-scrub-restore', action='store_true', help='enable experimental text restoration after final scrub preroll')
    parser.add_argument('--diagnostic-text-direct-restore', action='store_true', help='enable experimental text restoration after confirmed direct-seek frame')
    parser.add_argument('--diagnostic-text-linear', action='store_true', help='test bounded sequential text reading when Range is ignored')
    parser.add_argument('--long-cue-fallback', action='store_true', help='observe current long cue across an injected cache failure')
    parser.add_argument('--cache-embedded-second-track', action='store_true', help='select the second embedded track before fallback')
    parser.add_argument('--trace-subtitle-selector', action='store_true', help='trace selector decisions in this isolated process')
    parser.add_argument('--subtitle-thread-trace-library', type=Path, help='test-only thread sampler for subtitle selection timeout')
    parser.add_argument('--trace-subtitle-cache', action='store_true', help='trace text cache ownership without verbose selector logs')
    parser.add_argument('--diagnostic-text-switch-gate', action='store_true', help='test a scoped subtitle cutover gate')
    parser.add_argument('--diagnostic-text-force-activation', action='store_true', help='test asynchronous sparse text activation')
    parser.add_argument('--cache-recording-fallback', action='store_true', help='exercise active output recording during cache fallback')
    parser.add_argument('--cache-recording-close-control', action='store_true', help='finish recording before the cache fault as a GL lifetime control')
    parser.add_argument('--cache-recording-hold-control', action='store_true', help='drop recording frame references before cache fault as a diagnostic control')
    parser.add_argument('--cache-recording-rebind-control', action='store_true', help='diagnose reattaching recording graphics after dropping old frames')
    parser.add_argument('--cache-recording-auto-handoff', action='store_true', help='diagnose automatic recording graphics handoff during cache recovery')
    parser.add_argument('--cache-recording-interrupt', choices=('pause', 'stop', 'load', 'cancel-recording'), help='interrupt automatic recording handoff after old frames are released')
    parser.add_argument('--cache-fallback-initial', action='store_true', help='probe SDK recovery for a weak validator')
    parser.add_argument('--cache-fallback-mid', action='store_true', help='probe SDK recovery during a scrub')
    parser.add_argument('--cache-fallback-latest', action='store_true', help='replace the scrub target during SDK recovery')
    parser.add_argument('--cache-interrupt', choices=('cancel', 'stop', 'load', 'play-rate-stop', 'play-rate-load', 'play-rate-pause', 'release', 'surface', 'seek', 'seek-replace', 'seek-play', 'seek-pause', 'seek-playing', 'play-fail', 'play-after-seek-fail', 'loop-fail', 'loop-fail-2x', 'loop-rate-replace', 'loop-seek', 'loop-seek-late'), help='exercise gated cache recovery')
    args = parser.parse_args()
    if args.formal_fallback_weak:
        args.formal_fallback = True
    if args.formal_fallback:
        args.long_cue_fallback = args.long_cue_unthrottled_control = args.baseline_no_sparse_text_seek = True
    if args.formal_interrupt and args.formal_text != 'strong':
        parser.error('--formal-interrupt requires --formal-text strong')
    if args.formal_text:
        args.long_cue_direct_seek = args.long_cue_short_before = args.long_cue_stable_origin = True
        args.baseline_no_sparse_text_seek = args.cache_embedded_no_cache_control = True
        args.long_cue_unthrottled_control = True
    if args.dense_text_capture != 'off' and not args.dense_text_fixture:
        parser.error('--dense-text-capture requires --dense-text-fixture')
    if args.dense_text_observe_partial and (not args.dense_text_fixture or args.dense_text_capture == 'off'):
        parser.error('--dense-text-observe-partial requires a dense fixture and enabled capture')
    if args.dense_text_select and not args.dense_text_fixture:
        parser.error('--dense-text-select requires --dense-text-fixture')
    if args.dense_text_switch and (not args.dense_text_observe_partial or not args.dense_text_select or args.dense_text_capture != '8'):
        parser.error('--dense-text-switch requires selected subtitles and the 8-sample partial observation')
    if args.dense_text_early_seek and (not args.dense_text_observe_partial or not args.dense_text_select or
                                      args.dense_text_capture != '8' or args.dense_text_switch):
        parser.error('--dense-text-early-seek requires the selected 8-sample partial probe without source switch')
    if args.dense_text_long_restore and (not args.dense_text_fixture or not args.dense_text_select or
                                         args.dense_text_capture != '8' or args.dense_text_observe_partial or
                                         args.dense_text_early_seek or args.dense_text_switch):
        parser.error('--dense-text-long-restore requires selected subtitles and an 8-sample full index probe')
    if args.dense_text_fixture and (args.scrub_only or args.cache_probe or args.cache_fallback_initial or
                                    args.cache_fallback_mid or args.cache_fallback_latest or args.cache_interrupt or
                                    args.cache_embedded_subtitle_fallback):
        parser.error('--dense-text-fixture is a separate playback timing probe')
    if sum((args.diagnostic_blank_status, args.long_cue_origin_invalidated,
            args.long_cue_surface_detach, args.long_cue_surface_weak, args.long_cue_surface_next,
            args.surface_track_unconfirmed, args.surface_at_start, args.surface_external, args.surface_external_control)) > 1:
        parser.error('select only one focused subtitle recovery scenario')
    if args.diagnostic_blank_status:
        if args.baseline_weak_next or args.bounded_sparse_next_cue:
            parser.error('--diagnostic-blank-status requires a stable strong identity')
        args.baseline_strong_restore = args.diagnostic_text_status = True
    if args.long_cue_origin_invalidated:
        args.baseline_strong_restore = args.diagnostic_text_status = True
    if args.long_cue_surface_weak:
        args.long_cue_surface_detach = args.diagnostic_text_status = True
    if args.surface_track_unconfirmed:
        args.long_cue_surface_detach = args.diagnostic_text_status = True
    if args.surface_external_control:
        args.surface_external = True
    if args.external_actual_frame and not args.surface_external:
        parser.error('--external-actual-frame requires an external subtitle surface scenario')
    if args.surface_at_start or args.surface_external:
        args.baseline_strong_restore = True
    if args.surface_rejected_seek:
        args.long_cue_surface_detach = True
    if args.long_cue_surface_next:
        args.long_cue_surface_detach = True
    if args.long_cue_surface_detach:
        args.baseline_strong_restore = True
    if args.baseline_weak_next:
        args.long_cue_direct_seek = args.long_cue_short_before = args.long_cue_stable_origin = True
        args.diagnostic_text_restore = args.diagnostic_text_direct_restore = True
        args.bounded_sparse_weak_after_selection = args.baseline_no_sparse_text_seek = True
    if args.baseline_strong_restore:
        args.long_cue_direct_seek = args.long_cue_short_before = args.long_cue_stable_origin = True
        args.diagnostic_text_restore = args.diagnostic_text_direct_restore = args.baseline_no_sparse_text_seek = True
    if args.diagnostic_chunked_text:
        args.diagnostic_text_index_capture = True
    if args.diagnostic_text_status:
        if not (args.bounded_sparse_next_cue or args.baseline_weak_next or args.diagnostic_blank_status or args.long_cue_origin_invalidated or args.long_cue_surface_weak or args.surface_track_unconfirmed):
            parser.error('--diagnostic-text-status requires a weak-origin next-cue or blank-status scenario')
        args.diagnostic_text_direct_restore = True
    if args.bounded_sparse_next_cue:
        args.bounded_sparse_control = args.bounded_sparse_drop_gap = args.bounded_sparse_weak_after_selection = True
    if args.bounded_sparse_drop_gap and not args.bounded_sparse_control:
        parser.error('--bounded-sparse-drop-gap requires --bounded-sparse-control')
    if args.bounded_sparse_scrub and not args.bounded_sparse_control:
        parser.error('--bounded-sparse-scrub requires --bounded-sparse-control')
    if args.bounded_sparse_weak_after_selection and not (args.baseline_weak_next or args.bounded_sparse_control and args.bounded_sparse_drop_gap):
        parser.error('--bounded-sparse-weak-after-selection requires bounded seek and GAP control')
    if args.bounded_sparse_control:
        if args.baseline_no_sparse_text_seek:
            parser.error('--bounded-sparse-control requires sparse seek')
        if args.bounded_sparse_scrub:
            args.long_cue_after_seek = args.diagnostic_text_scrub_restore = True
        else:
            args.long_cue_direct_seek = True
        args.long_cue_short_before = args.long_cue_stable_origin = True
        args.diagnostic_text_restore = True
        args.diagnostic_bounded_sparse = True
    if args.bounded_sparse_drop_gap:
        args.diagnostic_placeholder_gap = True
    if args.diagnostic_bounded_sparse and args.baseline_no_sparse_text_seek:
        parser.error('--diagnostic-bounded-sparse requires sparse seek')
    if args.diagnostic_bounded_sparse:
        args.diagnostic_sparse_text_seek = True
    if args.long_cue_rejected_selection or args.long_cue_blocked_replace: args.long_cue_direct_seek = True
    if args.long_cue_blocked_cancel or args.long_cue_blocked_load or args.long_cue_blocked_release: args.long_cue_direct_seek = True
    if args.long_cue_playing_seek: args.long_cue_direct_seek = True
    if args.long_cue_direct_seek: args.long_cue_after_seek = True
    if args.long_cue_after_seek:
        args.cache_embedded_long_cue = args.cache_embedded_second_track = args.long_cue_selection_control = True
    if args.long_cue_stable_origin and not args.long_cue_after_seek:
        parser.error('--long-cue-stable-origin requires --long-cue-after-seek')
    if args.long_cue_short_before and not (args.long_cue_after_seek and args.long_cue_stable_origin):
        parser.error('--long-cue-short-before requires --long-cue-after-seek and --long-cue-stable-origin')
    if args.long_cue_weak_origin_control and (not args.long_cue_after_seek or args.long_cue_stable_origin or not args.diagnostic_text_restore):
        parser.error('--long-cue-weak-origin-control requires text restoration and a weak long-cue seek')
    if args.long_cue_text_range_ignored and not (args.long_cue_after_seek and args.long_cue_stable_origin and args.diagnostic_text_restore):
        parser.error('--long-cue-text-range-ignored requires text restoration and a stable long-cue seek')
    if args.pace_ignored_text and not args.long_cue_text_range_ignored:
        parser.error('--pace-ignored-text requires --long-cue-text-range-ignored')
    if args.text_response_changed and not (args.long_cue_text_range_ignored and args.diagnostic_text_linear):
        parser.error('--text-response-changed requires an ignored text range and linear fallback')
    if args.diagnostic_text_linear and not args.long_cue_text_range_ignored:
        parser.error('--diagnostic-text-linear requires --long-cue-text-range-ignored')
    if args.diagnostic_text_scrub_restore and not (args.long_cue_after_seek and args.diagnostic_text_restore):
        parser.error('--diagnostic-text-scrub-restore requires --long-cue-after-seek and --diagnostic-text-restore')
    if args.diagnostic_text_direct_restore and not (args.long_cue_direct_seek and args.diagnostic_text_restore):
        parser.error('--diagnostic-text-direct-restore requires --long-cue-direct-seek and --diagnostic-text-restore')
    if args.long_cue_blocked_cancel and not (args.long_cue_stable_origin and args.diagnostic_text_direct_restore):
        parser.error('--long-cue-blocked-cancel requires a stable origin and direct text restoration')
    if args.long_cue_blocked_load and not (args.long_cue_stable_origin and args.diagnostic_text_direct_restore):
        parser.error('--long-cue-blocked-load requires a stable origin and direct text restoration')
    if args.long_cue_blocked_release and not (args.long_cue_stable_origin and args.diagnostic_text_direct_restore):
        parser.error('--long-cue-blocked-release requires a stable origin and direct text restoration')
    if args.long_cue_rejected_selection and not (args.long_cue_stable_origin and args.diagnostic_text_direct_restore):
        parser.error('--long-cue-rejected-selection requires a stable origin and direct text restoration')
    if args.long_cue_blocked_replace and not (args.long_cue_stable_origin and args.diagnostic_text_direct_restore):
        parser.error('--long-cue-blocked-replace requires a stable origin and direct text restoration')
    if args.long_cue_fallback:
        args.cache_embedded_long_cue = args.cache_embedded_second_track = args.cache_embedded_reset_graph = True
    if args.diagnostic_text_restore:
        if not (args.long_cue_selection_control or args.long_cue_fallback):
            parser.error('--diagnostic-text-restore requires a long-cue selection or fallback control')
        args.diagnostic_text_index_capture = args.diagnostic_text_origin = args.diagnostic_text_force_activation = True
    if args.surface_external_control:
        args.diagnostic_text_restore = args.diagnostic_text_direct_restore = False
        args.diagnostic_text_index_capture = args.diagnostic_text_origin = args.diagnostic_text_force_activation = False
    if args.surface_default_selector:
        if not (args.long_cue_surface_detach or args.surface_at_start or args.surface_external):
            parser.error('--surface-default-selector requires a surface scenario')
        args.diagnostic_text_force_activation = False
    if args.long_cue_selection_control and (not args.cache_embedded_long_cue or not args.cache_embedded_second_track or args.long_cue_video_control):
        parser.error('--long-cue-selection-control requires the second long-cue track without video-only control')
    if args.diagnostic_text_index_capture and not args.cache_embedded_long_cue:
        parser.error('--diagnostic-text-index-capture requires --cache-embedded-long-cue')
    if args.diagnostic_text_origin and not args.cache_embedded_long_cue:
        parser.error('--diagnostic-text-origin requires --cache-embedded-long-cue')
    if args.long_cue_unthrottled_control and not args.cache_embedded_long_cue:
        parser.error('--long-cue-unthrottled-control requires --cache-embedded-long-cue')
    if args.long_cue_video_control and not (args.cache_embedded_long_cue and args.baseline_no_sparse_text_seek):
        parser.error('--long-cue-video-control requires the long-cue baseline')
    if args.cache_embedded_long_cue and not args.long_cue_fallback:
        args.cache_embedded_no_cache_control = True
    if args.cache_embedded_second_track:
        args.cache_embedded_subtitle_fallback = True
    if args.cache_embedded_no_cache_control:
        args.cache_embedded_no_fault_control = True
    if args.cache_embedded_reselect_before_seek:
        args.cache_embedded_reselect_control = True
    if args.cache_embedded_no_fault_control:
        args.cache_embedded_subtitle_fallback = True
    if args.cache_embedded_reset_graph:
        args.cache_embedded_subtitle_fallback = True
    if args.cache_embedded_reselect_control:
        args.cache_embedded_subtitle_fallback = True
    if args.cache_embedded_subtitle_fallback:
        if args.baseline_no_sparse_text_seek and not args.cache_embedded_long_cue:
            parser.error('--baseline-no-sparse-text-seek requires --cache-embedded-long-cue')
        args.diagnostic_sparse_text_seek = not args.baseline_no_sparse_text_seek
        if args.cache_interrupt or args.cache_external_subtitle_fallback or args.cache_recording_fallback or args.cache_audio_fallback or args.cache_audio_after_seek or args.cache_audio_fast or args.cache_audio_interrupt:
            parser.error('--cache-embedded-subtitle-fallback selects its own scenario')
        args.cache_interrupt = 'play-fail'
    if args.cache_recording_interrupt:
        args.cache_recording_auto_handoff = True
    if sum((args.cache_recording_close_control, args.cache_recording_hold_control, args.cache_recording_rebind_control, args.cache_recording_auto_handoff)) > 1:
        parser.error('select one recording control')
    if args.cache_recording_close_control or args.cache_recording_hold_control or args.cache_recording_rebind_control or args.cache_recording_auto_handoff:
        args.cache_recording_fallback = True
    if args.cache_recording_fallback:
        if args.cache_interrupt or args.cache_external_subtitle_fallback or args.cache_audio_fallback or args.cache_audio_after_seek or args.cache_audio_slow_wait or args.cache_audio_fast or args.cache_audio_interrupt:
            parser.error('--cache-recording-fallback selects its own scenario')
        args.cache_interrupt = 'play-fail'
    if args.cache_external_subtitle_fallback:
        if args.cache_interrupt or args.cache_audio_fallback or args.cache_audio_after_seek or args.cache_audio_slow_wait or args.cache_audio_fast or args.cache_audio_interrupt:
            parser.error('--cache-external-subtitle-fallback selects its own scenario')
        args.cache_interrupt = 'play-fail'
    if args.cache_audio_slow_wait:
        if args.cache_audio_fast or args.cache_audio_interrupt:
            parser.error('--cache-audio-slow-wait requires the ordinary slow play-fail scenario')
        args.cache_audio_after_seek = True
    if args.cache_audio_interrupt:
        if args.cache_interrupt:
            parser.error('--cache-audio-interrupt selects its own interruption scenario')
        args.cache_interrupt = args.cache_audio_interrupt
        args.cache_audio_fallback = True
    if args.cache_audio_after_seek:
        args.cache_audio_fallback = True
    if args.cache_audio_fast:
        args.cache_audio_fallback = True
    if args.cache_audio_control_fast:
        args.cache_audio_fixture_control = True
    if args.cache_audio_fixture_control:
        if args.cache_audio_fallback or args.cache_interrupt:
            parser.error('--cache-audio-fixture-control selects its own default-track injection scenario')
        args.cache_interrupt = 'play-fail'
    if args.cache_audio_fallback:
        if args.cache_interrupt and not args.cache_audio_interrupt:
            parser.error('--cache-audio-fallback selects its own injection scenario')
        if not args.cache_interrupt:
            args.cache_interrupt = 'play-fail'
    if args.cache_index_overflow_fallback:
        args.cache_index_overflow_resume = True
        args.cache_index_no_backfill = True
    if args.cache_origin_changed_playing:
        args.cache_origin_changed = True
    if args.cache_origin_changed:
        args.cache_index_probe = True
    if args.cache_index_overflow_resume:
        if args.cache_index_fast or args.cache_index_open_fixture or args.cache_index_unsupported_fixture or args.cache_index_evict:
            parser.error('--cache-index-overflow-resume requires the ordinary controlled source and cache budget')
        args.cache_index_overflow = True
    if args.cache_index_no_backfill and not args.cache_index_overflow_resume:
        parser.error('--cache-index-no-backfill requires --cache-index-overflow-resume')
    if args.cache_index_overflow:
        args.cache_index_interrupt = 'stop'
        args.cache_index_unwatched = True
    if args.cache_index_fast:
        args.cache_index_unwatched = True
    if args.cache_index_open_fixture and args.cache_index_unsupported_fixture:
        parser.error('select one explicit cache fixture')
    if args.cache_index_open_fixture or args.cache_index_unsupported_fixture or args.cache_index_unwatched:
        args.cache_index_probe = True
    if args.cache_index_fallback:
        args.cache_fallback_mid = True
    if args.cache_index_interrupt:
        args.cache_index_probe = True
    if args.cache_index_evict:
        args.cache_index_probe = True
    if args.cache_index_probe:
        args.cache_probe = True
    if args.loop_rate_control:
        args.loop_control = True
    if args.fast_loop and not (args.loop_control or args.cache_interrupt in ('loop-fail', 'loop-fail-2x', 'loop-rate-replace', 'loop-seek', 'loop-seek-late')):
        parser.error('--fast-loop requires an explicit loop scenario')
    if args.trace_demux_late and not args.loop_control:
        parser.error('--trace-demux-late requires --loop-control')
    if args.loop_control:
        args.scrub_only = True
    if args.cache_interrupt:
        args.cache_fallback_latest = True
    if sum((args.scrub_only, args.cache_probe, args.cache_fallback_initial, args.cache_fallback_mid, args.cache_fallback_latest)) > 1:
        parser.error('select only one focused network scenario')
    output = ROOT/'build/verification/network-playback'/(time.strftime('%Y%m%d-%H%M%S')+'-'+uuid.uuid4().hex[:8])
    output.mkdir(parents=True)
    print('verification_directory='+str(output), flush=True)
    generate(ROOT/'build/local-playback-test/fixtures')
    media = ROOT/'build/local-playback-test/fixtures/h264.mp4'
    if args.dense_text_fixture:
        expected_dense = ('98cfe0e421e29c7a37d9ab697d355cca71c71a103f83a446941eccdeba3d8842' if args.dense_text_long_restore else
                          'e12aa82d6037aa7c34893f8f0b23e1bb7db2b6c221c29b7afa886ab7789b40f9')
        if digest(args.dense_text_fixture) != expected_dense:
            raise ValueError('dense text timing probe requires the independently checked fixture')
        fixture_dir = output / 'dense-text-fixture'
        fixture_dir.mkdir()
        shutil.copyfile(media, fixture_dir / 'h264.mp4')
        shutil.copyfile(args.dense_text_fixture, fixture_dir / 'long-supported.mp4')
        media = fixture_dir / 'h264.mp4'
    explicit_fixture = args.cache_index_open_fixture or args.cache_index_unsupported_fixture
    if explicit_fixture:
        expected = ('a9b4607e9a6f66e2a133ab0c6e54430293f09c83dc7f8860db1123c93266114e'
                    if args.cache_index_open_fixture else 'a3a679e22b9f323501af977ccb7ae2ce6d670c691686c6552a639337b7a2bf73')
        if digest(explicit_fixture) != expected:
            raise ValueError('test requires the corresponding independently checked 20-second fixture')
        fixture_dir = output / 'open-gop-fixture'
        fixture_dir.mkdir()
        shutil.copyfile(media, fixture_dir / 'h264.mp4')
        shutil.copyfile(explicit_fixture, fixture_dir / 'long-supported.mp4')
        media = fixture_dir / 'h264.mp4'
    if args.cache_audio_fallback or args.cache_audio_fixture_control:
        fixture_dir = output / 'multi-audio-fixture'
        fixture_dir.mkdir()
        shutil.copyfile(media, fixture_dir / 'h264.mp4')
        command(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-nostdin', '-i', media.parent / 'long-supported.mp4',
                 '-f', 'lavfi', '-i', 'sine=frequency=880:sample_rate=48000:duration=600',
                 '-map', '0:v:0', '-map', '0:a:0', '-map', '1:a:0', '-c:v', 'copy', '-c:a:0', 'copy',
                 '-c:a:1', 'aac', '-b:a:1', '96k', '-ac:a:1', '2', '-t', '600',
                 '-metadata:s:a:0', 'title=First', '-metadata:s:a:1', 'title=Second',
                 '-movflags', '+faststart', fixture_dir / 'long-supported.mp4'], timeout=90)
        media = fixture_dir / 'h264.mp4'
    if args.cache_embedded_subtitle_fallback:
        fixture_dir = output / 'embedded-subtitle-fixture'
        fixture_dir.mkdir()
        shutil.copyfile(media, fixture_dir / 'h264.mp4')
        first = fixture_dir / 'first.srt'
        second = fixture_dir / 'second.srt'
        def subtitle_fixture(label):
            if args.cache_embedded_long_cue:
                if args.formal_fallback_weak:
                    return f'1\n00:00:03,000 --> 00:00:05,000\n{label} short\n\n2\n00:00:08,000 --> 00:00:15,000\n{label} long\n\n3\n00:00:16,000 --> 00:00:26,000\n{label} next\n'
                if args.bounded_sparse_next_cue or args.baseline_weak_next or args.long_cue_surface_weak or args.long_cue_surface_next or args.formal_text == 'weak':
                    return f'1\n00:00:03,000 --> 00:00:05,000\n{label} short\n\n2\n00:00:08,000 --> 00:03:44,000\n{label} long\n\n3\n00:03:45,000 --> 00:03:55,000\n{label} next\n'
                if args.long_cue_short_before:
                    return f'1\n00:00:03,000 --> 00:00:05,000\n{label} short\n\n2\n00:00:08,000 --> 00:10:00,000\n{label} long\n'
                return f'1\n00:00:08,000 --> 00:10:00,000\n{label} long\n'
            def stamp(seconds):
                return f'{seconds // 3600:02}:{seconds // 60 % 60:02}:{seconds % 60:02},000'
            cues = [(8, 15, f'{label} before'), (15, 20, f'{label} after')]
            cues += [(start, min(start + 5, 600), f'{label} later') for start in range(20, 600, 5)]
            return '\n\n'.join(f'{index}\n{stamp(start)} --> {stamp(end)}\n{text}'
                              for index, (start, end, text) in enumerate(cues, 1)) + '\n'
        first.write_text(subtitle_fixture('First'), encoding='utf-8')
        second.write_text(subtitle_fixture('Second'), encoding='utf-8')
        command(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-nostdin', '-i', media.parent / 'long-supported.mp4',
                 '-i', first, '-i', second, '-map', '0:v:0', '-map', '0:a:0', '-map', '1:s:0', '-map', '2:s:0',
                 '-c:v', 'copy', '-c:a', 'copy', '-c:s', 'mov_text', '-movflags', '+faststart',
                 fixture_dir / 'long-supported.mp4'], timeout=90)
        media = fixture_dir / 'h264.mp4'
    text_expected = None
    blank_offset = None
    if args.dense_text_long_restore:
        movie = media.parent / 'long-supported.mp4'
        probe = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 's:1', '-read_intervals',
            '00:03:40%+0.1', '-show_entries', 'packet=pts_time,duration_time,pos,size', '-of', 'json', str(movie)],
            check=True, capture_output=True, text=True, encoding='utf-8')
        samples = [p for p in json.loads(probe.stdout)['packets']
                   if float(p['pts_time']) <= 220 < float(p['pts_time']) + float(p['duration_time'])]
        if len(samples) != 1 or float(samples[0]['pts_time']) != 8 or float(samples[0]['duration_time']) != 492:
            raise ValueError('expected one independently checked spanning subtitle at 220 seconds')
        text_expected = {'total': movie.stat().st_size, 'offset': int(samples[0]['pos']), 'size': int(samples[0]['size'])}
        write_json(output / 'dense-long-text-reference.json', text_expected)
    if args.long_cue_short_before:
        movie = media.parent / 'long-supported.mp4'
        probe = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 's:1', '-show_packets',
            '-show_entries', 'packet=pts_time,duration_time,pos,size', '-of', 'json', str(movie)],
            check=True, capture_output=True, text=True, encoding='utf-8')
        packets = json.loads(probe.stdout)['packets']
        if args.diagnostic_blank_status:
            blank = [p for p in packets if float(p['pts_time']) <= 6 < float(p['pts_time']) + float(p['duration_time'])]
            if len(blank) != 1 or int(blank[0]['size']) != 2:
                raise ValueError('expected one two-byte tx3g empty sample at 6 seconds')
            blank_offset = int(blank[0]['pos'])
            with movie.open('rb') as source:
                source.seek(blank_offset)
                if source.read(2) != b'\x00\x00':
                    raise ValueError('expected a zero-length tx3g text payload at 6 seconds')
        matches = [p for p in packets if float(p['pts_time']) <= 220 < float(p['pts_time']) + float(p['duration_time'])]
        if len(matches) != 1: raise ValueError('expected one second-track subtitle sample at 220 seconds')
        text_expected = {'total': movie.stat().st_size, 'offset': int(matches[0]['pos']), 'size': int(matches[0]['size'])}
        if args.bounded_sparse_control:
            short_probe = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 's', '-show_packets',
                '-show_entries', 'packet=pts_time,duration_time,pos', '-of', 'json', str(movie)],
                check=True, capture_output=True, text=True, encoding='utf-8')
            short = [int(p['pos']) for p in json.loads(short_probe.stdout)['packets']
                     if float(p['pts_time']) <= 4 < float(p['pts_time']) + float(p['duration_time'])]
            if len(short) != 2: raise ValueError('expected two subtitle samples at 4 seconds')
            text_expected['short_start'] = min(short)
        write_json(output / 'text-reference.json', text_expected)
    adb = ['adb', '-s', args.device]
    summary = dict(artifact=str(args.artifact.resolve()), artifact_sha256=digest(args.artifact), fixture_sha256=digest(media),
                   trust_scope='isolated shell ART scratch store only; public Android policy tested separately')
    if args.scrub_only or args.cache_probe or args.cache_fallback_initial or args.cache_fallback_mid or args.cache_fallback_latest or args.dense_text_fixture:
        summary['scrub_fixture_sha256'] = digest(media.parent / 'long-supported.mp4')
    events = []
    try:
        with servers(adb, media, output, args.cache_probe or args.cache_fallback_initial or args.cache_fallback_mid or args.cache_fallback_latest or args.dense_text_long_restore,
                     args.cache_fallback_initial, args.cache_origin_changed,
                     args.fast_loop or bool(explicit_fixture) or args.cache_index_fast or args.cache_audio_fast or args.cache_audio_control_fast or args.cache_external_subtitle_fallback or args.cache_embedded_subtitle_fallback or args.cache_recording_fallback or (args.cache_index_overflow and not args.cache_index_overflow_resume),
                     (args.cache_fallback_mid or args.cache_fallback_latest) and not args.long_cue_stable_origin,
                     args.long_cue_unthrottled_control or bool(args.dense_text_fixture), args.long_cue_text_range_ignored,
                     args.pace_ignored_text, args.text_response_changed) as (http, tls, bad, events), keep_awake(adb) as wake_errors:
            execution = command([sys.executable, '-X', 'utf8', ROOT/'tools/run_local_playback_test.py',
                '--sdk', args.sdk, '--device', args.device, '--artifact', args.artifact, '--section',
                'network-cache-latest' if args.cache_fallback_latest else 'network-cache-mid' if args.cache_fallback_mid else 'network-cache-fallback' if args.cache_fallback_initial else 'network-cache' if args.cache_probe else 'network-scrub' if args.scrub_only else 'network',
                *(['--dense-text-capture', args.dense_text_capture] if args.dense_text_fixture else []),
                *(['--dense-text-observe-partial'] if args.dense_text_observe_partial else []),
                *(['--dense-text-select'] if args.dense_text_select else []),
                *(['--dense-text-switch'] if args.dense_text_switch else []),
                *(['--dense-text-early-seek'] if args.dense_text_early_seek else []),
                *(['--dense-text-long-restore'] if args.dense_text_long_restore else []),
                *(['--trace-controls'] if args.trace_controls else []),
                *(['--probe-buffer'] if args.probe_buffer else []),
                *(['--cache-index-probe'] if args.cache_index_probe else []),
                *(['--cache-index-evict'] if args.cache_index_evict else []),
                *(['--cache-index-interrupt', args.cache_index_interrupt] if args.cache_index_interrupt else []),
                *(['--cache-index-fallback'] if args.cache_index_fallback else []),
                *(['--cache-index-open'] if args.cache_index_open_fixture else []),
                *(['--cache-index-unsupported-audio'] if args.cache_index_unsupported_fixture else []),
                *(['--cache-index-unwatched'] if args.cache_index_unwatched else []),
                *(['--cache-index-overflow'] if args.cache_index_overflow else []),
                *(['--cache-index-overflow-resume'] if args.cache_index_overflow_resume else []),
                *(['--cache-index-no-backfill'] if args.cache_index_no_backfill else []),
                *(['--cache-index-overflow-fallback'] if args.cache_index_overflow_fallback else []),
                *(['--cache-origin-changed'] if args.cache_origin_changed else []),
                *(['--cache-origin-changed-playing'] if args.cache_origin_changed_playing else []),
                *(['--cache-audio-fallback'] if args.cache_audio_fallback else []),
                *(['--cache-audio-after-seek'] if args.cache_audio_after_seek else []),
                *(['--cache-audio-slow-wait'] if args.cache_audio_slow_wait else []),
                *(['--cache-external-subtitle-fallback'] if args.cache_external_subtitle_fallback else []),
                *(['--cache-embedded-subtitle-fallback'] if args.cache_embedded_subtitle_fallback else []),
                *(['--cache-embedded-reselect-control'] if args.cache_embedded_reselect_control else []),
                *(['--cache-embedded-reselect-before-seek'] if args.cache_embedded_reselect_before_seek else []),
                *(['--cache-embedded-reset-graph'] if args.cache_embedded_reset_graph else []),
                *(['--cache-embedded-no-fault-control'] if args.cache_embedded_no_fault_control else []),
                *(['--cache-embedded-no-cache-control'] if args.cache_embedded_no_cache_control else []),
                *(['--cache-embedded-long-cue'] if args.cache_embedded_long_cue else []),
                *(['--diagnostic-text-index-capture'] if args.diagnostic_text_index_capture else []),
                *(['--diagnostic-text-origin'] if args.diagnostic_text_origin else []),
                *(['--diagnostic-text-restore'] if args.diagnostic_text_restore else []),
                *(['--long-cue-video-control'] if args.long_cue_video_control else []),
                *(['--long-cue-selection-control'] if args.long_cue_selection_control else []),
                *(['--long-cue-after-seek'] if args.long_cue_after_seek else []),
                *(['--long-cue-direct-seek'] if args.long_cue_direct_seek else []),
                *(['--long-cue-playing-seek'] if args.long_cue_playing_seek else []),
                *(['--long-cue-blocked-cancel'] if args.long_cue_blocked_cancel else []),
                *(['--formal-text', args.formal_text] if args.formal_text else []),
                *(['--formal-interrupt', args.formal_interrupt] if args.formal_interrupt else []),
                *(['--formal-fallback'] if args.formal_fallback else []),
                *(['--formal-fallback-weak'] if args.formal_fallback_weak else []),
                *(['--long-cue-blocked-load'] if args.long_cue_blocked_load else []),
                *(['--long-cue-blocked-release'] if args.long_cue_blocked_release else []),
                *(['--long-cue-rejected-selection'] if args.long_cue_rejected_selection else []),
                *(['--long-cue-blocked-replace'] if args.long_cue_blocked_replace else []),
                *(['--long-cue-origin-invalidated'] if args.long_cue_origin_invalidated else []),
                *(['--long-cue-surface-detach'] if args.long_cue_surface_detach else []),
                *(['--long-cue-surface-weak'] if args.long_cue_surface_weak else []),
                *(['--long-cue-surface-next'] if args.long_cue_surface_next else []),
                *(['--surface-rejected-seek'] if args.surface_rejected_seek else []),
                *(['--surface-track-unconfirmed'] if args.surface_track_unconfirmed else []),
                *(['--surface-at-start'] if args.surface_at_start else []),
                *(['--surface-external'] if args.surface_external else []),
                *(['--surface-external-control'] if args.surface_external_control else []),
                *(['--external-actual-frame'] if args.external_actual_frame else []),
                *(['--observe-late-surface'] if args.observe_late_surface else []),
                *(['--long-cue-short-before', '--text-expected-total', str(text_expected['total']),
                    '--text-expected-offset', str(text_expected['offset']), '--text-expected-size', str(text_expected['size'])]
                    if args.long_cue_short_before else []),
                *(['--long-cue-weak-origin-control'] if args.long_cue_weak_origin_control else []),
                *(['--long-cue-text-range-ignored'] if args.long_cue_text_range_ignored else []),
                *(['--text-response-changed'] if args.text_response_changed else []),
                *(['--diagnostic-text-scrub-restore'] if args.diagnostic_text_scrub_restore else []),
                *(['--diagnostic-text-direct-restore'] if args.diagnostic_text_direct_restore else []),
                *(['--diagnostic-text-linear'] if args.diagnostic_text_linear else []),
                *(['--long-cue-fallback'] if args.long_cue_fallback else []),
                *(['--diagnostic-sparse-text-seek'] if args.diagnostic_sparse_text_seek else []),
                *(['--diagnostic-bounded-sparse'] if args.diagnostic_bounded_sparse else []),
                *(['--diagnostic-placeholder-gap'] if args.diagnostic_placeholder_gap else []),
                *(['--bounded-sparse-control'] if args.bounded_sparse_control else []),
                *(['--bounded-sparse-scrub'] if args.bounded_sparse_scrub else []),
                *(['--bounded-sparse-drop-gap'] if args.bounded_sparse_drop_gap else []),
                *(['--bounded-sparse-weak-after-selection'] if args.bounded_sparse_weak_after_selection else []),
                *(['--bounded-sparse-next-cue'] if args.bounded_sparse_next_cue else []),
                *(['--diagnostic-text-status'] if args.diagnostic_text_status else []),
                *(['--diagnostic-blank-status'] if args.diagnostic_blank_status else []),
                *(['--diagnostic-chunked-text'] if args.diagnostic_chunked_text else []),
                *(['--baseline-weak-next'] if args.baseline_weak_next else []),
                *(['--observe-late-playing'] if args.observe_late_playing else []),
                *(['--cache-embedded-second-track'] if args.cache_embedded_second_track else []),
                *(['--trace-subtitle-selector'] if args.trace_subtitle_selector else []),
                *(['--subtitle-thread-trace-library', args.subtitle_thread_trace_library] if args.subtitle_thread_trace_library else []),
                *(['--reuse-device-fixtures'] if args.reuse_device_fixtures else []),
                *(['--trace-subtitle-cache'] if args.trace_subtitle_cache else []),
                *(['--diagnostic-text-switch-gate'] if args.diagnostic_text_switch_gate else []),
                *(['--diagnostic-text-force-activation'] if args.diagnostic_text_force_activation else []),
                *(['--cache-recording-fallback'] if args.cache_recording_fallback else []),
                *(['--cache-recording-close-control'] if args.cache_recording_close_control else []),
                *(['--cache-recording-hold-control'] if args.cache_recording_hold_control else []),
                *(['--cache-recording-rebind-control'] if args.cache_recording_rebind_control else []),
                *(['--cache-recording-auto-handoff'] if args.cache_recording_auto_handoff else []),
                *(['--cache-recording-interrupt', args.cache_recording_interrupt] if args.cache_recording_interrupt else []),
                *(['--loop-control'] if args.loop_control else []),
                *(['--loop-rate-control'] if args.loop_rate_control else []),
                *(['--trace-queue'] if args.trace_queue else []),
                *(['--trace-demux-late'] if args.trace_demux_late else []),
                *(['--cache-interrupt', args.cache_interrupt] if args.cache_interrupt else []),
                '--network-base', f'http://127.0.0.1:{http}', '--tls-base', f'https://localhost:{tls}',
                '--untrusted-tls-base', f'https://localhost:{bad}', '--test-ca-file', output/'trusted.crt'],
                log=output/'native.log', expected_failure=True, timeout=210)
            time.sleep(.2)
            assert execution.returncode == 0, 'native network checks failed; see native.log'
            assert not wake_errors, wake_errors
            if args.formal_fallback:
                before = next((i for i, row in enumerate(events) if row.get('path') == '/control/mark-return'), None)
                after = next((i for i, row in enumerate(events) if row.get('path') == '/control/mark-reopen'), None)
                assert before is not None and after is not None and before < after, 'formal fallback markers missing'
                bounded = [row for row in events[before + 1:after] if row.get('path') == '/scrub.mp4' and
                           re.fullmatch(r'bytes=\d+-\d+', row.get('range', ''))]
                if args.formal_fallback_weak:
                    assert not bounded, 'weak fallback must not independently retrieve current subtitle bytes'
                else:
                    assert any(row.get('status') == 206 and row.get('sent') == 13 for row in bounded), \
                        'formal fallback did not retrieve the current subtitle before it was displayed'
            if args.dense_text_fixture:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                assert rows and rows[0].get('status') == 200, 'dense subtitle fixture was not served'
                if args.dense_text_early_seek:
                    assert not any(re.fullmatch(r'bytes=\d+-\d+', row.get('range', '')) for row in rows), \
                        'unidentified source must not trigger an independent subtitle range request'
                if args.dense_text_long_restore:
                    expected = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert any(row.get('range') == expected and row.get('status') == 206 and
                               row.get('sent') == text_expected['size'] for row in rows), \
                        'spanning subtitle was not independently retrieved after index completion'
            elif args.cache_fallback_latest:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                if args.formal_text and args.formal_text != 'baseline':
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    if args.formal_interrupt == 'rejected':
                        assert any(row.get('range') == expected_range and row.get('test_text_stalled') and
                                   not row.get('peer_cancelled') and row.get('sent') == text_expected['size']
                                   for row in rows), 'rejected selection cancelled the valid subtitle response'
                    elif args.formal_interrupt:
                        assert any(row.get('range') == expected_range and row.get('test_text_stalled') and row.get('peer_cancelled')
                                   for row in rows), 'blocked production text response was not cancelled'
                    elif args.formal_text == 'strong':
                        distant = next((i for i, row in enumerate(rows) if row.get('start', 0) >= 8 * 1024 * 1024), None)
                        assert distant is not None, 'formal seek did not reach the distant video range'
                        assert any(row.get('range') == expected_range and row.get('status') == 206 and
                                   row.get('sent') == text_expected['size'] for row in rows[distant + 1:]), 'formal recovery did not fetch the indexed subtitle after seek'
                    else:
                        weak = next((i for i, row in enumerate(rows) if row.get('test_weak_identity')), None)
                        assert weak is not None and not any(re.fullmatch(r'bytes=\d+-\d+', row.get('range', ''))
                                                            for row in rows[weak:]), 'weak identity triggered an independent text request'
                if args.diagnostic_blank_status:
                    expected_blank = f'bytes={blank_offset}-{blank_offset + 1}'
                    assert any(row.get('range') == expected_blank and row.get('status') == 206 and row.get('sent') == 2
                               for row in rows), 'the empty sample was not retrieved independently'
                if args.long_cue_weak_origin_control:
                    changed = next((i for i, row in enumerate(rows) if row.get('start', 0) >= 8 * 1024 * 1024), None)
                    assert changed is not None and not any(row.get('range') == 'bytes=793008-793020' for row in rows[changed + 1:]), 'weak identity allowed independent old sample request'
                if args.long_cue_text_range_ignored:
                    distant = next((i for i, row in enumerate(rows) if row.get('start', 0) >= 8 * 1024 * 1024), None)
                    assert distant is not None and any(row.get('test_text_range_ignored') and row.get('status') == 200
                        for row in rows[distant + 1:]), 'expected independent text range rejection after seek'
                    if args.text_response_changed:
                        assert any(row.get('test_text_version_changed') for row in rows[distant + 1:]), 'changed independent response was not served'
                    if args.pace_ignored_text and args.diagnostic_text_linear and not args.text_response_changed:
                        ignored = next(row for row in rows[distant + 1:] if row.get('test_text_range_ignored'))
                        assert ignored.get('peer_cancelled') and ignored.get('sent', 0) < 8 * 1024 * 1024, 'paced full-body response did not stop after collecting the sample'
                if args.long_cue_blocked_cancel:
                    assert any(row.get('test_text_stalled') and row.get('peer_cancelled') for row in rows), 'stalled text connection was not cancelled by stop'
                if args.long_cue_blocked_load:
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert any(row.get('test_text_stalled') and row.get('peer_cancelled') and
                               row.get('range') == expected_range for row in rows), 'source replacement did not cancel the stalled long-cue connection'
                if args.long_cue_blocked_release:
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert any(row.get('test_text_stalled') and row.get('peer_cancelled') and
                               row.get('range') == expected_range for row in rows), 'release did not cancel the stalled long-cue connection'
                if args.long_cue_rejected_selection:
                    assert any(row.get('test_text_stalled') and row.get('sent') == row.get('end') - row.get('start') + 1 and not row.get('peer_cancelled') for row in rows), 'pending text response did not survive rejected selection'
                if args.long_cue_blocked_replace:
                    assert any(row.get('test_text_stalled') and row.get('peer_cancelled') for row in rows), 'replaced seek did not cancel stalled text response'
                if args.long_cue_origin_invalidated:
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert any(row.get('range') == expected_range and row.get('test_text_stalled') and
                               row.get('status') == 206 and row.get('sent') == text_expected['size'] for row in rows), \
                        'expected stalled subtitle response to be fully sent after invalidation'
                if args.long_cue_surface_detach:
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert any(row.get('range') == expected_range and row.get('test_text_stalled') and
                               row.get('peer_cancelled') for row in rows), 'detaching output did not cancel its pending text request'
                if args.long_cue_surface_weak:
                    weak = next((i for i, row in enumerate(rows) if row.get('test_weak_identity')), None)
                    assert weak is not None and not any(re.fullmatch(r'bytes=\d+-\d+', row.get('range', ''))
                                                        for row in rows[weak:]), 'weak reattachment requested an untrusted text sample'
                if args.bounded_sparse_control:
                    assert any(row.get('start') == text_expected['short_start'] and row.get('status') == 206 for row in rows), 'short subtitle was not read by the primary seek'
                    assert any(row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206 for row in rows), 'distant seek did not avoid the old subtitle offset'
                if args.bounded_sparse_weak_after_selection:
                    weak = next((i for i, row in enumerate(rows) if row.get('test_weak_identity')), None)
                    if args.baseline_weak_next:
                        assert weak is not None and rows[weak].get('status') == 206 and 0 < rows[weak].get('start', 0) < 8 * 1024 * 1024, 'initial seek did not use a weak identity range response'
                    else:
                        assert weak is not None and rows[weak].get('start') == text_expected['short_start'], 'short seek did not use a weak identity response'
                    assert not any(re.fullmatch(r'bytes=\d+-\d+', row.get('range', '')) for row in rows[weak:]), 'weak identity allowed a later independent text request'
                if (args.bounded_sparse_control or args.baseline_strong_restore) and (args.diagnostic_text_direct_restore or args.diagnostic_text_scrub_restore) and not args.bounded_sparse_weak_after_selection and not (args.surface_at_start or args.surface_external):
                    distant = next((i for i, row in enumerate(rows) if row.get('start', 0) >= 8 * 1024 * 1024), None)
                    expected_range = f'bytes={text_expected["offset"]}-{text_expected["offset"] + text_expected["size"] - 1}'
                    assert distant is not None and any(row.get('range') == expected_range and row.get('status') == 206 for row in rows[distant + 1:]), 'strong-identity distant cue was not retrieved independently'
                if args.cache_interrupt not in ('play-fail', 'play-rate-stop', 'play-rate-load', 'play-rate-pause', 'play-after-seek-fail', 'loop-fail', 'loop-fail-2x', 'loop-rate-replace', 'loop-seek', 'loop-seek-late'):
                    assert any(row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206 for row in rows), 'B did not trigger a changed response'
                if not args.cache_interrupt:
                    assert any(0 < row.get('start', 0) < 8 * 1024 * 1024 and row.get('status') == 206 for row in rows), 'newest target did not issue its own range'
            elif args.cache_fallback_mid:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                assert sum(row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206 for row in rows) >= 2, 'mid-play fallback did not retry B through ordinary buffering'
            elif args.cache_fallback_initial:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                assert len(rows) >= 2 and rows[0].get('status') == 200, 'fallback did not restart the uncacheable source'
            elif explicit_fixture:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                assert rows and rows[0].get('status') == 200, 'open-GOP fixture was not served'
            elif args.cache_origin_changed:
                marker = next((i for i, row in enumerate(events) if row['path'] == '/control/mark-reopen'), None)
                assert marker is not None, 'manual reopen marker missing'
                rows = [row for row in events[:marker] if row['path'] == '/scrub.mp4']
                changed = [i for i, row in enumerate(rows) if row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206]
                assert len(changed) == 1 and changed[0] == len(rows) - 1, 'changed source was not requested once or was automatically re-requested'
                reopened = [row for row in events[marker + 1:] if row['path'] == '/scrub.mp4']
                assert reopened and reopened[0].get('status') == 200 and reopened[0].get('test_source_version') == 2, 'manual reopen did not start the new source version'
            elif args.cache_probe and not args.cache_index_interrupt:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                distant = any(row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206 for row in rows)
                already_downloaded = args.cache_index_fast and rows and rows[0].get('sent', 0) == (media.parent / 'long-supported.mp4').stat().st_size
                assert distant or already_downloaded, 'B was neither requested nor already completely downloaded'
                marker = next((index for index, row in enumerate(events) if row['path'] == '/control/mark-return'), None)
                assert marker is not None, 'return-to-A marker not received'
                refetched = any(row['path'] == '/scrub.mp4' and 0 < row.get('start', 0) < 8 * 1024 * 1024
                                for row in events[marker+1:])
                if args.cache_index_evict:
                    assert refetched, 'evicted A was not requested again'
                else:
                    assert not any(row['path'] == '/scrub.mp4' and row.get('start', 0) < 8 * 1024 * 1024
                                   for row in events[marker+1:]), 'return to A requested its earlier range again'
            elif args.cache_index_overflow:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                if args.cache_index_overflow_resume:
                    assert any(row.get('start', 0) >= 8 * 1024 * 1024 and row.get('status') == 206 for row in rows), 'B did not issue a new Range request'
                if args.cache_index_overflow_fallback:
                    marker = next((i for i, row in enumerate(events) if row['path'] == '/control/mark-return'), None)
                    assert marker is not None, 'cached A seek marker missing'
                    b_request = next((i for i, row in enumerate(events[marker + 1:], marker + 1)
                                      if row['path'] == '/scrub.mp4' and row.get('start', 0) >= 8 * 1024 * 1024), None)
                    assert b_request is not None and not any(row['path'] == '/scrub.mp4' for row in events[marker + 1:b_request]), 'cached A unexpectedly triggered a network request'
                deadline = time.monotonic() + 2
                while rows and time.monotonic() < deadline and not all(row.get('closed') for row in rows):
                    time.sleep(.05)
                assert rows and all(row.get('closed') and row.get('peer_cancelled') for row in rows), 'overflow source did not close after stop'
            elif args.cache_probe and args.cache_index_interrupt:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                write_json(output/'requests-before-close-check.json',
                           {'checked_at_monotonic_ns': time.monotonic_ns(), 'rows': [row.copy() for row in rows]})
                closed_at_check = bool(rows) and all(row.get('closed') for row in rows)
                if not closed_at_check:
                    # Preserve the original immediate assertion result; observe
                    # briefly before server teardown to distinguish a delayed
                    # peer close from closure forced by the test cleanup.
                    deadline = time.monotonic() + 2
                    while time.monotonic() < deadline and rows and not all(row.get('closed') for row in rows):
                        time.sleep(.05)
                    write_json(output/'requests-after-close-observation.json',
                               {'observed_at_monotonic_ns': time.monotonic_ns(), 'rows': [row.copy() for row in rows]})
                assert closed_at_check, 'old source did not close after interruption'
            elif args.scrub_only:
                rows = [row for row in events if row['path'] == '/scrub.mp4']
                if not args.loop_control:
                    assert any(row.get('slow_bytes', 0) > 0 for row in rows), 'slow stream never delivered data'
                assert any(row.get('start', 0) > 0 and row.get('status') == 206 for row in rows), 'no Range seek observed'
                assert any(row.get('peer_cancelled') for row in rows), 'obsolete source was not cancelled'
            else:
                assert not any(row['path'] == '/redirect-target.mp4' for row in events), 'redirect escaped source policy'
                for path in ('/missing.mp4', '/redirect.mp4', '/cut.mp4'):
                    assert sum(row['path'] == path for row in events) == 1, 'unexpected retry: '+path
                timeout = [row for row in events if row['path'] == '/timeout.mp4']
                assert len(timeout) == 1 and timeout[0].get('peer_cancelled'), 'I/O timeout did not end its one request'
                assert any(row['status'] == 206 and row.get('start', 0) > 0 for row in events), 'no real Range seek observed'
                blocked = [row for row in events if row['path'] == '/blocked.mp4']
                assert len(blocked) == 3 and all(row.get('peer_cancelled') and row['closed'] for row in blocked), 'blocked connections not cancelled'
        summary['result'] = 'PASS'
    except BaseException as error:
        summary.update(result='FAIL', failure=repr(error))
        raise
    finally:
        write_json(output/'requests.json', events)
        write_json(output/'result.json', summary)
        print(json.dumps(summary), flush=True)


if __name__ == '__main__': main()
