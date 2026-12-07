"""Generate nonprivate local subtitle fixtures; no downloads. Requires user's ffmpeg/ffprobe."""
from pathlib import Path
import subprocess
from decimal import Decimal


def generate(output: Path):
    output.mkdir(parents=True, exist_ok=True)
    times = [('00:00:00,500', '00:00:01,500'), ('00:00:02,000', '00:00:03,500'),
             ('00:00:04,000', '00:00:05,500'), ('00:00:06,000', '00:00:07,500')]
    texts = {'zh': ['白色十字 🧩\n第二行', '观察相邻中心色', '字幕跟随视频时间', '结束字幕'],
             'en': ['White cross\nSecond line', 'Match the side centres', 'Subtitles follow media time', 'End cue']}
    for language, cues in texts.items():
        (output / f'{language}.srt').write_text('\n\n'.join(
            f'{i+1}\n{start} --> {end}\n{text}' for i, ((start, end), text) in enumerate(zip(times, cues))) + '\n',
            encoding='utf-8')
    def ffmpeg(*args):
        subprocess.run(['ffmpeg', '-v', 'error', '-y', *map(str, args)], check=True, timeout=60)
    base = output / 'subtitles-none.mp4'
    # Encode an independent subtitle-time oracle into the rendered video itself.
    # Flat greys survive both normal and grayscale GPU rendering; the test reads
    # this small marker only from its test-only ImageReader, never production.
    marker = ['drawbox=x=0:y=0:w=iw:h=90:color=0x202020:t=fill']
    for start, end, level in [(0.5, 1.5, '505050'), (2, 3.5, '808080'),
                              (4, 5.5, 'b0b0b0'), (6, 7.5, 'e0e0e0')]:
        marker.append(f"drawbox=x=0:y=0:w=iw:h=90:color=0x{level}:t=fill:enable='gte(t,{start})*lt(t,{end})'")
    ffmpeg('-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=30', '-f', 'lavfi', '-i',
           'sine=frequency=440:sample_rate=48000', '-t', '8', '-vf', ','.join(marker), '-c:v', 'libx264', '-preset', 'ultrafast',
           '-pix_fmt', 'yuv420p', '-g', '30', '-c:a', 'aac', '-movflags', '+faststart', base)
    for container, codec in [('mp4', 'mov_text'), ('mkv', 'srt')]:
        ffmpeg('-i', base, '-i', output/'zh.srt', '-i', output/'en.srt', '-map', '0:v', '-map', '0:a',
               '-map', '1:s', '-map', '2:s', '-c', 'copy', '-c:s', codec, '-metadata:s:s:0', 'language=zho',
               '-metadata:s:s:0', 'title=中文字幕', '-metadata:s:s:0', 'handler_name=中文字幕',
               '-metadata:s:s:1', 'language=eng', '-metadata:s:s:1', 'title=English',
               '-metadata:s:s:1', 'handler_name=English', output/f'subtitles.{container}')
    # The MKV muxer offsets audio priming/video/subtitles together. Export the
    # measured origin for external-SRT tests, rather than pairing pre-mux times
    # with shifted pixels or relaxing the independent timing oracle.
    origin = subprocess.check_output(['ffprobe', '-v', 'error', '-select_streams', 'v:0',
        '-show_entries', 'stream=start_time', '-of', 'csv=p=0', str(output/'subtitles.mkv')], timeout=15).decode().strip()
    offset_ms = Decimal(origin) * 1000
    assert offset_ms == offset_ms.to_integral_value(), 'MKV fixture origin must be exact milliseconds'
    (output/'subtitles.mkv.offset-ms').write_text(str(int(offset_ms)), encoding='ascii')
    # More cues than the SDK's bounded text cache: reading ahead must never evict
    # captions that the viewer has not reached. This also checks short cue timing.
    def timestamp(ms):
        return f'00:00:{ms // 1000:02},{ms % 1000:03}'
    dense = output / 'dense.srt'
    dense.write_text('\n\n'.join(
        f'{i+1}\n{timestamp(100+i*180)} --> {timestamp(240+i*180)}\nDense {i+1:02}'
        for i in range(40)) + '\n', encoding='utf-8')
    ffmpeg('-i', base, '-i', dense, '-map', '0:v', '-map', '0:a', '-map', '1:s',
           '-c', 'copy', '-c:s', 'srt', output/'subtitles-dense.mkv')
    print(f'Subtitle fixtures generated: {output.resolve()} (MP4 tx3g / MKV UTF-8 / no subtitle / 40 dense cues)')


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=Path(__file__).resolve().parents[1]/'build/native-rate-test')
    generate(parser.parse_args().output)
