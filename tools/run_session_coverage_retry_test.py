"""Exercise a pending coverage retry against stop, source change, or release.

Runs the existing isolated Kotlin/HTTP probe with a debug-only deterministic
retry gate. Arguments are forwarded to run_kotlin_network_subtitle_test.py;
the selected mode must be one of the three surface interruption scenarios.
The app and fixtures are not installed or modified.
"""
import json
from pathlib import Path
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
MODES = {'cache-ranges-surface-stop', 'cache-ranges-surface-local', 'cache-ranges-surface-release'}


def main():
    args = sys.argv[1:]
    if '--mode' not in args or args.index('--mode') + 1 >= len(args) or args[args.index('--mode') + 1] not in MODES:
        raise SystemExit('select --mode cache-ranges-surface-stop, -local, or -release')
    out = ROOT / 'build/verification/coverage-retry-runner' / uuid.uuid4().hex
    out.mkdir(parents=True)
    java = (ROOT / 'android/src/test/device/KotlinSubtitleIdentityProbe.java').read_text(encoding='utf-8')
    needle = '                check(marked, "replacement request must be active at interruption");'
    if java.count(needle) != 1:
        raise RuntimeError('surface interruption test has changed; review the probe')
    java = java.replace(needle, needle + '''
                String retryPath = "/data/local/tmp/playback-retry-" + android.os.Process.myPid();
                File arm = new File(retryPath + ".arm");
                File scheduled = new File(retryPath + ".scheduled");
                check(arm.createNewFile(), "arm coverage retry test");
                long retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!scheduled.exists() && System.nanoTime() < retryDeadline) Thread.sleep(5);
                check(scheduled.exists(), "coverage retry must actually be scheduled");
                System.out.println("COVERAGE_RETRY_TEST_WINDOW_OPEN");
''')
    needle = '                awaitCacheDescriptorsReleased(mode);\n                System.out.println("CACHE_SURFACE_INTERRUPT result=PASS mode=" + mode);'
    if java.count(needle) != 1:
        raise RuntimeError('surface cleanup test has changed; review the probe')
    java = java.replace(needle, '''                awaitCacheDescriptorsReleased(mode);
                Thread.sleep(2300); // The held old callback would have run by now.
                check(session.getSessionCacheRanges().getValue() == null, "old retry republished cache ranges");
                if ("cache-ranges-surface-stop".equals(mode))
                    check(session.getState().getValue().getPhase() == PlaybackPhase.IDLE, "old retry changed stopped state");
                if ("cache-ranges-surface-release".equals(mode))
                    check(session.getState().getValue().getPhase() == PlaybackPhase.RELEASED, "old retry changed released state");
                if ("cache-ranges-surface-local".equals(mode))
                    check(session.getState().getValue().getGeneration() != initial.getGeneration(), "old retry changed source generation");
                check(scheduled.delete(), "remove coverage retry test marker");
                System.out.println("COVERAGE_RETRY_TEST_AFTER_DEADLINE");
                System.out.println("CACHE_SURFACE_INTERRUPT result=PASS mode=" + mode);''')
    java_path = out / 'KotlinCoverageRetryProbe.java'
    java_path.write_text(java, encoding='utf-8')

    inner = (ROOT / 'tools/run_kotlin_subtitle_identity_test.py').read_text(encoding='utf-8')
    inner = inner.replace('from run_native_rate_test import power_state',
                          f'import sys\nsys.path.insert(0, {str(ROOT / "tools")!r})\nfrom run_native_rate_test import power_state')
    inner = inner.replace('ROOT = Path(__file__).resolve().parents[1]', f'ROOT = Path({str(ROOT)!r})')
    needle = "source = ROOT / 'android/src/test/device/KotlinSubtitleIdentityProbe.java'"
    if inner.count(needle) != 1:
        raise RuntimeError('Kotlin runner source selection has changed')
    inner = inner.replace(needle, f"source = out / 'KotlinSubtitleIdentityProbe.java'\n        source.write_bytes(Path({str(java_path)!r}).read_bytes())")
    needle = "'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/probe.jar',"
    if inner.count(needle) != 1:
        raise RuntimeError('Kotlin runner environment has changed')
    inner = inner.replace(needle, needle + "\n                    'PLAYBACK_TEST_COVERAGE_RETRY_GATE=1',")
    inner_path = out / 'inner.py'
    inner_path.write_text(inner, encoding='utf-8')

    outer = (ROOT / 'tools/run_kotlin_network_subtitle_test.py').read_text(encoding='utf-8')
    outer = outer.replace('from local_playback_fixture import digest',
                          f'sys.path.insert(0, {str(ROOT / "tools")!r})\nfrom local_playback_fixture import digest')
    outer = outer.replace('ROOT = Path(__file__).resolve().parents[1]', f'ROOT = Path({str(ROOT)!r})')
    needle = "str(ROOT / 'tools/run_kotlin_subtitle_identity_test.py')"
    if outer.count(needle) != 1:
        raise RuntimeError('network runner entry has changed')
    outer = outer.replace(needle, f'str(Path({str(inner_path)!r}))')
    outer_path = out / 'outer.py'
    outer_path.write_text(outer, encoding='utf-8')
    process = subprocess.Popen([sys.executable, '-X', 'utf8', str(outer_path), *args], cwd=ROOT,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace')
    verification = None
    for line in process.stdout:
        print(line, end='', flush=True)
        if line.startswith('verification_directory='):
            verification = Path(line.strip().split('=', 1)[1])
    if process.wait() != 0 or verification is None:
        raise RuntimeError('network test failed or did not report its evidence directory')
    result = json.loads((verification / 'result.json').read_text(encoding='utf-8'))
    probe = (verification / 'probe.log').read_text(encoding='utf-8').splitlines()[0]
    if result.get('result') != 'PASS' or not probe.startswith('verification_directory='):
        raise RuntimeError('network probe did not pass')
    device_log = (Path(probe.split('=', 1)[1]) / 'device.log').read_text(encoding='utf-8')
    required = ('CACHE_RETRY_TEST_SCHEDULED', 'COVERAGE_RETRY_TEST_WINDOW_OPEN',
                'CACHE_RETRY_TEST_CANCELLED', 'COVERAGE_RETRY_TEST_AFTER_DEADLINE')
    positions = [device_log.find(marker) for marker in required]
    if any(position < 0 for position in positions) or positions != sorted(positions) or 'CACHE_RETRY_TEST_FIRED' in device_log:
        raise RuntimeError('retry scheduling/cancellation markers missing, out of order, or callback fired')
    print('PASS coverage retry cancellation and post-deadline checks', flush=True)


if __name__ == '__main__':
    main()
