"""Create a test MP4 with a leading 64 KiB free atom and corrected chunk offsets."""

import argparse
from pathlib import Path
import struct


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()

    padding = 64 * 1024
    data = bytearray(args.source.read_bytes())
    containers = {b'moov', b'trak', b'mdia', b'minf', b'stbl'}
    tables = 0

    def scan(begin, end):
        nonlocal tables
        position = begin
        while position + 8 <= end:
            size, kind = struct.unpack_from('>I4s', data, position)
            if size < 8 or position + size > end:
                raise ValueError('fixture requires ordinary, bounded MP4 boxes')
            if kind in containers:
                scan(position + 8, position + size)
            elif kind in (b'stco', b'co64'):
                if size < 16:
                    raise ValueError('truncated chunk table')
                count = struct.unpack_from('>I', data, position + 12)[0]
                width, code = (4, '>I') if kind == b'stco' else (8, '>Q')
                if 16 + count * width > size:
                    raise ValueError('invalid chunk table length')
                for index in range(count):
                    offset = position + 16 + index * width
                    value = struct.unpack_from(code, data, offset)[0]
                    struct.pack_into(code, data, offset, value + padding)
                tables += 1
            position += size
        if position != end:
            raise ValueError('trailing bytes in MP4 box')

    scan(0, len(data))
    if not tables:
        raise ValueError('fixture requires MP4 chunk offsets')
    # Exclusive creation avoids silently replacing an existing test artifact.
    with args.output.open('xb') as output:
        output.write(struct.pack('>I4s', padding, b'free'))
        output.write(bytes(padding - 8))
        output.write(data)
    print(f'created {args.output}; updated {tables} chunk tables')


if __name__ == '__main__':
    main()
