"""Compare the same isolated AAC slices using FFmpeg's software decoder.

An RMS difference is a numerical observation, not an audibility judgment or
proof that a particular decoder's output is wrong.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess

from run_session_aac_preroll_probe import compare


def decode(path, channels):
    proc = subprocess.run(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-i', str(path),
                           '-f', 's16le', '-acodec', 'pcm_s16le', '-ar', '48000',
                           '-ac', str(channels), 'pipe:1'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
    if proc.returncode:
        raise RuntimeError(proc.stderr.decode('utf-8', errors='replace')[-3000:])
    return proc.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True, help='existing AAC experiment directory')
    args = parser.parse_args()
    output = args.run / 'ffmpeg-comparison.json'
    if output.exists():
        raise RuntimeError('refusing to overwrite earlier comparison')
    source = json.loads((args.run / 'result.json').read_text(encoding='utf-8'))
    channels = source['channels']
    baseline = decode(args.run / 'full.aac', channels)
    results = {}
    for sample in sorted(args.run.glob('t*-pre*.aac')):
        match = re.fullmatch(r't(\d+)-pre(\d+)\.aac', sample.name)
        if not match:
            continue
        target, preroll = map(int, match.groups())
        results.setdefault(str(target), {})[str(preroll)] = compare(
            baseline, decode(sample, channels), target, preroll, 5, channels)
    if not results:
        raise RuntimeError('no AAC slices found')
    version = subprocess.check_output(['ffmpeg', '-version'], text=True, encoding='utf-8').splitlines()[0]
    output.write_text(json.dumps({'scope': 'software decoder comparison of the same synthetic ADTS slices',
                                  'ffmpeg_version': version, 'channels': channels, 'metrics': results},
                                 indent=2), encoding='utf-8')
    print('comparison=' + str(output))


if __name__ == '__main__':
    main()
