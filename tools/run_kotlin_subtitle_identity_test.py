"""Exercise the actual AAR Kotlin session and native subtitle identities on Android.

Runs in an isolated shell ART process, with a generated local subtitle fixture and
an ImageReader. It installs no app, modifies no power settings, and does not use
the speaker. Requires an explicit device, Android SDK and already-built AAR.
"""
import argparse
from contextlib import nullcontext
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import uuid
import zipfile

from run_native_rate_test import power_state
from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]
EXTERNAL_CACHE_INTERRUPTS = ('external-cache-stop', 'external-cache-local', 'external-cache-release')
EXTERNAL_CACHE_MODES = ('external-cache-paused', 'external-cache-playing', *EXTERNAL_CACHE_INTERRUPTS)
AUDIO_CACHE_INTERRUPTS = ('audio-cache-stop', 'audio-cache-local')
AUDIO_CACHE_MODES = ('audio-cache-paused', 'audio-cache-playing', 'audio-cache-loop', 'audio-cache-whole',
                     *AUDIO_CACHE_INTERRUPTS)


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def dependency(cache, group, name, version):
    matches = list((cache / group / name / version).glob(f'*/{name}-{version}.jar'))
    if len(matches) != 1:
        raise RuntimeError(f'expected one cached {group}:{name}:{version}, got {len(matches)}')
    return matches[0]


def run(args, **kwargs):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, **kwargs)
    if result.returncode:
        raise RuntimeError(result.stdout.decode('utf-8', errors='replace'))
    return result.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, required=True)
    parser.add_argument('--fixture', type=Path, required=True)
    parser.add_argument('--legacy-wire', action='store_true', help='inject the older AAR cue format as a negative control')
    parser.add_argument('--surface-rebind', action='store_true', help='also verify actual Surface detach and reattachment')
    parser.add_argument('--surface-control', action='store_true', help='compare Surface behavior with an older AAR without injected callbacks')
    parser.add_argument('--surface-pending-selection', action='store_true', help='hold a subtitle selection during Surface detach in a debug AAR')
    parser.add_argument('--trace-surface', action='store_true', help='capture debug Surface position and seek markers')
    parser.add_argument('--trace-cache-buffer', action='store_true', help='enable debug-only buffering origin diagnostics')
    parser.add_argument('--surface-stale-message', action='store_true', help='inject stale async completion after detaching Surface')
    parser.add_argument('--surface-stale-control', action='store_true', help='diagnostic control using the previous stale-message behavior')
    parser.add_argument('--network-base', help='local controlled HTTP server for real SDK subtitle recovery')
    parser.add_argument('--external-keep-awake', action='store_true', help='caller already keeps the device awake')
    parser.add_argument('--formal-cache-load', action='store_true', help='use the internal session-cache load entry')
    parser.add_argument('--external-capacity-control', type=int, help='diagnostic capacity in MiB for external-cache-playing')
    parser.add_argument('--observe-external-reseek', action='store_true', help='after original startup failure, observe a reseek without changing the failure')
    parser.add_argument('--control-external-eviction', action='store_true', help='require confirmed target coverage then withdrawal before play')
    parser.add_argument('--test-multiqueue-time-cap', action='store_true', help='debug-only runtime time-limit experiment')
    parser.add_argument('--test-observe-queue', action='store_true', help='observe queue levels without changing their limits')
    parser.add_argument('--test-bounded-prefetch', action='store_true', help='debug-only bounded source-lead experiment')
    parser.add_argument('--test-prefetch-budget', action='store_true', help='derive diagnostic lead from actual cache slots')
    parser.add_argument('--test-protect-current-gop', action='store_true', help='debug-only current GOP protection experiment')
    parser.add_argument('--test-protect-gate-runway', action='store_true', help='debug-only gate runway protection experiment')
    parser.add_argument('--test-protect-rate-2', action='store_true', help='exercise gate runway protection at twice the playback rate')
    parser.add_argument('--test-protect-pause-prefetch', action='store_true', help='require new cached media while paused after protected playback')
    parser.add_argument('--test-gate-capacity-fallback', action='store_true', help='require a real gate demand budget failure and recovery')
    parser.add_argument('--test-gate-index-fallback', action='store_true', help='invalidate a held gate index and verify recovery')
    parser.add_argument('--test-gate-fallback-interrupt', choices=('stop', 'release', 'local'), help='interrupt a held gate capacity recovery')
    parser.add_argument('--test-gate-demand', action='store_true', help='exercise next-GOP reservation while playback continues')
    parser.add_argument('--test-prepare-before-gate', action='store_true', help='prepare a future-GOP candidate before gating writes')
    parser.add_argument('--trace-protect-wait', action='store_true', help='trace why diagnostic protection is waiting')
    parser.add_argument('--test-demand-without-evidence', action='store_true', help='diagnose reservations before a complete cached GOP')
    parser.add_argument('--test-gate-demand-only', action='store_true', help='validate the successful gate reservation and continued cached playback')
    parser.add_argument('--test-gate-handoff', action='store_true', help='replace a held gate reservation with an actual seek')
    parser.add_argument('--test-gate-interrupt', choices=('stop', 'release', 'local'), help='interrupt a held gate reservation')
    parser.add_argument('--observe-slow-fallback', action='store_true', help='observe recovery after the original playback deadline fails')
    parser.add_argument('--test-protect-long', action='store_true', help='require playback to 35 seconds with the cache still attached')
    parser.add_argument('--test-segmented-backpressure', action='store_true', help='debug-only segmented source writer')
    parser.add_argument('--test-read-lookbehind', action='store_true', help='debug-only previous-block retention experiment')
    parser.add_argument('--test-indexed-demand', action='store_true', help='debug-only indexed seek reservation experiment')
    parser.add_argument('--test-preexisting-protection', action='store_true', help='require old playback evidence before indexed seek')
    parser.add_argument('--test-overlapping-demand', action='store_true', help='replace a seek while indexed demand is held')
    parser.add_argument('--test-rejected-overlap', action='store_true', help='reject the replacing seek and retain the earlier one')
    parser.add_argument('--test-demand-capacity-fallback', action='store_true', help='force a demand capacity decision and verify network recovery')
    parser.add_argument('--test-real-demand-capacity', action='store_true', help='require the candidate to exceed the real slot budget')
    parser.add_argument('--test-demand-index-fallback', action='store_true', help='recover when indexed seek dependencies are unavailable')
    parser.add_argument('--test-index-second-audio', action='store_true', help='check unavailable index recovery with the second audio track selected')
    parser.add_argument('--test-audio-start-only', action='store_true', help='compare startup and second-audio selection without a seek')
    parser.add_argument('--test-unsupported-index-start', action='store_true', help='fall back when startup indexing rejects the media format')
    parser.add_argument('--test-unsupported-index-paused', action='store_true', help='trigger unsupported-index recovery while initially paused')
    parser.add_argument('--test-demand-fallback-interrupt', choices=('stop', 'local', 'release'), help='interrupt a held demand fallback')
    parser.add_argument('--test-prefetch-stop', action='store_true', help='stop while the debug source writer is waiting')
    parser.add_argument('--test-prefetch-seek', action='store_true', help='seek while the debug source writer is waiting')
    parser.add_argument('--test-prefetch-release', action='store_true', help='release while the debug source writer is waiting')
    parser.add_argument('--test-prefetch-local', action='store_true', help='switch to a local source while the debug source writer is waiting')
    parser.add_argument('--test-prefetch-pause-coverage', type=int, help='require this media time to be cached during the initial pause')
    parser.add_argument('--test-multiqueue-gate', action='store_true', help='debug-only single A/V queue runway experiment')
    parser.add_argument('--external-sustained-control', action='store_true', help='add actual-frame playback validation through 15 seconds')
    parser.add_argument('--test-low-storage', action='store_true', help='use the existing directory for a real low-storage fallback')
    parser.add_argument('--test-cache-source-404', action='store_true', help='verify unavailable storage does not mask a 404')
    parser.add_argument('--reuse-test-remote', help='reuse matching device test artifacts without pushing new files')
    parser.add_argument('--test-cache-bootstrap', action='store_true', help='enable debug-only cached source bootstrap experiment')
    parser.add_argument('--test-cache-bootstrap-miss', action='store_true', help='force the debug bootstrap read to miss')
    parser.add_argument('--test-cache-require-preroll', action='store_true', help='require graph preroll for the debug cache gate')
    parser.add_argument('--test-cache-preroll-hold', action='store_true', help='simulate a pending graph state for two seconds')
    parser.add_argument('--test-cache-preroll-pause', action='store_true', help='pause while the simulated gate is held')
    parser.add_argument('--test-cache-require-audio', action='store_true', help='require same-segment decoded audio for the debug gate')
    parser.add_argument('--trace-presentation', action='store_true', help='enable debug-only audio and video presentation trace')
    parser.add_argument('--play-during-surface-recovery', action='store_true', help='hold debug recovery and issue PLAY before continuing')
    parser.add_argument('--play-before-surface-recovery', action='store_true', help='issue PLAY after surface replacement but before held recovery')
    parser.add_argument('--capacity-stall-snapshot', action='store_true', help='pause source while checking bounded-cache range snapshots')
    parser.add_argument('--capacity-frame-targets', nargs=2, type=int, metavar=('A_MS', 'C_MS'), help='source frame positions for capacity ranges')
    parser.add_argument('--diagnose-slow-resume', action='store_true', help='observe slow recovery after preserving the original failed deadline')
    parser.add_argument('--trace-slow-demux', action='store_true', help='enable test-process GStreamer demux and queue logcat diagnostics')
    parser.add_argument('--test-sparse-multiqueue', action='store_true', help='enable debug-only sparse multiqueue experiment')
    parser.add_argument('--require-offline-low-water', action='store_true', help='observe actual low-water playback in the isolated seek comparison')
    parser.add_argument('--tight-cache-gap', nargs=3, type=int, metavar=('OFFSET', 'LENGTH', 'PRIOR_LENGTH'), help='debug-only controlled cached byte omission')
    parser.add_argument('--expect-gap-rejected', action='store_true', help='require the omitted lead-in to withdraw the B candidate')
    parser.add_argument('--test-cache-audio-hold', action='store_true', help='temporarily hide audio evidence from the debug gate')
    parser.add_argument('--network-mode', choices=(*EXTERNAL_CACHE_MODES, *AUDIO_CACHE_MODES, 'cache-reuse', 'cache-ranges', 'cache-ranges-source', 'cache-ranges-surface', 'cache-ranges-surface-online', 'cache-ranges-surface-prefix', 'cache-ranges-surface-changed', 'cache-ranges-surface-weak', 'cache-ranges-surface-weak-online', 'cache-ranges-surface-weak-fast', 'cache-ranges-surface-stop', 'cache-ranges-surface-local', 'cache-ranges-surface-release', 'cache-ranges-surface-no-bootstrap', 'cache-ranges-seek-audio', 'cache-ranges-tight-audio', 'network-seek-audio', 'cache-ranges-av', 'cache-ranges-stress', 'cache-ranges-scrub', 'cache-ranges-scrub-stress', 'cache-ranges-scrub-playing', 'cache-ranges-scrub-sync', 'cache-ranges-short', 'cache-ranges-speed-05', 'cache-ranges-speed-2', 'cache-av-baseline', 'pause-buffering', 'pause-settled-buffering', 'cache-ranges-evict', 'cache-ranges-fallback', 'plain-ignored-video-range', 'cached-ignored-video-range', 'cache-capacity', 'recording-cache', 'cache-unavailable', 'cached-source-404', 'cache-weak-origin', 'strong', 'weak', 'surface', 'loop', 'selection-pending-stop', 'selection-pending-source', 'concurrent-disable', 'concurrent-switch', 'concurrent-seek', 'concurrent-source', 'concurrent-local', 'concurrent-external', 'concurrent-stop', 'concurrent-fallback', 'fallback-pending-subtitle', 'fallback-pending-subtitle-stop', 'fallback-pending-subtitle-local', 'fallback-pending-audio', 'fallback-stop', 'fallback-seek', 'fallback-source', 'fallback-local', 'fallback-switch', 'fallback-disable', 'fallback-release', 'whole', 'whole-release', 'whole-release-trace-check', 'whole-release-no-text', 'whole-release-first-track', 'whole-release-stalled', 'whole-release-early', 'whole-release-text-stalled', 'whole-release-baseline', 'whole-release-baseline-playing', 'whole-trace', 'ignored-range', 'changed', 'fallback', 'fallback-weak', 'audio-error'))
    parser.add_argument('--gradle-cache', type=Path,
                        default=Path.home() / '.gradle/caches/modules-2/files-2.1')
    args = parser.parse_args()
    if bool(args.network_base) != bool(args.network_mode):
        parser.error('--network-base and --network-mode must be provided together')
    if bool(args.tight_cache_gap) != (args.network_mode == 'cache-ranges-tight-audio') or (args.tight_cache_gap and not args.formal_cache_load):
        parser.error('tight-cache gap requires the matching cached network scenario')
    if args.expect_gap_rejected and not args.tight_cache_gap:
        parser.error('gap rejection requires the controlled cache gap')
    if args.network_mode == 'network-seek-audio' and args.formal_cache_load:
        parser.error('ordinary network baseline must not enable session cache')
    if args.network_mode == 'cached-ignored-video-range' and not args.formal_cache_load:
        parser.error('cached Range comparison requires --formal-cache-load')
    if args.network_mode == 'cached-source-404' and (not args.formal_cache_load or not args.test_cache_source_404):
        parser.error('cached source 404 requires cache load and the 404 flag')
    if args.network_mode in (*EXTERNAL_CACHE_MODES, *AUDIO_CACHE_MODES, 'cache-ranges-seek-audio', 'cache-reuse', 'cache-ranges', 'cache-ranges-source', 'cache-ranges-surface', 'cache-ranges-surface-online', 'cache-ranges-surface-prefix', 'cache-ranges-surface-changed', 'cache-ranges-surface-weak', 'cache-ranges-surface-weak-online', 'cache-ranges-surface-weak-fast', 'cache-ranges-surface-stop', 'cache-ranges-surface-local', 'cache-ranges-surface-release', 'cache-ranges-surface-no-bootstrap', 'cache-ranges-av', 'cache-ranges-stress', 'cache-ranges-scrub', 'cache-ranges-scrub-stress', 'cache-ranges-scrub-playing', 'cache-ranges-scrub-sync', 'cache-ranges-short', 'cache-ranges-speed-05', 'cache-ranges-speed-2', 'cache-av-baseline', 'cache-ranges-evict', 'cache-ranges-fallback', 'cache-capacity', 'recording-cache') and not args.formal_cache_load:
        parser.error('cache recovery scenarios require --formal-cache-load')
    if args.network_mode in ('cache-unavailable', 'cache-weak-origin', 'fallback-pending-subtitle', 'fallback-pending-subtitle-stop', 'fallback-pending-subtitle-local', 'fallback-pending-audio') and not args.formal_cache_load:
        parser.error('this scenario requires --formal-cache-load')
    if args.surface_control and (not args.surface_rebind or not args.legacy_wire):
        parser.error('--surface-control requires --surface-rebind and --legacy-wire')
    if args.surface_pending_selection and (args.surface_rebind or args.legacy_wire):
        parser.error('--surface-pending-selection is a separate debug-only scenario')
    if args.surface_stale_control and not args.surface_stale_message:
        parser.error('--surface-stale-control requires --surface-stale-message')
    if args.surface_stale_message and not args.surface_rebind:
        parser.error('--surface-stale-message requires --surface-rebind')
    run_id = time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8]
    out = ROOT / 'build/verification/kotlin-subtitle-identity' / run_id
    out.mkdir(parents=True)
    result = {'result': 'IN_PROGRESS', 'artifact_sha256': digest(args.artifact),
              'fixture_sha256': digest(args.fixture), 'device': args.device}
    result['formal_cache_load'] = args.formal_cache_load
    print('verification_directory=' + str(out), flush=True)
    try:
        libraries = ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so')
        with zipfile.ZipFile(args.artifact) as aar:
            (out / 'classes.jar').write_bytes(aar.read('classes.jar'))
            for name in libraries:
                (out / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
        fallback = args.network_mode in ('fallback', 'fallback-weak', 'concurrent-fallback', 'fallback-pending-subtitle', 'fallback-pending-subtitle-stop', 'fallback-pending-subtitle-local', 'fallback-pending-audio', 'fallback-stop', 'fallback-seek', 'fallback-source', 'fallback-local', 'fallback-switch', 'fallback-disable', 'fallback-release')
        cache_bridge = fallback or bool(args.tight_cache_gap) or args.play_during_surface_recovery or args.play_before_surface_recovery
        if cache_bridge:
            compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
            run([compiler, '-std=c++17', '-shared', '-fPIC', '-Wall', '-Wextra',
                 ROOT / 'android/src/test/cpp/kotlin_cache_probe.cpp', '-ldl', '-o', out / 'libkotlin_cache_probe.so'], timeout=90)
        thread_trace = bool(args.network_mode and (args.network_mode.startswith('whole-release') or
            args.network_mode in (*EXTERNAL_CACHE_MODES, *AUDIO_CACHE_MODES, 'recording-cache', 'whole-trace', 'fallback-release')))
        if thread_trace:
            compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
            trace_source = ROOT / 'android/src/test/cpp/subtitle_thread_trace.cpp'
            result['thread_trace_source_sha256'] = digest(trace_source)
            run([compiler, '-std=c++17', '-shared', '-fPIC', '-Wall', '-Wextra', '-Werror',
                 trace_source, '-o', out / 'libsubtitle_thread_trace.so'], timeout=90)
        android_jar = args.sdk / 'platforms/android-35/android.jar'
        stdlib = dependency(args.gradle_cache, 'org.jetbrains.kotlin', 'kotlin-stdlib', '2.3.10')
        core = dependency(args.gradle_cache, 'org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.7.3')
        android = dependency(args.gradle_cache, 'org.jetbrains.kotlinx', 'kotlinx-coroutines-android', '1.7.3')
        jars = [out / 'classes.jar', stdlib, core, android]
        result['inputs'] = {str(path): digest(path) for path in jars}
        source = ROOT / 'android/src/test/device/KotlinSubtitleIdentityProbe.java'
        result['test_source_sha256'] = digest(source)
        classes = out / 'probe-classes'
        classes.mkdir()
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp',
             os.pathsep.join(str(path) for path in [android_jar, *jars]), '-d', classes, source], timeout=60)
        dex = out / 'probe.jar'
        run([args.sdk / 'build-tools/35.0.0/d8.bat', '--min-api', '26', '--lib', android_jar,
             '--output', dex, *jars, *classes.rglob('*.class')], timeout=90)
        result['dex_sha256'] = digest(dex)
        adb = ['adb', '-s', args.device]
        remote = args.reuse_test_remote or '/data/local/tmp/playback-kotlin-subtitle-' + run_id
        reusable_modes = (None, 'cache-unavailable', 'cache-reuse', 'cache-ranges-source',
                          'cache-ranges-surface-stop', 'cache-ranges-surface-local', 'cache-ranges-surface-weak',
                          'cache-ranges-surface-release', 'cached-ignored-video-range', 'cache-weak-origin',
                          'strong', 'weak', 'ignored-range', 'surface', 'loop', 'whole', 'fallback', 'fallback-weak', 'fallback-seek', 'concurrent-fallback')
        if args.reuse_test_remote and (args.network_mode not in reusable_modes or
                not re.fullmatch(r'/data/local/tmp/playback-kotlin-subtitle-[0-9a-f-]+', remote)):
            raise ValueError('remote reuse is limited to verified cache test directories and modes')
        result['remote'] = remote
        with (nullcontext([]) if args.external_keep_awake else keep_awake(adb)) as wake_errors:
            result['power_before'] = power_state(adb)
            if result['power_before'] != 'Awake':
                raise RuntimeError('device is not awake; no test started')
            if not args.reuse_test_remote:
                run([*adb, 'shell', 'mkdir', '-p', remote], timeout=15)
            for path in [dex, *(out / name for name in libraries), *([out / 'libkotlin_cache_probe.so'] if cache_bridge else []),
                         *([out / 'libsubtitle_thread_trace.so'] if thread_trace else []), args.fixture]:
                target = remote + ('/subtitles.mkv' if path == args.fixture else '/' + path.name)
                if not args.reuse_test_remote:
                    run([*adb, 'push', path, target], timeout=60)
                if run([*adb, 'shell', 'sha256sum', target], timeout=15).decode().split()[0] != digest(path):
                    raise RuntimeError('device input digest mismatch: ' + path.name)
            trace_file = (out / 'surface-logcat.log').open('wb') if args.trace_surface else None
            trace = subprocess.Popen([*adb, 'logcat', '-T', '1', '-v', 'time', '-s',
                'PlaybackTextProbe:I', 'PlaybackSubtitles:I', '*:S'], stdout=trace_file, stderr=subprocess.STDOUT) if trace_file else None
            try:
                execution = subprocess.run([*adb, 'shell', 'timeout', '-s', 'KILL', '90', 'env',
                    'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/probe.jar',
                    *(['PLAYBACK_TEST_USE_EXISTING_CACHE_DIR=1'] if args.test_low_storage else []),
                    *(['PLAYBACK_TEST_CACHE_SOURCE_404=1'] if args.test_cache_source_404 else []),
                    *(['PLAYBACK_TEST_CACHE_BUFFER_TRACE=1'] if args.trace_cache_buffer else []),
                    *(['PLAYBACK_TEST_EXTERNAL_CAPACITY_MIB=' + str(args.external_capacity_control)] if args.external_capacity_control else []),
                    *(['PLAYBACK_TEST_EXTERNAL_RESEEK_OBSERVE=1'] if args.observe_external_reseek else []),
                    *(['PLAYBACK_TEST_EXTERNAL_EVICT_CONTROL=1'] if args.control_external_eviction else []),
                    *(['PLAYBACK_TEST_MULTIQUEUE_TIME_CAP=1'] if args.test_multiqueue_time_cap else []),
                    *(['PLAYBACK_TEST_OBSERVE_QUEUE=1'] if args.test_observe_queue else []),
                    *(['PLAYBACK_TEST_BOUNDED_PREFETCH=1'] if args.test_bounded_prefetch else []),
                    *(['PLAYBACK_TEST_PREFETCH_USE_BUDGET=1'] if args.test_prefetch_budget else []),
                    *(['PLAYBACK_TEST_PROTECT_CURRENT_GOP=1'] if args.test_protect_current_gop else []),
                    *(['PLAYBACK_TEST_PROTECT_GATE_RUNWAY=1'] if args.test_protect_gate_runway else []),
                    *(['PLAYBACK_TEST_PROTECT_RATE_2=1'] if args.test_protect_rate_2 else []),
                    *(['PLAYBACK_TEST_PROTECT_PAUSE_PREFETCH=1'] if args.test_protect_pause_prefetch else []),
                    *(['PLAYBACK_TEST_GATE_DEMAND=1'] if args.test_gate_capacity_fallback or args.test_gate_index_fallback or args.test_gate_demand else []),
                    *(['PLAYBACK_TEST_PREPARE_BEFORE_GATE=1'] if args.test_prepare_before_gate else []),
                    *(['PLAYBACK_TEST_TRACE_PROTECT_WAIT=1'] if args.trace_protect_wait else []),
                    *(['PLAYBACK_TEST_DEMAND_WITHOUT_EVIDENCE=1'] if args.test_demand_without_evidence else []),
                    *(['PLAYBACK_TEST_GATE_DEMAND_ONLY=1'] if args.test_gate_demand_only else []),
                    *(['PLAYBACK_TEST_GATE_DEMAND_HOLD=1'] if args.test_gate_handoff or args.test_gate_interrupt else []),
                    *(['PLAYBACK_TEST_GATE_INTERRUPT=' + args.test_gate_interrupt] if args.test_gate_interrupt else []),
                    *(['PLAYBACK_TEST_GATE_DEMAND_CAPACITY=1'] if args.test_gate_capacity_fallback else []),
                    *(['PLAYBACK_TEST_GATE_FALLBACK_INTERRUPT=' + args.test_gate_fallback_interrupt, 'PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1'] if args.test_gate_fallback_interrupt else []),
                    *(['PLAYBACK_TEST_GATE_DEMAND_HOLD=1', 'PLAYBACK_TEST_GATE_INVALIDATE_INDEX=1'] if args.test_gate_index_fallback else []),
                    *(['PLAYBACK_TEST_OBSERVE_SLOW_FALLBACK=1'] if args.observe_slow_fallback else []),
                    *(['PLAYBACK_TEST_PROTECT_LONG=1'] if args.test_protect_long else []),
                    *(['PLAYBACK_TEST_SEGMENTED_BACKPRESSURE=1'] if args.test_segmented_backpressure else []),
                    *(['PLAYBACK_TEST_READ_LOOKBEHIND=1'] if args.test_read_lookbehind else []),
                    *(['PLAYBACK_TEST_INDEXED_DEMAND=1'] if args.test_indexed_demand else []),
                    *(['PLAYBACK_TEST_PREEXISTING_PROTECTION=1'] if args.test_preexisting_protection else []),
                    *(['PLAYBACK_TEST_OVERLAPPING_DEMAND=1'] if args.test_overlapping_demand else []),
                    *(['PLAYBACK_TEST_REJECT_OVERLAPPING_SEEK=1'] if args.test_rejected_overlap else []),
                    *(['PLAYBACK_TEST_DEMAND_CAPACITY_FALLBACK=1'] if args.test_demand_capacity_fallback else []),
                    *(['PLAYBACK_TEST_FORCE_DEMAND_CAPACITY=1'] if args.test_demand_capacity_fallback and not args.test_real_demand_capacity else []),
                    *(['PLAYBACK_TEST_REAL_DEMAND_CAPACITY=1'] if args.test_real_demand_capacity else []),
                    *(['PLAYBACK_TEST_DEMAND_INDEX_FALLBACK=1'] if args.test_demand_index_fallback else []),
                    *(['PLAYBACK_TEST_INDEX_SECOND_AUDIO=1'] if args.test_index_second_audio else []),
                    *(['PLAYBACK_TEST_AUDIO_START_ONLY=1'] if args.test_audio_start_only else []),
                    *(['PLAYBACK_TEST_UNSUPPORTED_INDEX_START=1'] if args.test_unsupported_index_start else []),
                    *(['PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED=1'] if args.test_unsupported_index_paused else []),
                    *(['PLAYBACK_TEST_QUIET_CACHE_TRACE=1'] if args.test_unsupported_index_paused else []),
                    *(['PLAYBACK_TEST_RECOVERY_EVENT_FILE=' + remote + '/cache-recovery-events.txt'] if args.test_unsupported_index_paused else []),
                    *(['PLAYBACK_TEST_DEMAND_FALLBACK_INTERRUPT=' + args.test_demand_fallback_interrupt, 'PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1'] if args.test_demand_fallback_interrupt else []),
                    *(['PLAYBACK_TEST_PREFETCH_STOP=1'] if args.test_prefetch_stop else []),
                    *(['PLAYBACK_TEST_PREFETCH_SEEK=1'] if args.test_prefetch_seek else []),
                    *(['PLAYBACK_TEST_PREFETCH_RELEASE=1'] if args.test_prefetch_release else []),
                    *(['PLAYBACK_TEST_PREFETCH_LOCAL=1'] if args.test_prefetch_local else []),
                    *(['PLAYBACK_TEST_PAUSE_COVERAGE_MS=' + str(args.test_prefetch_pause_coverage)] if args.test_prefetch_pause_coverage is not None else []),
                    *(['PLAYBACK_TEST_MULTIQUEUE_GATE=1'] if args.test_multiqueue_gate else []),
                    *(['PLAYBACK_TEST_EXTERNAL_SUSTAINED=1'] if args.external_sustained_control else []),
                    *(['PLAYBACK_TEST_CACHE_BOOTSTRAP=1'] if args.test_cache_bootstrap else []),
                    *(['PLAYBACK_TEST_CACHE_BOOTSTRAP_MISS=1'] if args.test_cache_bootstrap_miss else []),
                    *(['PLAYBACK_TEST_CACHE_REQUIRE_PREROLL=1'] if args.test_cache_require_preroll else []),
                    *(['PLAYBACK_TEST_CACHE_PREROLL_HOLD=1'] if args.test_cache_preroll_hold else []),
                    *(['PLAYBACK_TEST_CACHE_PREROLL_PAUSE=1'] if args.test_cache_preroll_pause else []),
                    *(['PLAYBACK_TEST_CACHE_REQUIRE_AUDIO=1'] if args.test_cache_require_audio else []),
                    *(['PLAYBACK_TEST_PRESENTATION_TRACE=1'] if args.trace_presentation else []),
                    *(['PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1', 'PLAYBACK_TEST_SURFACE_RECOVERY_PLAY=1'] if args.play_during_surface_recovery else []),
                    *(['PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1', 'PLAYBACK_TEST_SURFACE_RECOVERY_PLAY_BEFORE=1'] if args.play_before_surface_recovery else []),
                    *(['PLAYBACK_TEST_CAPACITY_STALL_SNAPSHOT=1'] if args.capacity_stall_snapshot else []),
                    *(['PLAYBACK_TEST_CAPACITY_A_MS=' + str(args.capacity_frame_targets[0]),
                       'PLAYBACK_TEST_CAPACITY_C_MS=' + str(args.capacity_frame_targets[1])] if args.capacity_frame_targets else []),
                    *(['PLAYBACK_TEST_OBSERVE_SLOW_RESUME=1', 'PLAYBACK_TEST_BUFFER_PERIODIC=1'] if args.diagnose_slow_resume else []),
                    *(['PLAYBACK_TEST_SPARSE_MULTIQUEUE=1'] if args.test_sparse_multiqueue else []),
                    *(['GST_DEBUG=*:0,qtdemux:3,queue2:4,multiqueue:4', 'GST_DEBUG_NO_COLOR=1'] if args.trace_slow_demux else []),
                    *(['PLAYBACK_TEST_REQUIRE_LOW_WATER=1'] if args.require_offline_low_water else []),
                    *(['PLAYBACK_TEST_CACHE_OMIT=1', 'PLAYBACK_TEST_OMIT_OFFSET=' + str(args.tight_cache_gap[0]),
                       'PLAYBACK_TEST_OMIT_LENGTH=' + str(args.tight_cache_gap[1]),
                       'PLAYBACK_TEST_PRIOR_LENGTH=' + str(args.tight_cache_gap[2])] if args.tight_cache_gap else []),
                    *(['PLAYBACK_TEST_EXPECT_GAP_REJECTED=1'] if args.expect_gap_rejected else []),
                    *(['PLAYBACK_TEST_CACHE_AUDIO_HOLD=1'] if args.test_cache_audio_hold else []),
                    *(['PLAYBACK_TEST_ERROR_DETAILS=1'] if args.test_cache_bootstrap else []),
                    *(['PLAYBACK_TEST_LEGACY_CUE_WIRE=1'] if args.legacy_wire else []),
                    *(['PLAYBACK_TEST_KOTLIN_SURFACE_REBIND=1'] if args.surface_rebind else []),
                    *(['PLAYBACK_TEST_KOTLIN_SURFACE_CONTROL=1'] if args.surface_control else []),
                    *(['PLAYBACK_TEST_SURFACE_HOLD_SELECTION=1'] if args.surface_pending_selection or args.network_mode in ('selection-pending-stop', 'selection-pending-source', 'fallback-pending-subtitle', 'fallback-pending-subtitle-stop', 'fallback-pending-subtitle-local') else []),
                    *(['PLAYBACK_TEST_HOLD_AUDIO_SELECTION=1'] if args.network_mode == 'fallback-pending-audio' else []),
                    *(['PLAYBACK_TEST_SURFACE_STALE_ASYNC=1'] if args.surface_stale_message else []),
                    *(['PLAYBACK_TEST_SURFACE_STALE_CONTROL=1'] if args.surface_stale_control else []),
                    *(['PLAYBACK_TEST_AUDIO_DEQUEUE_ERROR=1'] if args.network_mode == 'audio-error' else []),
                    *(['PLAYBACK_TEST_LOOP_TRACE=1'] if args.network_mode and args.network_mode.startswith('whole') else []),
                    *(['PLAYBACK_TEST_RELEASE_TRACE=1'] if args.network_mode and args.network_mode.startswith('whole-release') else []),
                    *(['PLAYBACK_TEST_RELEASE_TRACE_HOLD=1'] if args.network_mode == 'whole-release-trace-check' else []),
                    *(['PLAYBACK_TEST_KOTLIN_NETWORK_BASE=' + args.network_base,
                       'PLAYBACK_TEST_KOTLIN_NETWORK_MODE=' + args.network_mode] if args.network_base else []),
                    *(['PLAYBACK_TEST_FORMAL_CACHE_DIR=' + remote] if args.formal_cache_load else []),
                    *(['PLAYBACK_TEST_SESSION_CACHE_DIR=' + remote, 'PLAYBACK_TEST_FORMAL_FALLBACK=1',
                       'PLAYBACK_TEST_EMBEDDED_SUBTITLE_FALLBACK=1'] if fallback else []),
                    *(['PLAYBACK_TEST_DROP_DISTANT_CUE=1'] if args.network_mode == 'concurrent-fallback' or
                        (args.formal_cache_load and args.network_mode == 'concurrent-switch') else []),
                    *(['PLAYBACK_TEST_CACHE_RECOVERY_HOLD=1'] if args.network_mode in (*EXTERNAL_CACHE_INTERRUPTS, *AUDIO_CACHE_INTERRUPTS, 'fallback-pending-subtitle-stop', 'fallback-pending-subtitle-local', 'fallback-stop', 'fallback-seek', 'fallback-source', 'fallback-local', 'fallback-switch', 'fallback-disable', 'fallback-release') else []),
                    *(['PLAYBACK_TEST_TEXT_CACHE_TRACE=1'] if args.trace_surface else []), 'app_process', '/system/bin',
                    'com.ai.playback.probe.KotlinSubtitleIdentityProbe', remote],
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=105)
            finally:
                if trace:
                    trace.terminate()
                    trace.wait(timeout=5)
                if trace_file:
                    trace_file.close()
            (out / 'device.log').write_bytes(execution.stdout)
            result['device_exit_code'] = execution.returncode
            pid = re.search(rb'(?m)^KOTLIN_PROBE_PID=(\d+)', execution.stdout)
            if pid:
                print('KOTLIN_PROBE_PID=' + pid[1].decode('ascii'), flush=True)
            if b'NETWORK_RELEASE_THREAD_TRACE=true' in execution.stdout or b'NETWORK_THREAD_TRACE_CONTROL=true' in execution.stdout:
                for name in ('release-thread-pcs.txt', 'release-process-maps.txt', 'release-thread-names.txt'):
                    trace = subprocess.run([*adb, 'exec-out', 'cat', remote + '/' + name],
                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=15)
                    (out / name).write_bytes(trace.stdout)
            result['power_after'] = power_state(adb)
            result['fingerprint'] = run([*adb, 'shell', 'getprop', 'ro.build.fingerprint'], timeout=15).decode().strip()
            expected = b'KOTLIN_NETWORK_SUBTITLE result=PASS' if args.network_base else b'KOTLIN_SUBTITLE_IDENTITY result=PASS'
            if execution.returncode or expected not in execution.stdout:
                raise RuntimeError('device probe failed; see device.log')
            if args.surface_rebind and b'KOTLIN_SUBTITLE_SURFACE_REBIND result=PASS' not in execution.stdout:
                raise RuntimeError('Surface rebind probe did not finish; see device.log')
            if args.surface_pending_selection and b'KOTLIN_SUBTITLE_SURFACE_PENDING result=PASS' not in execution.stdout:
                raise RuntimeError('pending selection probe did not finish; see device.log')
            if args.surface_stale_message and b'SURFACE_STALE_ASYNC_TEST pending=1' not in execution.stdout:
                raise RuntimeError('stale-message injection was not observed with a preserved pending seek')
            if wake_errors or result['power_after'] != 'Awake':
                raise RuntimeError('device wake verification failed: ' + str(wake_errors))
        result['result'] = 'PASS'
    except Exception as failure:
        result['result'] = 'FAIL'
        result['failure'] = repr(failure)
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
