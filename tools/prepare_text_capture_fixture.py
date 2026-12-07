"""Create a dense timed-text MP4 and independent A/V packet index for capture profiling.

Outputs go to a new directory. The generated fixture is for diagnostics only.
"""
import argparse
import json
from pathlib import Path
import subprocess


def run(args):
    return subprocess.run([str(arg) for arg in args], check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE).stdout


def timestamp(ms):
    hours, ms = divmod(ms, 3_600_000)
    minutes, ms = divmod(ms, 60_000)
    seconds, ms = divmod(ms, 1_000)
    return f'{hours:02}:{minutes:02}:{seconds:02},{ms:03}'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--cues-per-track', type=int, default=30000)
    parser.add_argument('--interval-ms', type=int, default=20, help='duration of each cue')
    parser.add_argument('--spanning-second-track', action='store_true',
                        help='use a long second-track cue followed by 30000 dense cues')
    args = parser.parse_args()
    if not 1 <= args.cues_per_track <= 49000:
        parser.error('cues per track must be between 1 and 49000')
    if args.interval_ms < 1:
        parser.error('cue duration must be positive')
    if args.spanning_second_track and (args.cues_per_track != 30000 or args.interval_ms != 20):
        parser.error('--spanning-second-track requires the default 30000 cues and 20ms first track')
    args.out.mkdir(parents=True, exist_ok=False)
    subtitles = []
    for track in (1, 2):
        path = args.out / f'track-{track}.srt'
        with path.open('w', encoding='utf-8', newline='\n') as stream:
            if track == 2 and args.spanning_second_track:
                stream.write('1\n00:00:03,000 --> 00:00:05,000\nTrack 2 short\n\n')
                stream.write('2\n00:00:08,000 --> 00:08:20,000\nTrack 2 long\n\n')
                for i in range(args.cues_per_track):
                    start = 501000 + i * 3
                    stream.write(f'{i + 3}\n{timestamp(start)} --> {timestamp(start + 3)}\nTrack 2 next {i + 1}\n\n')
                subtitles.append(path)
                continue
            for i in range(args.cues_per_track):
                stream.write(f'{i + 1}\n{timestamp(i * args.interval_ms)} --> {timestamp((i + 1) * args.interval_ms)}\n')
                stream.write(f'Track {track} cue {i + 1}\n\n')
        subtitles.append(path)
    fixture = args.out / 'dense-text.mp4'
    run(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-nostdin', '-i', args.source,
         '-i', subtitles[0], '-i', subtitles[1], '-map', '0:v:0', '-map', '0:a:0',
         '-map', '1:s:0', '-map', '2:s:0', '-c:v', 'copy', '-c:a', 'copy',
         '-c:s', 'mov_text', '-movflags', '+faststart', fixture])
    raw = run(['ffprobe', '-v', 'error', '-show_entries',
               'stream=index,codec_type,time_base:packet=stream_index,pts,duration,pos,size,flags',
               '-show_streams', '-show_packets', '-of', 'json', fixture])
    info = json.loads(raw)
    streams = {item['index']: item for item in info['streams'] if item['codec_type'] in ('video', 'audio')}
    if sum(item['codec_type'] == 'video' for item in streams.values()) != 1 or \
       sum(item['codec_type'] == 'audio' for item in streams.values()) != 1:
        raise ValueError('fixture requires one video and one audio stream')
    with (args.out / 'samples.tsv').open('w', encoding='ascii', newline='\n') as target:
        for packet in info['packets']:
            stream = streams.get(packet['stream_index'])
            if stream is None:
                continue
            numerator, denominator = map(int, stream['time_base'].split('/'))
            pts, duration = int(packet['pts']), int(packet['duration'])
            start = pts * numerator * 1_000_000_000 // denominator
            end = (pts + duration) * numerator * 1_000_000_000 // denominator
            kind = 'V' if stream['codec_type'] == 'video' else 'A'
            target.write(f'{kind} {packet["pos"]} {packet["size"]} {start} {end} {int("K" in packet["flags"])}\n')
    print(f'fixture={fixture.resolve()} reference={(args.out / "samples.tsv").resolve()}')


if __name__ == '__main__':
    main()
