"""Replace one source-built object in a derived archive; official inputs stay intact.

The historical default is GstBaseSink; --member selects another pinned object
such as a decoder, selector, demuxer or HTTP source. Each replacement is one object.
"""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ar', required=True)
    parser.add_argument('--original', type=Path, required=True)
    parser.add_argument('--replacement', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--member', default='gstbasesink.c.o')
    parser.add_argument('--original-sha256', help='Reject an unexpected upstream archive before replacement.')
    args = parser.parse_args()
    if args.output.resolve() in (args.original.resolve(), args.replacement.resolve()):
        raise ValueError('Output must be a separate derived archive, never an input.')
    if args.original_sha256 and hashlib.sha256(args.original.read_bytes()).hexdigest() != args.original_sha256.lower():
        raise RuntimeError('Unexpected upstream archive hash; review the source and replacement before building.')
    member = args.member
    if Path(member).name != member or not member.endswith('.o'):
        raise ValueError('Expected a single archive object name.')
    original_members = subprocess.check_output([args.ar, 't', args.original], text=True).splitlines()
    replacement_members = subprocess.check_output([args.ar, 't', args.replacement], text=True).splitlines()
    if original_members.count(member) != 1 or len(replacement_members) != 1:
        raise RuntimeError('Unexpected archive layout for ' + member + '; review the upstream/toolchain change.')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='gstbase-', dir=args.output.parent) as temporary:
        replacement = Path(temporary) / member
        replacement.write_bytes(subprocess.check_output([args.ar, 'p', args.replacement, replacement_members[0]]))
        derived = Path(temporary) / args.output.name
        shutil.copyfile(args.original, derived)
        subprocess.run([args.ar, 'r', derived, replacement], check=True)
        subprocess.run([args.ar, 's', derived], check=True)
        if sorted(subprocess.check_output([args.ar, 't', derived], text=True).splitlines()) != sorted(original_members):
            raise RuntimeError('Derived archive member list changed unexpectedly.')
        derived.replace(args.output)


if __name__ == '__main__':
    main()
