"""Deterministic local-only media matrix. Generated assets stay under build, never in the APK."""
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import subprocess


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def call(command):
    result = subprocess.run([str(x) for x in command], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=90)
    if result.returncode:
        raise RuntimeError(result.stdout.decode('utf-8', errors='replace'))
    return result.stdout


def generate(directory):
    directory.mkdir(parents=True, exist_ok=True)
    manifest = directory / 'manifest.json'
    recipe = digest(Path(__file__))
    if manifest.is_file():
        previous = json.loads(manifest.read_text(encoding='utf-8'))
        if previous.get('recipe') == recipe and all(
                (directory / name).is_file() and digest(directory / name) == value
                for name, value in previous['files'].items()):
            return previous
    ffmpeg = ['ffmpeg', '-v', 'error', '-nostdin', '-y']

    def encode(name, rate=24, duration=4, size='320x240', codec='libx264', extra=()):
        options = ['-preset', 'ultrafast', '-threads', '2', '-bf', '2', '-g', str(rate * 2)]
        if codec == 'libx265':
            options += ['-x265-params', 'pools=1:frame-threads=1:log-level=error', '-tag:v', 'hvc1']
        call(ffmpeg + ['-f', 'lavfi', '-i', f'testsrc2=size={size}:rate={rate}',
             '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', str(duration),
             *extra, '-c:v', codec, *options, '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '2',
             '-movflags', '+faststart', directory / name])

    encode('h264.mp4')
    call(ffmpeg + ['-i', directory / 'h264.mp4', '-c', 'copy', directory / 'h264.mkv'])
    call(ffmpeg + ['-i', directory / 'h264.mp4', '-an', '-c:v', 'copy', '-movflags', '+faststart', directory / 'silent.mp4'])
    encode('60fps.mp4', rate=60)
    encode('vfr.mp4', rate=30, extra=('-vf', 'select=not(eq(mod(n\\,3)\\,1))', '-fps_mode', 'vfr'))
    call(ffmpeg + ['-i', directory / 'h264.mp4', '-c', 'copy', '-metadata:s:v:0', 'rotate=90', directory / 'rot90.mp4'])
    encode('hevc.mp4', rate=30, codec='libx265')
    encode('long.mp4', rate=10, duration=600, size='128x96')
    # Retain the original low-resolution sample: some hardware rejects 128x96.
    # Duration/seek coverage uses the same 320x240 size as the known-good short file.
    encode('long-supported.mp4', rate=10, duration=600)
    call(ffmpeg + ['-i', directory / 'h264.mp4', '-vn', '-c:a', 'copy', directory / 'audio.m4a'])
    call(ffmpeg + ['-i', directory / 'long.mp4', '-i', directory / 'h264.mp4', '-t', '4',
                  '-map', '0:v', '-map', '1:v', '-map', '1:a', '-c', 'copy', directory / 'mixed-video.mkv'])
    (directory / 'empty.mp4').write_bytes(b'')
    (directory / 'invalid.mp4').write_bytes(b'This is a non-media compatibility fixture.\n' * 32)
    original = (directory / 'h264.mp4').read_bytes()
    (directory / 'truncated.mp4').write_bytes(original[:len(original) // 2])
    rows = []
    facts = {}
    for name, file, modes, target in (
            ('h264', 'h264.mp4', (0, 1, 2), 1000),
            ('mkv', 'h264.mkv', (1,), 1000), ('silent', 'silent.mp4', (1,), 1000),
            ('60fps', '60fps.mp4', (1,), 1000), ('vfr-b', 'vfr.mp4', (1,), 1000),
            ('rotation', 'rot90.mp4', (1,), 1000), ('hevc', 'hevc.mp4', (0, 1, 2), 1000),
            ('low-resolution', 'long.mp4', (0, 2), 1000),
            ('long-middle', 'long-supported.mp4', (1,), 300000),
            ('long-end', 'long-supported.mp4', (1,), 590000)):
        if file not in facts:
            facts[file] = json.loads(call(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', directory / file]))
        streams = facts[file]['streams']
        v = next(s for s in streams if s['codec_type'] == 'video')
        audios = sum(s['codec_type'] == 'audio' for s in streams)
        rotation = next((int(side['rotation']) % 360 for side in v.get('side_data_list', []) if 'rotation' in side), 0)
        if name == 'long-end':
            assert Decimal(facts[file]['format']['duration']) >= 600
        for mode in modes:
            rows.append('\t'.join(map(str, (name + '-' + str(mode), file, mode, v['width'], v['height'], rotation, audios, target))))
    frames = json.loads(call(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_frames', '-of', 'json', directory / 'vfr.mp4']))['frames']
    pts = [Decimal(f['pts_time']) for f in frames]
    assert any(f['pict_type'] == 'B' for f in frames) and len({b-a for a, b in zip(pts, pts[1:])}) > 1
    (directory / 'matrix.tsv').write_text('\n'.join(rows) + '\n', encoding='utf-8')
    result = dict(recipe=recipe, cases=len(rows), facts=facts,
                  files={p.name: digest(p) for p in sorted(directory.iterdir()) if p.is_file() and p.name != 'manifest.json'})
    manifest.write_text(json.dumps(result, indent=2), encoding='utf-8')
    return result
