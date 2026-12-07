"""Create an MP4 with two short subtitle tracks for the JNI playback check."""
import argparse
import json
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path, help='video with audio, at least 221 seconds long')
    parser.add_argument('--out', required=True, type=Path, help='new output directory')
    args = parser.parse_args()
    info = json.loads(subprocess.check_output([
        'ffprobe', '-v', 'error', '-show_entries', 'format=duration:stream=codec_type',
        '-of', 'json', str(args.source),
    ], timeout=30))
    kinds = {stream['codec_type'] for stream in info['streams']}
    if not {'video', 'audio'} <= kinds or float(info['format']['duration']) < 221:
        parser.error('source requires video, audio, and at least 221 seconds of media')
    args.out.mkdir(parents=True, exist_ok=False)
    tracks = []
    for label in ('First', 'Second'):
        path = args.out / (label.lower() + '.srt')
        path.write_text(
            f'1\n00:00:03,000 --> 00:00:05,000\n{label} early\n\n'
            f'2\n00:00:08,000 --> 00:00:15,000\n{label} current\n\n'
            f'3\n00:00:15,000 --> 00:00:20,000\n{label} next\n\n'
            f'4\n00:00:30,000 --> 00:00:40,000\n{label} end\n', encoding='utf-8')
        tracks.append(path)
    output = args.out / 'short-subtitles.mp4'
    subprocess.run(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-nostdin',
        '-i', str(args.source), '-i', str(tracks[0]), '-i', str(tracks[1]),
        '-map', '0:v:0', '-map', '0:a:0', '-map', '1:s:0', '-map', '2:s:0',
        '-c:v', 'copy', '-c:a', 'copy', '-c:s', 'mov_text', '-movflags', '+faststart', str(output)],
        check=True, timeout=90)
    print('fixture=' + str(output.resolve()))


if __name__ == '__main__':
    main()
