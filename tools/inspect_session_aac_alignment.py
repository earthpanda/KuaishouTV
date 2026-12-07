"""Measure sample alignment of PCM captured by the AAC preroll experiment.

Correlation is a diagnostic of timing on one synthetic sample; it is not a
perceptual quality assessment or a universal decoder guarantee.
"""
import argparse
import json
import math
from pathlib import Path
import struct


def samples(path):
    return [x[0] for x in struct.iter_unpack('<h', path.read_bytes())]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True, type=Path)
    parser.add_argument('--target', required=True, type=int)
    parser.add_argument('--prerolls', nargs='+', required=True, type=int)
    args = parser.parse_args()
    info = json.loads((args.run / 'result.json').read_text(encoding='utf-8'))
    channels = info['channels']
    baseline = samples(args.run / 'full.pcm')
    start = (args.target + 1) * 1024 * channels
    count = 4 * 1024 * channels
    reference = baseline[start:start + count]
    if len(reference) != count:
        raise ValueError('baseline window too short')
    energy = sum(x*x for x in reference)
    if not energy:
        raise ValueError('silent baseline cannot establish alignment')
    result = {}
    for preroll in args.prerolls:
        candidate = samples(args.run / f't{args.target}-pre{preroll}.pcm')
        center = (preroll + 1) * 1024 * channels
        best = None
        for lag in range(-64, 65):
            offset = center + lag * channels
            other = candidate[offset:offset + count]
            if offset < 0 or len(other) != count:
                continue
            other_energy = sum(x*x for x in other)
            if not other_energy:
                continue
            correlation = sum(x*y for x, y in zip(reference, other)) / math.sqrt(energy * other_energy)
            if best is None or correlation > best[1]:
                best = (lag, correlation)
        if best is None:
            raise ValueError('candidate window too short or silent')
        result[str(preroll)] = {'best_lag_samples': best[0], 'correlation': round(best[1], 6)}
    output = args.run / f'alignment-target-{args.target}.json'
    if output.exists():
        raise RuntimeError('refusing to overwrite prior alignment evidence')
    output.write_text(json.dumps({'scope': 'PCM correlation after first target frame; diagnostic only',
                                  'target': args.target, 'channels': channels, 'results': result}, indent=2),
                      encoding='utf-8')
    print(json.dumps(result))
    print('evidence=' + str(output))


if __name__ == '__main__':
    main()
