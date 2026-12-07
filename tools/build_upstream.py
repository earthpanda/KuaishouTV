"""Prepare committed vendored inputs, then explicitly build with Cerbero on Linux/WSL."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

from upstream_sources import ROOT, verify_sources


def git(*args: str, env: dict | None = None, text: str | None = None) -> str:
    return subprocess.check_output(['git', *args], cwd=ROOT, input=text,
                                   text=True, encoding='utf-8', env=env).strip()


def prepare() -> tuple[Path, Path]:
    lock = verify_sources()
    if Path(git('rev-parse', '--show-toplevel')).resolve() != ROOT:
        raise RuntimeError('Build requires the playback-sdk Git repository.')
    if git('status', '--porcelain', '--untracked-files=all'):
        raise RuntimeError('Commit SDK/source changes first. Build input must correspond to one clean SDK commit.')
    sdk_commit = git('rev-parse', 'HEAD')
    source_tree = git('rev-parse', f'{sdk_commit}:third_party/gstreamer')
    for entry in git('ls-tree', '-r', sdk_commit, '--', 'third_party').splitlines():
        if entry.startswith('160000 '):
            raise RuntimeError('Vendored source contains a gitlink instead of ordinary source files.')

    # Cerbero expects a GStreamer repository rooted at meson.build, not an SDK
    # repository with a third_party prefix. Derive an ignored build-input repo
    # from committed Git objects; never initialize .git inside third_party.
    source_repo = ROOT / '.upstream/source-repositories/gstreamer.git'
    if not source_repo.exists():
        source_repo.parent.mkdir(parents=True, exist_ok=True)
        git('init', '--bare', '--quiet', str(source_repo))
    if git('--git-dir', str(source_repo), 'rev-parse', '--is-bare-repository') != 'true':
        raise RuntimeError('Generated source repository must be bare.')
    git('--git-dir', str(source_repo), 'fetch', '--quiet', '--no-tags', str(ROOT), sdk_commit)
    snapshot_env = os.environ.copy()
    snapshot_env.update({
        'GIT_AUTHOR_NAME': 'PlaybackSDK source snapshot',
        'GIT_AUTHOR_EMAIL': 'source-snapshot@playback-sdk.invalid',
        'GIT_COMMITTER_NAME': 'PlaybackSDK source snapshot',
        'GIT_COMMITTER_EMAIL': 'source-snapshot@playback-sdk.invalid',
        'GIT_AUTHOR_DATE': git('show', '-s', '--format=%cI', sdk_commit),
        'GIT_COMMITTER_DATE': git('show', '-s', '--format=%cI', sdk_commit),
    })
    snapshot = git('--git-dir', str(source_repo), 'commit-tree', source_tree,
                   env=snapshot_env, text=f'GStreamer source from PlaybackSDK {sdk_commit}\n')
    git('--git-dir', str(source_repo), 'update-ref', 'refs/heads/source', snapshot)
    git('--git-dir', str(source_repo), 'symbolic-ref', 'HEAD', 'refs/heads/source')

    generated = ROOT / '.upstream/cerbero-source.cbc'
    prefix = ROOT / '.upstream/source-built/arm64'
    generated.write_text(
        f'prefix = {str(prefix)!r}\n'
        f'recipes_commits = {{"gstreamer-1.0": {snapshot!r}}}\n'
        f'recipes_remotes = {{"gstreamer-1.0": {{"origin": {source_repo.as_uri()!r}}}}}\n',
        encoding='utf-8')
    (ROOT / '.upstream/source-build-input.json').write_text(json.dumps({
        'sdk_commit': sdk_commit,
        'upstream_baselines': lock['sources'],
        'gstreamer_tree': source_tree,
        'gstreamer_snapshot_commit': snapshot,
        'cerbero_tree': git('rev-parse', f'{sdk_commit}:third_party/cerbero'),
        'source_repository': str(source_repo),
        'prefix': str(prefix),
    }, indent=2) + '\n', encoding='utf-8')
    print(f'Prepared source input from SDK commit {sdk_commit}', flush=True)
    print(f'GStreamer snapshot {snapshot}; no upstream source downloaded or replaced.', flush=True)
    return generated, prefix


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--prepare-only', action='store_true', help='Prepare local Git snapshot/config only; no native build or bootstrap')
    parser.add_argument('--bootstrap', action='store_true', help='Install/build Cerbero prerequisites on Linux/WSL')
    parser.add_argument('--build', action='store_true', help='Compile the native Android development prefix on Linux/WSL')
    args = parser.parse_args()
    if not (args.prepare_only or args.bootstrap or args.build):
        parser.error('Choose --prepare-only, --bootstrap and/or --build; nothing runs by default')
    if args.prepare_only and (args.bootstrap or args.build):
        parser.error('--prepare-only cannot be combined with --bootstrap or --build')
    if not args.prepare_only and sys.platform != 'linux':
        parser.error('Native bootstrap/build requires Linux/WSL; --prepare-only also works on Windows')
    generated, prefix = prepare()
    if args.prepare_only:
        print('Source input preparation complete. No compiler, dependency bootstrap or Gradle was run.')
        return
    cerbero = ROOT / 'third_party/cerbero'
    command = [str(cerbero / 'cerbero-uninstalled'), '-c', str(cerbero / 'config/cross-android-arm64.cbc'), '-c', str(generated)]
    if args.bootstrap:
        subprocess.run(command + ['bootstrap'], cwd=cerbero, check=True)
    if args.build:
        subprocess.run(command + ['build', 'gst-android-1.0'], cwd=cerbero, check=True)
        print(f'Source-built development prefix: {prefix}')
        print('Select its parent with -PgstreamerAndroidRoot=.upstream/source-built and keep the build report.')


if __name__ == '__main__':
    main()
