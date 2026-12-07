"""Fetch checksum-locked Android inputs with bounded parallel HTTP ranges; no compilation."""
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from urllib.request import Request, urlopen
import shutil
import prepare_upstream as upstream


def main():
    spec = upstream.LOCK['android_archive']
    target = upstream.ROOT / '.upstream' / Path(spec['url']).name
    chunks = upstream.ROOT / '.upstream' / 'download-chunks'
    chunks.mkdir(parents=True, exist_ok=True)
    if not target.exists():
        with urlopen(Request(spec['url'], method='HEAD'), timeout=30) as response:
            total = int(response.headers['Content-Length'])
        size = 8 * 1024 * 1024
        original = target.with_suffix(target.suffix + '.part')
        available = original.stat().st_size if original.exists() else 0

        def fetch(index):
            begin = index * size
            end = min(total, begin + size) - 1
            expected = end - begin + 1
            part = chunks / f'{index:05}.chunk'
            if part.exists() and part.stat().st_size == expected:
                return expected
            if end < available:
                with original.open('rb') as src, part.open('wb') as dst:
                    src.seek(begin)
                    dst.write(src.read(expected))
                return expected
            last = None
            for _ in range(3):
                try:
                    request = Request(spec['url'], headers={'Range': f'bytes={begin}-{end}'})
                    with urlopen(request, timeout=30) as response:
                        if response.status != 206 or not response.headers.get('Content-Range', '').startswith(f'bytes {begin}-{end}/'):
                            raise RuntimeError('Server did not honor exact byte range')
                        with part.open('wb') as dst:
                            shutil.copyfileobj(response, dst, 1024 * 1024)
                    if part.stat().st_size != expected:
                        raise RuntimeError('Incomplete HTTP range')
                    return expected
                except Exception as error:
                    last = error
            raise RuntimeError(f'Range {index} failed: {last}')

        count = (total + size - 1) // size
        finished = 0
        with ThreadPoolExecutor(max_workers=12) as executor:
            for future in as_completed([executor.submit(fetch, i) for i in range(count)]):
                finished += future.result()
                print(f'Verified-length ranges: {finished // (1024 * 1024)}/{total // (1024 * 1024)} MiB', flush=True)
        assembled = target.with_suffix(target.suffix + '.assembled')
        with assembled.open('wb') as dst:
            for i in range(count):
                with (chunks / f'{i:05}.chunk').open('rb') as src:
                    shutil.copyfileobj(src, dst, 1024 * 1024)
        if upstream.digest(assembled) != spec['sha256']:
            raise RuntimeError('Final archive checksum mismatch')
        assembled.rename(target)
    if upstream.digest(target) != spec['sha256']:
        raise RuntimeError('Existing archive checksum mismatch')
    print('Whole Android archive SHA-256 verified', flush=True)
    upstream.extract(target, {'arm64'})
    upstream.java_sources()


if __name__ == '__main__':
    main()
