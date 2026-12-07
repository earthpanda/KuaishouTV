"""Build controlled seek-comparison fixtures from the existing flash/pulse MP4.

The red patch marks 222.0–222.2 s and the green patch marks the B region.
Audio is silent before 200 s so a pulse after the seek cannot be old audio.
The two outputs have the same video and gated noise input; the AAC encoder's
PNS option is enabled or disabled. Enabling it does not prove a packet uses PNS.
The files are test artifacts, not redistributed media.
"""
import argparse
from fractions import Fraction
import json
from pathlib import Path
import subprocess


def run(args):
    subprocess.run([str(arg) for arg in args], check=True, timeout=180)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True, help='600-second flash/pulse source')
    parser.add_argument('--output', type=Path, required=True, help='new fixture directory')
    parser.add_argument('--copy-video', action='store_true', help='retain original video and subtitles, only silence early audio')
    args = parser.parse_args()
    if not args.input.is_file() or args.output.exists():
        parser.error('input must exist and output must be a new directory')
    args.output.mkdir(parents=True)
    if args.copy_video:
        target = args.output / 'long-supported.mp4'
        run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-i', args.input,
             '-map', '0:v:0', '-map', '0:a:0', '-map', '0:s?', '-c:v', 'copy', '-c:s', 'copy',
             '-af', "volume='if(gte(t,200),1,0)':eval=frame", '-c:a', 'aac', '-profile:a', 'aac_low',
             '-ar', '48000', '-ac', '2', '-b:a', '80k', '-aac_pns', '0', '-movflags', '+faststart', target])
        print('created', target, flush=True)
        return
    marked = args.output / 'marked.mp4'
    probe = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_entries',
                            'stream=r_frame_rate', '-of', 'json', str(args.input)],
                           capture_output=True, check=True, timeout=30)
    fps = Fraction(json.loads(probe.stdout)['streams'][0]['r_frame_rate'])
    if fps not in (10, 30):
        raise ValueError('fixture requires an exact 10 or 30 fps input')
    boxes = ("drawbox=x=20:y=20:w=40:h=40:color=lime:t=fill:enable='gte(t,200)',"
             "drawbox=x=20:y=20:w=40:h=40:color=red:t=fill:enable='gte(t,222)*lt(t,222.2)'")
    run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-i', args.input, '-t', '235',
         '-map', '0:v:0', '-map', '0:a:0', '-map', '0:s?',
         '-vf', boxes, '-c:v', 'libx264', '-preset', 'ultrafast', '-b:v', '480k',
         '-maxrate', '480k', '-bufsize', '960k', '-g', str(int(fps) * 2), '-bf', '0', '-c:a', 'copy', '-c:s', 'copy',
         '-movflags', '+faststart', marked])
    for pns in (0, 1):
        directory = args.output / ('pns-' + str(pns))
        directory.mkdir()
        noise = 'anoisesrc=color=white:sample_rate=48000:amplitude=0.15:seed=42'
        mix = ("[0:a]volume='if(gte(t,200),1,0)':eval=frame[base];"
               "[1:a]volume='if(gte(t,200)*lt(mod(t,1),0.12),1,0)':eval=frame[n];"
               "[base][n]amix=inputs=2:normalize=0[a]")
        run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-i', marked, '-f', 'lavfi', '-i', noise,
             '-filter_complex', mix, '-map', '0:v:0', '-map', '[a]', '-map', '0:s?', '-t', '235', '-c:v', 'copy', '-c:s', 'copy',
             '-c:a', 'aac', '-profile:a', 'aac_low', '-ar', '48000', '-ac', '1', '-b:a', '128k',
             '-aac_pns', str(pns), '-movflags', '+faststart', directory / 'long-supported.mp4'])
        print('created', directory / 'long-supported.mp4', flush=True)


if __name__ == '__main__':
    main()
