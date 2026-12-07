"""Explicit single-device local compatibility/error/resource acceptance of an existing AAR/APK.

Builds only the isolated Java verifier; production libraries come byte-for-byte from the artifact.
No app install, speaker output, system settings or global log configuration. Network media is
allowed only by the explicit network section with controlled loopback servers and isolated TLS fixtures.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid
import zipfile
from local_playback_fixture import generate, digest
from run_native_rate_test import power_state, native_java_sources

ROOT = Path(__file__).resolve().parents[1]
LIBRARIES = ('libplayback_native.so', 'libgstreamer_android.so', 'libc++_shared.so')


def call(command, timeout=45):
    result = subprocess.run([str(x) for x in command], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stdout.decode('utf-8', errors='replace'))
    return result.stdout


def verify_second_audio_track(recorded, report):
    import numpy as np

    decoded = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(recorded), '-map', '0:a:0',
                              '-ac', '1', '-ar', '48000', '-f', 'f32le', '-'],
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=True)
    samples = np.frombuffer(decoded.stdout, dtype='<f4')
    if len(samples) < 48000:
        raise AssertionError('less than one second of recorded audio')
    # Use the final full second to avoid encoder startup and audio cutover transients.
    window = samples[-48000:]
    rms = float(np.sqrt(np.mean(window * window)))
    bins = np.abs(np.fft.rfft(window * np.hanning(len(window))))
    hz = int(np.argmax(bins[400:1001]) + 400)
    if rms < 0.0001 or abs(hz - 880) > 10 or bins[880] < bins[440] * 3:
        raise AssertionError(f'expected audible second track: rms={rms:.6f}, peak_hz={hz}, 880/440={bins[880] / max(bins[440], 1e-12):.2f}')
    report.write_text(json.dumps(dict(rms=rms, peak_hz=hz,
        ratio_880_440=float(bins[880] / max(bins[440], 1e-12)), recording_sha256=digest(recorded)), indent=2), encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device')
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--prepare-only', action='store_true')
    parser.add_argument('--reuse-device-fixtures', action='store_true',
                        help='reuse only fixture files whose device SHA-256 matches the generated input')
    parser.add_argument('--resource-trace-library', type=Path,
                        help='optional test-only libinstant_rate_test.so from run_native_rate_test.py --build-only')
    parser.add_argument('--subtitle-thread-trace-library', type=Path,
                        help='optional test-only thread sampler on initial subtitle selection timeout')
    parser.add_argument('--subtitle-thread-trace-control', action='store_true', help='verify the test-only sampler in a healthy process')
    parser.add_argument('--section', choices=('all', 'matrix', 'errors', 'resources', 'controls', 'state-errors', 'network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest'), default='all')
    parser.add_argument('--dense-text-capture', choices=('off', '8', '256'), help='run the isolated dense network playback timing probe')
    parser.add_argument('--dense-text-observe-partial', action='store_true', help='observe unfinished index work when playback stops')
    parser.add_argument('--dense-text-select', action='store_true', help='select the second subtitle track during dense playback')
    parser.add_argument('--dense-text-switch', action='store_true', help='switch sources while the dense index is unfinished')
    parser.add_argument('--dense-text-early-seek', action='store_true', help='seek while the dense subtitle index is unfinished')
    parser.add_argument('--dense-text-long-restore', action='store_true', help='recover a spanning cue after dense index completion')
    parser.add_argument('--trace-controls', action='store_true', help='isolated-process basesink trace; no system log configuration')
    parser.add_argument('--probe-buffer', action='store_true', help='test-only GStreamer buffering time queries')
    parser.add_argument('--cache-index-probe', action='store_true', help='observe SDK demux index in isolated cache test')
    parser.add_argument('--cache-index-evict', action='store_true', help='use a small cache and verify range eviction')
    parser.add_argument('--cache-index-interrupt', choices=('stop', 'load'), help='stop or replace source during index work')
    parser.add_argument('--cache-index-fallback', action='store_true', help='verify range withdrawal during fallback')
    parser.add_argument('--cache-index-open', action='store_true', help='check open-GOP access-point handling')
    parser.add_argument('--cache-index-unsupported-audio', action='store_true', help='check unknown range for unsupported AAC configuration')
    parser.add_argument('--cache-index-unwatched', action='store_true', help='check cached access before seeking')
    parser.add_argument('--cache-index-overflow', action='store_true', help='fill the held scanner queue before stopping')
    parser.add_argument('--cache-index-overflow-resume', action='store_true', help='resume a full scanner and seek before stopping')
    parser.add_argument('--cache-index-no-backfill', action='store_true', help='disable optional backfill for a negative control')
    parser.add_argument('--cache-index-overflow-fallback', action='store_true', help='seek cached media when optional backfill is unavailable')
    parser.add_argument('--cache-origin-changed', action='store_true', help='verify stop on changed source validator')
    parser.add_argument('--cache-origin-changed-playing', action='store_true', help='trigger the change during playback')
    parser.add_argument('--cache-audio-fallback', action='store_true', help='exercise selected audio during cache failure')
    parser.add_argument('--cache-audio-after-seek', action='store_true', help='diagnostic: select the audio track after the recovery seek')
    parser.add_argument('--cache-audio-slow-wait', action='store_true', help='separate slow-source recovery observation')
    parser.add_argument('--cache-external-subtitle-fallback', action='store_true', help='exercise selected external subtitles during fallback')
    parser.add_argument('--cache-embedded-subtitle-fallback', action='store_true', help='exercise selected embedded subtitles during fallback')
    parser.add_argument('--cache-embedded-reselect-control', action='store_true', help='diagnose manual subtitle reselection after fallback')
    parser.add_argument('--cache-embedded-reselect-before-seek', action='store_true', help='diagnose subtitle reselection before the post-fallback seek')
    parser.add_argument('--cache-embedded-reset-graph', action='store_true', help='diagnose releasing subtitle graph bindings after READY')
    parser.add_argument('--cache-embedded-no-fault-control', action='store_true', help='validate the same embedded subtitle fixture without injecting a fault')
    parser.add_argument('--cache-embedded-no-cache-control', action='store_true', help='compare with ordinary HTTP without session cache')
    parser.add_argument('--cache-embedded-long-cue', action='store_true', help='check a long subtitle spanning a distant ordinary HTTP seek')
    parser.add_argument('--diagnostic-text-index-capture', action='store_true', help='compare selected track with captured production demux text index')
    parser.add_argument('--diagnostic-text-origin', action='store_true', help='observe actual source HTTP identity')
    parser.add_argument('--diagnostic-text-restore', action='store_true', help='test isolated selected-cue restoration')
    parser.add_argument('--long-cue-video-control', action='store_true', help='only compare video seek on the long-cue fixture')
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
    parser.add_argument('--long-cue-short-before', action='store_true', help='also verify a short cue and the following gap')
    parser.add_argument('--text-expected-total', type=int)
    parser.add_argument('--text-expected-offset', type=int)
    parser.add_argument('--text-expected-size', type=int)
    parser.add_argument('--long-cue-weak-origin-control', action='store_true', help='verify weak identity never restores a stale text sample')
    parser.add_argument('--long-cue-text-range-ignored', action='store_true', help='verify an ignored independent text range is rejected')
    parser.add_argument('--text-response-changed', action='store_true', help='expect rejection of a different independent text response identity')
    parser.add_argument('--diagnostic-text-scrub-restore', action='store_true', help='enable experimental text restoration after final scrub preroll')
    parser.add_argument('--diagnostic-text-direct-restore', action='store_true', help='enable experimental text restoration after confirmed direct-seek frame')
    parser.add_argument('--diagnostic-text-linear', action='store_true', help='test bounded sequential text reading when Range is ignored')
    parser.add_argument('--long-cue-fallback', action='store_true', help='observe current long cue across an injected cache failure')
    parser.add_argument('--diagnostic-sparse-text-seek', action='store_true', help='enable candidate sparse-text seek in debug native test process')
    parser.add_argument('--diagnostic-bounded-sparse', action='store_true', help='apply the test-only sparse-text backtrack limit')
    parser.add_argument('--diagnostic-placeholder-gap', action='store_true', help='diagnose suppressing tagged qtdemux placeholder GAP events')
    parser.add_argument('--bounded-sparse-control', action='store_true', help='probe a bounded sparse-text seek without independent seek-time restoration')
    parser.add_argument('--bounded-sparse-scrub', action='store_true', help='use final scrub preroll with bounded sparse seek')
    parser.add_argument('--bounded-sparse-drop-gap', action='store_true', help='diagnose whether subtitle GAP consumes paused preroll')
    parser.add_argument('--bounded-sparse-weak-after-selection', action='store_true', help='switch to weak ETag before the bounded seek')
    parser.add_argument('--bounded-sparse-next-cue', action='store_true', help='verify later subtitle after a weak-origin distant seek')
    parser.add_argument('--diagnostic-text-status', action='store_true', help='probe temporary unknown-subtitle status')
    parser.add_argument('--diagnostic-blank-status', action='store_true', help='verify an empty tx3g sample resolves subtitle status')
    parser.add_argument('--long-cue-origin-invalidated', action='store_true', help='invalidate observed source identity while text is pending')
    parser.add_argument('--long-cue-surface-detach', action='store_true', help='detach output while text is pending')
    parser.add_argument('--long-cue-surface-weak', action='store_true', help='use weak identity on output reattachment')
    parser.add_argument('--long-cue-surface-next', action='store_true', help='verify the later subtitle after output reattachment')
    parser.add_argument('--surface-rejected-seek', action='store_true', help='verify rejected seek while output is detached')
    parser.add_argument('--surface-track-unconfirmed', action='store_true', help='hold track confirmation after output reattachment')
    parser.add_argument('--surface-at-start', action='store_true', help='reattach at zero and verify selected subtitles')
    parser.add_argument('--surface-external', action='store_true', help='reattach with external subtitles selected')
    parser.add_argument('--surface-external-control', action='store_true', help='reattach external subtitles without recovery diagnostics')
    parser.add_argument('--external-actual-frame', action='store_true', help='compare external subtitles to the actual output frame')
    parser.add_argument('--observe-late-surface', action='store_true', help='observe late output without changing the original deadline')
    parser.add_argument('--diagnostic-chunked-text', action='store_true', help='use incremental text index capture')
    parser.add_argument('--baseline-weak-next', action='store_true', help='exercise original seek and GAP behavior')
    parser.add_argument('--observe-late-playing', action='store_true', help='after the original PLAYING timeout, observe for 30 seconds without changing its failure')
    parser.add_argument('--cache-embedded-second-track', action='store_true', help='select the second embedded track before fallback')
    parser.add_argument('--trace-subtitle-selector', action='store_true', help='trace selector decisions in this isolated process')
    parser.add_argument('--trace-subtitle-cache', action='store_true', help='trace text cache ownership without verbose selector logs')
    parser.add_argument('--diagnostic-text-switch-gate', action='store_true', help='test a scoped subtitle cutover gate')
    parser.add_argument('--diagnostic-text-force-activation', action='store_true', help='test asynchronous sparse text activation')
    parser.add_argument('--cache-recording-fallback', action='store_true', help='exercise recording across cache failure')
    parser.add_argument('--cache-recording-close-control', action='store_true', help='finish recording before cache failure for GL lifetime comparison')
    parser.add_argument('--cache-recording-hold-control', action='store_true', help='drop recording frame references before cache fault for diagnosis')
    parser.add_argument('--cache-recording-rebind-control', action='store_true', help='test recording graphics rebind after cache failure')
    parser.add_argument('--cache-recording-auto-handoff', action='store_true', help='test automatic graphics handoff during cache failure')
    parser.add_argument('--cache-recording-interrupt', choices=('pause', 'stop', 'load', 'cancel-recording'), help='interrupt automatic recording handoff after frames are released')
    parser.add_argument('--loop-control', action='store_true', help='test original network loop without cache')
    parser.add_argument('--loop-rate-control', action='store_true', help='test 2x-to-1x transition in a network loop')
    parser.add_argument('--trace-queue', action='store_true', help='test-process-only queue2 diagnostics')
    parser.add_argument('--trace-demux-late', action='store_true', help='enable demux diagnostics after initial index')
    parser.add_argument('--cache-interrupt', choices=('cancel', 'stop', 'load', 'play-rate-stop', 'play-rate-load', 'play-rate-pause', 'release', 'surface', 'seek', 'seek-replace', 'seek-play', 'seek-pause', 'seek-playing', 'play-fail', 'play-after-seek-fail', 'loop-fail', 'loop-fail-2x', 'loop-rate-replace', 'loop-seek', 'loop-seek-late'))
    parser.add_argument('--control-trace-library', type=Path, default=ROOT / 'build/native-rate-test/libinstant_rate_test.so')
    parser.add_argument('--network-base')
    parser.add_argument('--tls-base')
    parser.add_argument('--untrusted-tls-base')
    parser.add_argument('--test-ca-file', type=Path, help='test-process CA only; never added to SDK/app assets or Android trust settings')
    args = parser.parse_args()
    if args.diagnostic_text_restore:
        if not (args.long_cue_selection_control or args.long_cue_fallback):
            parser.error('--diagnostic-text-restore requires a long-cue selection or fallback control')
        args.diagnostic_text_index_capture = args.diagnostic_text_origin = args.diagnostic_text_force_activation = True
    if args.long_cue_selection_control and (not args.cache_embedded_long_cue or not args.cache_embedded_second_track or args.long_cue_video_control):
        parser.error('--long-cue-selection-control requires the second long-cue track without video-only control')
    if args.diagnostic_text_index_capture and not args.cache_embedded_long_cue:
        parser.error('--diagnostic-text-index-capture requires --cache-embedded-long-cue')
    if args.diagnostic_text_origin and not args.cache_embedded_long_cue:
        parser.error('--diagnostic-text-origin requires --cache-embedded-long-cue')
    if args.cache_index_fallback and args.section != 'network-cache-mid':
        parser.error('--cache-index-fallback requires network-cache-mid')
    if args.cache_index_open and not args.cache_index_probe:
        parser.error('--cache-index-open requires --cache-index-probe')
    if args.cache_index_unsupported_audio and not args.cache_index_probe:
        parser.error('--cache-index-unsupported-audio requires --cache-index-probe')
    if args.cache_index_unwatched and not args.cache_index_probe:
        parser.error('--cache-index-unwatched requires --cache-index-probe')
    if args.cache_index_overflow and (args.cache_index_interrupt != 'stop' or not args.cache_index_unwatched):
        parser.error('--cache-index-overflow requires an unwatched stop interrupt')
    if args.cache_index_overflow_resume and not args.cache_index_overflow:
        parser.error('--cache-index-overflow-resume requires --cache-index-overflow')
    if args.cache_index_no_backfill and not args.cache_index_overflow_resume:
        parser.error('--cache-index-no-backfill requires --cache-index-overflow-resume')
    if args.cache_index_overflow_fallback and not (args.cache_index_no_backfill and args.cache_index_overflow_resume):
        parser.error('--cache-index-overflow-fallback requires an overflow with backfill disabled')
    if args.cache_origin_changed and not args.cache_index_probe:
        parser.error('--cache-origin-changed requires --cache-index-probe')
    if args.cache_origin_changed_playing and not args.cache_origin_changed:
        parser.error('--cache-origin-changed-playing requires --cache-origin-changed')
    if args.cache_audio_fallback and args.cache_interrupt not in ('play-fail', 'play-rate-pause', 'play-rate-stop', 'play-rate-load'):
        parser.error('--cache-audio-fallback requires a supported playback interruption scenario')
    if args.cache_audio_after_seek and not args.cache_audio_fallback:
        parser.error('--cache-audio-after-seek requires --cache-audio-fallback')
    if args.cache_audio_slow_wait and not (args.cache_audio_after_seek and args.cache_interrupt == 'play-fail'):
        parser.error('--cache-audio-slow-wait requires the play-fail after-seek audio scenario')
    if args.cache_external_subtitle_fallback and args.cache_interrupt != 'play-fail':
        parser.error('--cache-external-subtitle-fallback requires play-fail')
    if args.cache_embedded_subtitle_fallback and args.cache_interrupt != 'play-fail':
        parser.error('--cache-embedded-subtitle-fallback requires play-fail')
    if args.cache_recording_fallback and args.cache_interrupt != 'play-fail':
        parser.error('--cache-recording-fallback requires play-fail')
    if (args.cache_recording_close_control or args.cache_recording_hold_control or args.cache_recording_rebind_control or args.cache_recording_auto_handoff) and not args.cache_recording_fallback:
        parser.error('recording controls require --cache-recording-fallback')
    if args.cache_recording_interrupt and not args.cache_recording_auto_handoff:
        parser.error('--cache-recording-interrupt requires --cache-recording-auto-handoff')
    if args.loop_rate_control:
        args.loop_control = True
    if args.loop_control and args.section != 'network-scrub':
        parser.error('--loop-control requires network-scrub')
    if args.cache_index_probe and args.section != 'network-cache':
        parser.error('--cache-index-probe requires network-cache')
    if args.cache_index_evict and not args.cache_index_probe:
        parser.error('--cache-index-evict requires --cache-index-probe')
    if args.cache_index_interrupt and not args.cache_index_probe:
        parser.error('--cache-index-interrupt requires --cache-index-probe')
    if args.trace_demux_late and not args.loop_control:
        parser.error('--trace-demux-late requires --loop-control')
    if args.cache_interrupt and args.section != 'network-cache-latest':
        parser.error('--cache-interrupt requires network-cache-latest')
    if not args.prepare_only and not args.device:
        parser.error('--device is required for an actual run')
    if args.section in ('network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest') and (not all((args.network_base, args.tls_base, args.untrusted_tls_base, args.test_ca_file)) or
            any(not re.fullmatch(r'https?://(?:127\.0\.0\.1|localhost):[0-9]+', value or '')
                for value in (args.network_base, args.tls_base, args.untrusted_tls_base))):
        parser.error('network verification requires explicit loopback servers and an isolated test CA')
    if args.subtitle_thread_trace_control and not args.subtitle_thread_trace_library:
        parser.error('--subtitle-thread-trace-control requires --subtitle-thread-trace-library')
    output = ROOT / 'build/local-playback-test'
    output.mkdir(parents=True, exist_ok=True)
    fixture = generate(output / 'fixtures')
    print('prepared_fixture_cases=' + str(fixture['cases']), flush=True)
    java = native_java_sources() + [ROOT / 'android/src/test/device/PlaybackRecording.java'] + sorted((ROOT / '.upstream/java').rglob('*.java'))
    android_jar = args.sdk / 'platforms/android-35/android.jar'
    classes = output / 'classes'
    classes.mkdir(exist_ok=True)
    call(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android_jar, '-d', classes, *java])
    call([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', android_jar, '--output', output / 'local-test.jar',
          *sorted(classes.rglob('*.class'))])
    with zipfile.ZipFile(args.artifact) as artifact:
        prefix = 'lib' if args.artifact.suffix.lower() == '.apk' else 'jni'
        for name in LIBRARIES:
            (output / name).write_bytes(artifact.read(prefix + '/arm64-v8a/' + name))
        if args.section in ('network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest'):
            # GStreamer's native Android helper reads this scratch-directory file.
            # The AAR and any real app's bundled/private trust store remain untouched.
            ca = artifact.read('assets/ssl/certs/ca-certificates.crt')
            (output / 'test-ca-bundle.crt').write_bytes(ca + b'\n' + args.test_ca_file.read_bytes())
    test_libraries = ()
    if args.subtitle_thread_trace_library:
        shutil.copyfile(args.subtitle_thread_trace_library, output / 'libsubtitle_thread_trace.so')
        test_libraries += ('libsubtitle_thread_trace.so',)
    if args.resource_trace_library:
        shutil.copyfile(args.resource_trace_library, output / 'libinstant_rate_test.so')
        test_libraries += ('libinstant_rate_test.so',)
    if args.trace_controls:
        if args.resource_trace_library and digest(args.resource_trace_library) != digest(args.control_trace_library):
            parser.error('resource and control tracers must use the same test library')
        shutil.copyfile(args.control_trace_library, output / 'libinstant_rate_test.so')
        if 'libinstant_rate_test.so' not in test_libraries:
            test_libraries += ('libinstant_rate_test.so',)
    inputs = {name: digest(output / name) for name in (*LIBRARIES, *test_libraries, 'local-test.jar')}
    if args.section in ('network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest'): inputs['test-ca-bundle.crt'] = digest(output / 'test-ca-bundle.crt')
    sources = {str(p.relative_to(ROOT)): digest(p) for p in (
        *java, Path(__file__), ROOT / 'tools/run_native_rate_test.py', ROOT / 'tools/local_playback_fixture.py',
        ROOT / 'tools/derive_gstbase.py', ROOT / 'upstream.lock.json', ROOT / 'android/build.gradle.kts',
        ROOT / 'android/src/main/cpp/Android.mk',
        ROOT / 'third_party/gstreamer/subprojects/gstreamer/libs/gst/base/gstbasesink.c',
        ROOT / 'third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstinputselector.c',
        ROOT / 'third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstinputselector.h',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-bad/ext/soundtouch/gstpitch.cc',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-bad/sys/androidmedia/gstamcaudiodec.c',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-bad/sys/androidmedia/gstamcvideodec.c',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4/qtdemux.c',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-good/ext/soup/gstsouphttpsrc.c',
        ROOT / 'third_party/gstreamer/subprojects/gst-plugins-good/ext/soup/gstsouphttpsrc.h',
        *sorted((ROOT / 'android/src/main/cpp').glob('*.[ch]*')))}
    prepared = dict(artifact=str(args.artifact.resolve()), artifact_sha256=digest(args.artifact),
                    inputs=inputs, sources=sources, fixture=fixture)
    (output / 'prepared.json').write_text(json.dumps(prepared, indent=2), encoding='utf-8')
    if args.prepare_only:
        print('Prepared verifier/fixtures; no device operation was performed.', flush=True)
        return
    adb = ['adb', '-s', args.device]
    before = power_state(adb)
    if before != 'Awake':
        raise RuntimeError('Device must be Awake; no test started and no settings changed.')
    remote = '/data/local/tmp/playback-local-test'
    call(adb + ['shell', 'mkdir', '-p', remote + '/fixtures'])
    for name in (*LIBRARIES, *test_libraries, 'local-test.jar'):
        call(adb + ['push', output / name, remote + ('/rate-test.jar' if name == 'local-test.jar' else '/' + name)])
    reused_fixtures = []
    if args.reuse_device_fixtures:
        for name, value in fixture['files'].items():
            try:
                existing = call(adb + ['shell', 'sha256sum', remote + '/fixtures/' + name]).decode().split()[0]
            except RuntimeError as error:
                if 'No such file or directory' not in str(error):
                    raise
                existing = None
            if existing == value:
                reused_fixtures.append(name)
            else:
                call(adb + ['push', output / 'fixtures' / name, remote + '/fixtures/' + name])
    else:
        call(adb + ['push', output / 'fixtures', remote + '/'])
    if args.section in ('network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest'):
        call(adb + ['shell', 'mkdir', '-p', remote + '/ssl/certs'])
        call(adb + ['push', output / 'test-ca-bundle.crt', remote + '/ssl/certs/ca-certificates.crt'])
    for name, value in inputs.items():
        remote_name = 'rate-test.jar' if name == 'local-test.jar' else ('ssl/certs/ca-certificates.crt' if name == 'test-ca-bundle.crt' else name)
        assert call(adb + ['shell', 'sha256sum', remote + '/' + remote_name]).decode().split()[0] == value
    for name, value in fixture['files'].items():
        assert call(adb + ['shell', 'sha256sum', remote + '/fixtures/' + name]).decode().split()[0] == value
    prepared['device_fixtures_reused'] = reused_fixtures
    run_id = time.strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:8]
    results = ROOT / 'build/verification/local-playback' / run_id
    results.mkdir(parents=True)
    (results / 'inputs.json').write_text(json.dumps(prepared, indent=2), encoding='utf-8')
    # Device-side watchdog also kills the isolated test if the host disconnects.
    # It cannot terminate the app: this shell ART process has its own PID.
    command = adb + ['shell', 'timeout', '-s', 'KILL', '180', 'env', 'PLAYBACK_SDK_COMPATIBILITY_ONLY=1',
        *(['PLAYBACK_TEST_SUBTITLE_THREAD_TRACE=1'] if args.subtitle_thread_trace_library else []),
        *(['PLAYBACK_TEST_SUBTITLE_THREAD_TRACE_CONTROL=1'] if args.subtitle_thread_trace_control else []),
        *(['PLAYBACK_RESOURCE_TRACE=1'] if args.resource_trace_library else []),
        *(['PLAYBACK_CONTROL_TRACE=1'] if args.trace_controls else []),
        *(['PLAYBACK_TEST_BUFFER_QUERY=1'] if args.probe_buffer else []),
        *(['PLAYBACK_TEST_MEDIA_INDEX=1'] if args.cache_index_probe or args.cache_index_fallback else []),
        *(['PLAYBACK_TEST_INDEX_FALLBACK=1'] if args.cache_index_fallback else []),
        *(['PLAYBACK_TEST_INDEX_OPEN=1'] if args.cache_index_open else []),
        *(['PLAYBACK_TEST_INDEX_UNSUPPORTED_AUDIO=1'] if args.cache_index_unsupported_audio else []),
        *(['PLAYBACK_TEST_CACHE_ONLY_ACCESS=1'] if args.cache_index_unwatched and not args.cache_index_overflow_fallback else []),
        *(['PLAYBACK_TEST_INDEX_OVERFLOW=1'] if args.cache_index_overflow else []),
        *(['PLAYBACK_TEST_INDEX_OVERFLOW_RESUME=1'] if args.cache_index_overflow_resume else []),
        *(['PLAYBACK_TEST_BACKFILL_DISABLED=1'] if args.cache_index_no_backfill else []),
        *(['PLAYBACK_TEST_OVERFLOW_FALLBACK=1'] if args.cache_index_overflow_fallback else []),
        *(['PLAYBACK_TEST_ORIGIN_CHANGED=1'] if args.cache_origin_changed else []),
        *(['PLAYBACK_TEST_ORIGIN_CHANGED_PLAYING=1'] if args.cache_origin_changed_playing else []),
        *(['PLAYBACK_TEST_AUDIO_FALLBACK=1'] if args.cache_audio_fallback else []),
        *(['PLAYBACK_TEST_AUDIO_AFTER_SEEK=1'] if args.cache_audio_after_seek else []),
        *(['PLAYBACK_TEST_AUDIO_SLOW_WAIT=1'] if args.cache_audio_slow_wait else []),
        *(['PLAYBACK_TEST_EXTERNAL_SUBTITLE_FALLBACK=1'] if args.cache_external_subtitle_fallback else []),
        *(['PLAYBACK_TEST_EMBEDDED_SUBTITLE_FALLBACK=1'] if args.cache_embedded_subtitle_fallback else []),
        *(['PLAYBACK_TEST_EMBEDDED_TRACE=1'] if args.cache_embedded_subtitle_fallback else []),
        *(['PLAYBACK_TEST_EMBEDDED_RESELECT_CONTROL=1'] if args.cache_embedded_reselect_control else []),
        *(['PLAYBACK_TEST_EMBEDDED_RESELECT_BEFORE_SEEK=1'] if args.cache_embedded_reselect_before_seek else []),
        *(['PLAYBACK_TEST_EMBEDDED_RESET_GRAPH=1'] if args.cache_embedded_reset_graph else []),
        *(['PLAYBACK_TEST_EMBEDDED_NO_FAULT_CONTROL=1'] if args.cache_embedded_no_fault_control else []),
        *(['PLAYBACK_TEST_EMBEDDED_LONG_CUE=1'] if args.cache_embedded_long_cue else []),
        *(['PLAYBACK_TEST_TEXT_INDEX_CAPTURE=1'] if args.diagnostic_text_index_capture else []),
        *(['PLAYBACK_TEST_DENSE_TEXT_PLAYBACK=1'] if args.dense_text_capture else []),
        *(['PLAYBACK_TEST_DENSE_TEXT_SELECT=1'] if args.dense_text_select else []),
        *(['PLAYBACK_TEST_DENSE_TEXT_SWITCH=1'] if args.dense_text_switch else []),
        *(['PLAYBACK_TEST_DENSE_TEXT_EARLY_SEEK=1', 'PLAYBACK_TEST_TEXT_RESTORE=1',
           'PLAYBACK_TEST_TEXT_ORIGIN=1', 'PLAYBACK_TEST_TEXT_DIRECT_RESTORE=1',
           'PLAYBACK_TEST_TEXT_STATUS=1'] if args.dense_text_early_seek else []),
        *(['PLAYBACK_TEST_DENSE_TEXT_LONG_RESTORE=1', 'PLAYBACK_TEST_TEXT_RESTORE=1',
           'PLAYBACK_TEST_TEXT_ORIGIN=1', 'PLAYBACK_TEST_TEXT_DIRECT_RESTORE=1',
           'PLAYBACK_TEST_TEXT_STATUS=1', 'PLAYBACK_TEST_TEXT_INDEX_GATE=1'] if args.dense_text_long_restore else []),
        *(['PLAYBACK_TEST_TEXT_INDEX_CAPTURE=1', 'PLAYBACK_TEST_TEXT_CHUNK_CAPTURE=1',
           'PLAYBACK_TEST_TEXT_CAPTURE_TIMING=1', 'PLAYBACK_TEST_TEXT_CHUNK_BUDGET=' + args.dense_text_capture]
          if args.dense_text_capture and args.dense_text_capture != 'off' else []),
        *(['PLAYBACK_TEST_TEXT_ORIGIN=1'] if args.diagnostic_text_origin else []),
        *(['PLAYBACK_TEST_TEXT_RESTORE=1'] if args.diagnostic_text_restore else []),
        *(['PLAYBACK_TEST_LONG_CUE_VIDEO_CONTROL=1'] if args.long_cue_video_control else []),
        *(['PLAYBACK_TEST_LONG_CUE_SELECTION_CONTROL=1'] if args.long_cue_selection_control else []),
        *(['PLAYBACK_TEST_LONG_CUE_AFTER_SEEK=1'] if args.long_cue_after_seek else []),
        *(['PLAYBACK_TEST_LONG_CUE_DIRECT_SEEK=1'] if args.long_cue_direct_seek else []),
        *(['PLAYBACK_TEST_TEXT_PLAYING_SEEK=1'] if args.long_cue_playing_seek else []),
        *(['PLAYBACK_TEST_TEXT_BLOCKED_CANCEL=1'] if args.long_cue_blocked_cancel else []),
        *(['PLAYBACK_TEST_FORMAL_TEXT=' + args.formal_text] if args.formal_text else []),
        *(['PLAYBACK_TEST_FORMAL_INTERRUPT=' + args.formal_interrupt] if args.formal_interrupt else []),
        *(['PLAYBACK_TEST_FORMAL_FALLBACK=1'] if args.formal_fallback else []),
        *(['PLAYBACK_TEST_FORMAL_FALLBACK_WEAK=1'] if args.formal_fallback_weak else []),
        *(['PLAYBACK_TEST_TEXT_BLOCKED_LOAD=1'] if args.long_cue_blocked_load else []),
        *(['PLAYBACK_TEST_TEXT_BLOCKED_RELEASE=1'] if args.long_cue_blocked_release else []),
        *(['PLAYBACK_TEST_TEXT_REJECTED_SELECTION=1'] if args.long_cue_rejected_selection else []),
        *(['PLAYBACK_TEST_TEXT_BLOCKED_REPLACE=1'] if args.long_cue_blocked_replace else []),
        *(['PLAYBACK_TEST_SHORT_CUE=1'] if args.long_cue_short_before else []),
        *(['PLAYBACK_TEST_TEXT_EXPECTED_TOTAL='+str(args.text_expected_total)] if args.text_expected_total is not None else []),
        *(['PLAYBACK_TEST_TEXT_EXPECTED_OFFSET='+str(args.text_expected_offset)] if args.text_expected_offset is not None else []),
        *(['PLAYBACK_TEST_TEXT_EXPECTED_SIZE='+str(args.text_expected_size)] if args.text_expected_size is not None else []),
        *(['PLAYBACK_TEST_LONG_CUE_WEAK_ORIGIN=1'] if args.long_cue_weak_origin_control else []),
        *(['PLAYBACK_TEST_LONG_CUE_RANGE_IGNORED=1'] if args.long_cue_text_range_ignored else []),
        *(['PLAYBACK_TEST_TEXT_RESPONSE_CHANGED=1'] if args.text_response_changed else []),
        *(['PLAYBACK_TEST_TEXT_SCRUB_RESTORE=1'] if args.diagnostic_text_scrub_restore else []),
        *(['PLAYBACK_TEST_TEXT_DIRECT_RESTORE=1'] if args.diagnostic_text_direct_restore else []),
        *(['PLAYBACK_TEST_TEXT_LINEAR=1'] if args.diagnostic_text_linear else []),
        *(['PLAYBACK_TEST_LONG_CUE_FALLBACK=1'] if args.long_cue_fallback else []),
        *(['PLAYBACK_TEST_SPARSE_TEXT_SEEK=1'] if args.diagnostic_sparse_text_seek else []),
        *(['PLAYBACK_TEST_SPARSE_TEXT_MAX_BACKTRACK=262144'] if args.diagnostic_bounded_sparse else []),
        *(['PLAYBACK_TEST_BOUNDED_SPARSE_CONTROL=1'] if args.bounded_sparse_control else []),
        *(['PLAYBACK_TEST_BOUNDED_SPARSE_SCRUB=1'] if args.bounded_sparse_scrub else []),
        *(['PLAYBACK_TEST_TEXT_DROP_GAP=1'] if args.diagnostic_placeholder_gap else []),
        *(['PLAYBACK_TEST_TEXT_WEAK_AFTER_SELECTION=1'] if args.bounded_sparse_weak_after_selection else []),
        *(['PLAYBACK_TEST_TEXT_NEXT_CUE=1'] if args.bounded_sparse_next_cue or args.baseline_weak_next else []),
        *(['PLAYBACK_TEST_TEXT_BASELINE_NEXT=1'] if args.baseline_weak_next else []),
        *(['PLAYBACK_TEST_TEXT_STATUS=1'] if args.diagnostic_text_status else []),
        *(['PLAYBACK_TEST_TEXT_BLANK_STATUS=1'] if args.diagnostic_blank_status else []),
        *(['PLAYBACK_TEST_TEXT_INVALIDATE_ORIGIN=1'] if args.long_cue_origin_invalidated else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_DETACH=1'] if args.long_cue_surface_detach else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_WEAK=1'] if args.long_cue_surface_weak else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_NEXT=1'] if args.long_cue_surface_next else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_REJECTED_SEEK=1'] if args.surface_rejected_seek else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_NO_CONFIRM=1'] if args.surface_track_unconfirmed else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_AT_START=1'] if args.surface_at_start else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_EXTERNAL=1'] if args.surface_external else []),
        *(['PLAYBACK_TEST_TEXT_SURFACE_EXTERNAL_CONTROL=1'] if args.surface_external_control else []),
        *(['PLAYBACK_TEST_EXTERNAL_ACTUAL_FRAME=1'] if args.external_actual_frame else []),
        *(['PLAYBACK_TEST_OBSERVE_LATE_SURFACE=1'] if args.observe_late_surface else []),
        *(['PLAYBACK_TEST_TEXT_CHUNK_CAPTURE=1', 'PLAYBACK_TEST_TEXT_CAPTURE_TIMING=1'] if args.diagnostic_chunked_text else []),
        *(['PLAYBACK_TEST_OBSERVE_LATE_PLAYING=1'] if args.observe_late_playing else []),
        *(['PLAYBACK_TEST_EMBEDDED_SECOND_TRACK=1'] if args.cache_embedded_second_track else []),
        *(['PLAYBACK_TEST_SELECTOR_TRACE_LATE=1'] if args.trace_subtitle_selector else []),
        *(['PLAYBACK_TEST_TEXT_CACHE_TRACE=1'] if args.trace_subtitle_cache else []),
        *(['PLAYBACK_TEST_TEXT_SWITCH_GATE=1'] if args.diagnostic_text_switch_gate else []),
        *(['PLAYBACK_TEST_TEXT_FORCE_ACTIVATION=1'] if args.diagnostic_text_force_activation else []),
        *(['PLAYBACK_TEST_RECORDING_FALLBACK=1'] if args.cache_recording_fallback else []),
        *(['PLAYBACK_TEST_RECORDING_CONTEXT_TRACE=1'] if args.cache_recording_fallback else []),
        *(['PLAYBACK_TEST_RECORDING_CLOSE_CONTROL=1'] if args.cache_recording_close_control else []),
        *(['PLAYBACK_TEST_RECORDING_HOLD_CONTROL=1'] if args.cache_recording_hold_control else []),
        *(['PLAYBACK_TEST_RECORDING_REBIND_CONTROL=1'] if args.cache_recording_rebind_control else []),
        *(['PLAYBACK_TEST_RECORDING_AUTO_HANDOFF=1'] if args.cache_recording_auto_handoff else []),
        *(['PLAYBACK_TEST_RECORDING_HELD_GATE=' + args.cache_recording_interrupt] if args.cache_recording_interrupt else []),
        *(['PLAYBACK_TEST_SMALL_CACHE=1', 'PLAYBACK_TEST_INDEX_EVICT=1'] if args.cache_index_evict else []),
        *(['PLAYBACK_TEST_PROJECTION_HOLD=1', 'PLAYBACK_TEST_INDEX_INTERRUPT=' + args.cache_index_interrupt]
          if args.cache_index_interrupt else []),
        *(['PLAYBACK_TEST_LOOP_CONTROL=1', 'PLAYBACK_TEST_LOOP_TRACE=1'] if args.loop_control else []),
        *(['PLAYBACK_TEST_LOOP_RATE_CONTROL=1'] if args.loop_rate_control else []),
        *(['PLAYBACK_TEST_DEMUX_TRACE=1'] if args.trace_demux_late else []),
        *(['GST_DEBUG=queue2:5,qtdemux:5', 'GST_DEBUG_NO_COLOR=1'] if args.trace_queue else []),
        *(['PLAYBACK_TEST_SESSION_CACHE_DIR=' + remote] if args.section in ('network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest') and not args.cache_embedded_no_cache_control else []),
        *(['PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1'] if args.section == 'network-cache-latest' else []),
        *(['PLAYBACK_TEST_CACHE_HOLD_AFTER_LOOP_SEEK=1'] if args.cache_interrupt == 'loop-seek-late' else []),
        *(['PLAYBACK_TEST_LOOP_TRACE=1'] if args.cache_interrupt in ('loop-fail', 'loop-fail-2x', 'loop-rate-replace', 'loop-seek', 'loop-seek-late') else []),
        *(['PLAYBACK_TEST_CACHE_INTERRUPT=' + args.cache_interrupt] if args.cache_interrupt else []),
        *(['PLAYBACK_TEST_ERROR_DETAILS=1', 'PLAYBACK_NETWORK_BASE=' + args.network_base, 'PLAYBACK_NETWORK_TLS_BASE=' + args.tls_base,
           'PLAYBACK_NETWORK_BAD_TLS_BASE=' + args.untrusted_tls_base] if args.section in ('network', 'network-scrub', 'network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest') else []),
        'PLAYBACK_COMPAT_SECTION=' + args.section, 'LD_LIBRARY_PATH=' + remote,
        'CLASSPATH=' + remote + '/rate-test.jar', 'app_process', '/system/bin',
        'com.ai.playback.ratetest.NativeRateShell', remote, 'false']
    started = time.monotonic()
    log = results / 'device.log'
    print('verification_directory=' + str(results), flush=True)
    execution_error = None
    returncode = None
    with log.open('wb') as stream:
        try:
            process = subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT, timeout=195)
            returncode = process.returncode
        except subprocess.TimeoutExpired as error:
            execution_error = str(error)
    content = log.read_text(encoding='utf-8', errors='replace')
    if 'SUBTITLE_TIMEOUT_THREAD_TRACE=true' in content or 'SUBTITLE_PENDING_THREAD_TRACE=true' in content:
        for name in ('release-thread-pcs.txt', 'release-process-maps.txt', 'release-thread-names.txt'):
            try:
                (results / name).write_bytes(call(adb + ['exec-out', 'cat', remote + '/' + name]))
            except (RuntimeError, subprocess.TimeoutExpired) as error:
                (results / (name + '.unavailable')).write_text(str(error), encoding='utf-8')
    if args.trace_controls:
        try:
            (results / 'controls-trace.log').write_bytes(call(adb + ['exec-out', 'cat', remote + '/controls-trace.log']))
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            (results / 'controls-trace-unavailable.txt').write_text(str(error), encoding='utf-8')
    if args.resource_trace_library:
        try:
            (results / 'resource-trace.log').write_bytes(call(adb + ['exec-out', 'cat', remote + '/resource-trace.log']))
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            (results / 'resource-trace-unavailable.txt').write_text(str(error), encoding='utf-8')
    try:
        after = power_state(adb)
        fingerprint = call(adb + ['shell', 'getprop', 'ro.build.fingerprint']).decode().strip()
    except (RuntimeError, subprocess.TimeoutExpired) as error:
        after, fingerprint = 'unavailable', ''
        execution_error = str(error)
    pid = re.search(r'COMPAT_START pid=(\d+)', content)
    if pid:
        try:
            (results / 'logcat.log').write_bytes(call(adb + ['logcat', '-d', '--pid=' + pid[1], '-v', 'threadtime']))
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            (results / 'logcat-unavailable.txt').write_text(str(error), encoding='utf-8')
    assertions = []
    cache_markers = []
    if (results / 'logcat.log').is_file():
        device_logcat = (results / 'logcat.log').read_text(encoding='utf-8', errors='replace')
        assertions = [line for line in device_logcat.splitlines()
                      if 'GLib+GStreamer' in line and 'assertion' in line]
        if args.section in ('network-cache', 'network-cache-fallback', 'network-cache-mid', 'network-cache-latest'):
            cache_markers = [marker for marker in ('cache_enabled', 'cache_source_bound', 'cache_element_bound',
                             'cache_fallback_started', 'cache_fallback_done') if 'event=' + marker in device_logcat]
    passed = returncode == 0 and after == 'Awake' and not assertions and ('PASS: local compatibility section=' + args.section) in content
    if args.dense_text_capture:
        passed = passed and 'NETWORK_DENSE_TEXT_PLAYBACK result=PASS' in content
        if args.dense_text_select:
            passed = passed and 'NETWORK_DENSE_TEXT_SELECTED result=PASS' in content and 'NETWORK_DENSE_TEXT_CUES count=' in content
        if args.dense_text_switch: passed = passed and 'NETWORK_DENSE_TEXT_SWITCH result=PASS' in content
        if args.dense_text_early_seek: passed = passed and 'NETWORK_DENSE_TEXT_EARLY_SEEK result=PASS' in content
        if args.dense_text_long_restore: passed = passed and 'NETWORK_DENSE_TEXT_LONG_RESTORE result=PASS' in content
        if args.dense_text_capture != 'off':
            if args.dense_text_observe_partial:
                partials = [int(value) for value in re.findall(r'TEXT_CHUNK_STOP chunks=\d+ samples=(\d+)', content)]
                observed_partial = any(0 < count < 60000 for count in partials)
                passed = passed and (observed_partial or
                    ('samples=60000' in content and 'TEXT_CHUNK_TOTAL ' in content))
                if args.dense_text_switch: passed = passed and observed_partial
            else:
                if args.dense_text_long_restore:
                    match = re.search(r'TEXT_CHUNK_CAPTURE chunks=\d+ samples=(\d+)', content)
                    passed = passed and bool(match) and 60000 <= int(match.group(1)) <= 100000 and 'TEXT_CHUNK_TOTAL ' in content
                else:
                    passed = passed and 'samples=60000' in content and 'TEXT_CHUNK_TOTAL ' in content
    if args.section == 'network-cache': passed = passed and 'TEST_CACHE_EVENTS enabled,source,element result=PASS' in content
    if args.section in ('network-cache-fallback', 'network-cache-mid', 'network-cache-latest') and not args.cache_interrupt:
        passed = passed and 'TEST_CACHE_EVENTS enabled,source,element,fallback-start,fallback-done result=PASS' in content
    if args.cache_interrupt and not args.cache_embedded_no_fault_control:
        passed = passed and ('NETWORK_CACHE_INTERRUPT ' + args.cache_interrupt + ' result=PASS') in content
    if args.cache_index_interrupt:
        passed = passed and ('NETWORK_INDEX_INTERRUPT ' + args.cache_index_interrupt + ' result=PASS') in content
    if args.cache_index_fallback:
        passed = passed and 'NETWORK_INDEX_FALLBACK result=PASS' in content
    if args.cache_index_open:
        passed = passed and 'NETWORK_INDEX_OPEN_GOP result=PASS' in content
    if args.cache_index_unsupported_audio:
        passed = passed and 'NETWORK_INDEX_UNSUPPORTED_AUDIO result=PASS' in content
    if args.cache_index_unwatched and not args.cache_index_interrupt:
        passed = passed and 'NETWORK_INDEX_UNWATCHED result=PASS' in content
    if args.cache_index_overflow:
        passed = passed and 'NETWORK_INDEX_OVERFLOW result=PASS' in content
    if args.cache_index_overflow_resume:
        marker = 'NETWORK_INDEX_FALLBACK_CACHED_SEEK result=PASS' if args.cache_index_overflow_fallback else 'NETWORK_INDEX_BACKFILL_UNWATCHED result=PASS'
        passed = passed and 'NETWORK_INDEX_OVERFLOW_RESUME result=PASS' in content and marker in content
    if args.cache_origin_changed:
        passed = passed and 'NETWORK_CACHE_ORIGIN_CHANGED result=PASS' in content and 'NETWORK_CACHE_ORIGIN_REOPEN result=PASS' in content
    if args.cache_audio_fallback and args.cache_interrupt == 'play-rate-pause':
        passed = passed and 'NETWORK_CACHE_AUDIO_PAUSE result=PASS' in content
    if args.cache_audio_slow_wait:
        passed = passed and 'NETWORK_CACHE_AUDIO_SLOW_WAIT result=PASS' in content
    if args.cache_external_subtitle_fallback:
        passed = passed and 'NETWORK_CACHE_EXTERNAL_SUBTITLE result=PASS' in content
    if args.cache_recording_close_control:
        passed = passed and 'NETWORK_CACHE_RECORDING_CLOSE_CONTROL result=PASS' in content
    if args.cache_recording_hold_control:
        passed = passed and 'NETWORK_CACHE_RECORDING_HOLD_CONTROL result=PASS' in content
    if args.cache_recording_rebind_control:
        passed = passed and 'NETWORK_CACHE_RECORDING_REBIND_CONTROL result=PASS' in content
    if args.cache_recording_interrupt:
        passed = passed and ('NETWORK_CACHE_RECORDING_INTERRUPT ' + args.cache_recording_interrupt + ' result=PASS') in content
    if args.cache_embedded_subtitle_fallback:
        marker = ('NETWORK_LONG_CUE_FALLBACK result=PASS' if args.long_cue_fallback else
                  'NETWORK_TEXT_SURFACE_EXTERNAL result=PASS' if args.surface_external else
                  'NETWORK_LONG_CUE_SECOND_TRACK result=PASS' if args.long_cue_selection_control else
                  'NETWORK_LONG_CUE_VIDEO_ONLY result=PASS subtitle_not_checked=1' if args.long_cue_video_control else
                  'NETWORK_CACHE_EMBEDDED_NO_FAULT result=PASS' if args.cache_embedded_no_fault_control else
                  'NETWORK_CACHE_EMBEDDED_SUBTITLE result=PASS')
        passed = passed and marker in content
        if args.formal_text: passed = passed and ('NETWORK_FORMAL_TEXT ' + args.formal_text + ' result=PASS') in content
        if args.formal_text in ('strong', 'weak'):
            passed = passed and 'NETWORK_FORMAL_GAP_CONFIRMED result=PASS' in content
        if args.formal_interrupt:
            passed = passed and ('NETWORK_FORMAL_INTERRUPT ' + args.formal_interrupt + ' result=PASS') in content
        if args.formal_fallback_weak:
            passed = passed and 'NETWORK_FORMAL_FALLBACK_WEAK result=PASS' in content
        if args.long_cue_after_seek and args.formal_text != 'baseline':
            passed = passed and 'NETWORK_LONG_CUE_AFTER_SEEK result=PASS' in content
        if args.long_cue_surface_detach: passed = passed and 'NETWORK_TEXT_SURFACE_DETACH result=PASS' in content
        if args.long_cue_surface_next: passed = passed and 'NETWORK_TEXT_SURFACE_NEXT result=PASS' in content
        if args.surface_rejected_seek: passed = passed and 'NETWORK_TEXT_SURFACE_REJECTED_SEEK result=PASS' in content
        if args.surface_at_start: passed = passed and 'NETWORK_TEXT_SURFACE_START result=PASS' in content
        if args.surface_external: passed = passed and 'NETWORK_TEXT_SURFACE_EXTERNAL result=PASS' in content
        if args.bounded_sparse_next_cue or args.baseline_weak_next: passed = passed and 'NETWORK_WEAK_ORIGIN_NEXT_CUE result=PASS' in content
        if args.diagnostic_text_status:
            marker = ('NETWORK_TEXT_SURFACE_UNCONFIRMED result=PASS' if args.surface_track_unconfirmed else
                      'NETWORK_TEXT_SURFACE_WEAK result=PASS' if args.long_cue_surface_weak else
                      'NETWORK_TEXT_ORIGIN_INVALIDATED result=PASS' if args.long_cue_origin_invalidated else
                      'NETWORK_BLANK_TEXT_STATUS result=PASS' if args.diagnostic_blank_status else 'NETWORK_WEAK_ORIGIN_STATUS result=PASS')
            passed = passed and marker in content
        if args.diagnostic_chunked_text: passed = passed and 'TEXT_CHUNK_CAPTURE ' in content
    if args.cache_recording_fallback and not (args.cache_recording_close_control or args.cache_recording_hold_control or args.cache_recording_interrupt in ('stop', 'load', 'cancel-recording')):
        passed = passed and 'NETWORK_CACHE_RECORDING_FALLBACK result=PASS' in content
        if passed:
            try:
                import numpy as np
                marks = re.search(r'NETWORK_CACHE_RECORDING_MARKS failure_ms=(\d+) resumed_ms=(\d+) duration_ms=(\d+)', content)
                if not marks:
                    raise AssertionError('recording timeline markers missing')
                failure, resumed, duration = (int(value) / 1000 for value in marks.groups())
                recorded = results / 'cache-recording-fallback-output.mp4'
                call(adb + ['pull', remote + '/cache-recording-fallback-output.mp4', recorded])
                decoded = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(recorded), '-map', '0:a:0',
                                          '-ac', '1', '-ar', '48000', '-f', 'f32le', '-'],
                                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=True)
                samples = np.frombuffer(decoded.stdout, dtype='<f4')
                probe = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 'v:0',
                    '-show_entries', 'frame=best_effort_timestamp_time', '-of', 'json', str(recorded)],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=True)
                video = [float(frame['best_effort_timestamp_time']) for frame in json.loads(probe.stdout)['frames']
                         if 'best_effort_timestamp_time' in frame]
                windows = ((0.5, failure - 0.2), (resumed + 0.4, duration - 0.3))
                report = []
                for start, end in windows:
                    if end - start < 0.5 or sum(start <= stamp < end for stamp in video) < 5:
                        raise AssertionError(f'insufficient video across fallback: {start:.2f}..{end:.2f}')
                    selected = samples[int(start * 48000):int(end * 48000)]
                    if len(selected) < 24000:
                        raise AssertionError('insufficient audio across fallback')
                    rms = float(np.sqrt(np.mean(selected * selected)))
                    if rms < 0.0001:
                        raise AssertionError(f'silent recording window {start:.2f}..{end:.2f}')
                    report.append(dict(start_s=start, end_s=end, rms=rms))
                pictures = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(recorded), '-map', '0:v:0',
                    '-vf', 'fps=5,scale=64:48,format=gray', '-f', 'rawvideo', '-'],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=True)
                decoded_frames = np.frombuffer(pictures.stdout, dtype=np.uint8)
                if len(decoded_frames) % (64 * 48):
                    raise AssertionError('invalid decoded video size')
                decoded_frames = decoded_frames.reshape((-1, 64 * 48))
                def picture_at(seconds):
                    index = int(seconds * 5)
                    if index >= len(decoded_frames):
                        raise AssertionError(f'missing decoded video at {seconds:.2f}s')
                    return decoded_frames[index].astype(np.float32)
                before_frame = picture_at((windows[0][0] + windows[0][1]) / 2)
                during_frame = picture_at((failure + resumed) / 2)
                after_frame = picture_at(resumed + 0.6)
                later_frame = picture_at(duration - 0.5)
                luminance = [float(frame.mean()) for frame in (before_frame, during_frame, after_frame, later_frame)]
                movement = float(np.abs(later_frame - after_frame).mean())
                if min(luminance) < 8 or movement < 1:
                    raise AssertionError(f'blank or stationary recorded video: luminance={luminance}, movement={movement:.2f}')
                (results / 'recording-fallback-analysis.json').write_text(json.dumps(dict(
                    recording_sha256=digest(recorded), failure_s=failure, resumed_s=resumed,
                    duration_s=duration, video_frames=len(video), windows=report,
                    decoded_luminance=luminance, post_recovery_motion=movement), indent=2), encoding='utf-8')
            except (OSError, RuntimeError, subprocess.SubprocessError, AssertionError, ImportError, ValueError, KeyError) as error:
                passed = False
                execution_error = 'recording fallback verification: ' + str(error)
    if args.cache_audio_fallback and args.cache_interrupt in ('play-fail', 'play-rate-pause'):
        if args.cache_interrupt == 'play-fail':
            passed = passed and 'NETWORK_CACHE_AUDIO_FALLBACK result=PASS' in content
        passed = passed and 'NETWORK_CACHE_AUDIO_RECORDING result=PASS' in content
        if passed:
            try:
                recorded = results / 'cache-audio-fallback-output.mp4'
                call(adb + ['pull', remote + '/cache-audio-fallback-output.mp4', recorded])
                verify_second_audio_track(recorded, results / 'audio-spectrum.json')
            except (OSError, RuntimeError, subprocess.SubprocessError, AssertionError, ImportError) as error:
                passed = False
                execution_error = 'post-fallback audio verification: ' + str(error)
    summary = dict(device=args.device, section=args.section, before=before, after=after,
                   returncode=returncode, seconds=round(time.monotonic() - started, 2), passed=passed,
                   execution_error=execution_error,
                   gstreamer_assertions=assertions, cache_markers=cache_markers,
                   log=str(log), production_inputs={name: inputs[name] for name in LIBRARIES},
                   device_fingerprint=fingerprint)
    (results / 'results.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
    print(content, flush=True)
    print(json.dumps(summary), flush=True)
    if not passed:
        raise RuntimeError('Real acceptance failed; retain log and original budgets: ' + str(log))


if __name__ == '__main__':
    main()
