"""Check vendored sources or download verified development inputs. Never replaces source."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
import tarfile
import time
from urllib.request import Request, urlopen

from upstream_sources import verify_sources

ROOT = Path(__file__).resolve().parents[1]
LOCK = json.loads((ROOT / 'upstream.lock.json').read_text(encoding='utf-8'))


def digest(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def download() -> Path:
    spec = LOCK['android_archive']
    target = ROOT / '.upstream' / Path(spec['url']).name
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists():
        if digest(target) != spec['sha256']:
            raise RuntimeError(f'Existing archive checksum mismatch: {target}')
        return target
    partial = target.with_suffix(target.suffix + '.part')
    offset = partial.stat().st_size if partial.exists() else 0
    headers = {'User-Agent': 'PlaybackSDK-source-bootstrap'}
    if offset:
        headers['Range'] = f'bytes={offset}-'
    with urlopen(Request(spec['url'], headers=headers), timeout=30) as response:
        resumed = response.status == 206
        if resumed and not response.headers.get('Content-Range', '').startswith(f'bytes {offset}-'):
            raise RuntimeError('Unexpected resume range')
        copied = offset if resumed else 0
        previous = time.monotonic()
        with partial.open('ab' if resumed else 'wb') as stream:
            while block := response.read(1024 * 1024):
                stream.write(block)
                copied += len(block)
                if time.monotonic() - previous >= 10:
                    print(f'Development archive: {copied // (1024 * 1024)} MiB', flush=True)
                    previous = time.monotonic()
    if digest(partial) != spec['sha256']:
        raise RuntimeError('Downloaded archive checksum mismatch; retained .part for inspection')
    partial.rename(target)
    print('Android development archive SHA-256 verified', flush=True)
    return target


def extract(archive: Path, architectures: set[str]) -> None:
    output = ROOT / '.upstream' / 'android'
    marker = output / 'prepared.json'
    archive_sha = LOCK['android_archive']['sha256']
    previous = json.loads(marker.read_text()) if marker.exists() else {}
    prepared = set(previous.get('architectures', [])) if previous.get('sha256') == archive_sha else set()
    prepared = {abi for abi in prepared if (output / abi).is_dir()}
    if architectures <= prepared:
        print('Android development files already prepared', flush=True)
        return
    architectures = architectures - prepared
    output.mkdir(parents=True, exist_ok=True)
    links = []
    with tarfile.open(archive, 'r:xz') as tar:
        count = 0
        for member in tar:
            name = PurePosixPath(member.name)
            if name.is_absolute() or '..' in name.parts:
                raise RuntimeError(f'Unsafe archive path: {member.name}')
            if not name.parts or name.parts[0] not in architectures:
                continue
            destination = output.joinpath(*name.parts)
            if destination.is_symlink():
                raise RuntimeError(f'Unexpected existing symlink: {destination}')
            if member.isdir():
                destination.mkdir(parents=True, exist_ok=True)
            elif member.isfile():
                destination.parent.mkdir(parents=True, exist_ok=True)
                with tar.extractfile(member) as src, destination.open('wb') as dst:
                    shutil.copyfileobj(src, dst, 1024 * 1024)
                destination.chmod(member.mode | 0o600)
            elif member.issym() or member.islnk():
                # Materialize safe links as files on Windows; no elevated symlink permission needed.
                link = (destination.parent / member.linkname) if member.issym() else output / member.linkname
                if not link.resolve().is_relative_to(output.resolve()):
                    raise RuntimeError(f'Unsafe archive link: {member.name}')
                links.append((destination, link))
            else:
                raise RuntimeError(f'Unsupported archive entry: {member.name}')
            count += 1
            if count % 2500 == 0:
                print(f'Extracted {count} development entries', flush=True)
    while links:
        pending = []
        for destination, link in links:
            if link.is_file():
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(link, destination)
            else:
                pending.append((destination, link))
        if len(pending) == len(links):
            raise RuntimeError(f'Unresolved archive links: {pending[:3]}')
        links = pending
    marker.write_text(json.dumps({'sha256': archive_sha, 'architectures': sorted(prepared | architectures)}, indent=2) + '\n', encoding='utf-8')
    print(f'Android development inputs ready: {output}', flush=True)


def sources() -> None:
    lock = verify_sources()
    for name, spec in lock['sources'].items():
        print(f'{name}: vendored source present; upstream baseline {spec["commit"]}', flush=True)
    print('No source download, reset or replacement performed. SDK Git commits track local modifications.', flush=True)


def java_sources() -> None:
    ndk = ROOT / '.upstream/android/arm64/share/gst-android/ndk-build'
    output = ROOT / '.upstream/java/org/freedesktop/gstreamer'
    output.mkdir(parents=True, exist_ok=True)
    source = (ndk / 'GStreamer.java').read_text(encoding='utf-8')
    # Subtitle text uses the host platform fonts; native font bundles are not copied. HTTPS uses the CA bundle.
    source = source.replace('//copyCaCertificates', 'copyCaCertificates')
    (output / 'GStreamer.java').write_text(source, encoding='utf-8')
    for plugin in ('androidmedia',):
        for file in (ndk / plugin).glob('*.java'):
            target = output / plugin / file.name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(file, target)
    cert = ROOT / '.upstream/android/arm64/etc/ssl/certs/ca-certificates.crt'
    target = ROOT / '.upstream/assets/ssl/certs/ca-certificates.crt'
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(cert, target)
    licenses = ROOT / '.upstream/android/arm64/share/licenses'
    shutil.copytree(licenses, ROOT / '.upstream/assets/third_party/gstreamer', dirs_exist_ok=True)
    shutil.copy2(ROOT / 'upstream.lock.json', ROOT / '.upstream/assets/third_party/upstream.lock.json')


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sources', action='store_true', help='Check source files already included in this repository; no download')
    parser.add_argument('--android', action='store_true')
    parser.add_argument('--abi', choices=['arm64', 'armv7', 'x86', 'x86_64'], action='append')
    args = parser.parse_args()
    if args.sources:
        sources()
    if args.android:
        extract(download(), set(args.abi or ['arm64']))
        java_sources()
    if not args.sources and not args.android:
        parser.error('Specify --sources and/or --android')


if __name__ == '__main__':
    main()
