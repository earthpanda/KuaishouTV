"""Validate the vendored source layout without downloading or replacing files."""
from __future__ import annotations

import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
SOURCE_FILES = {
    'gstreamer': ('meson.build', 'LICENSE', 'subprojects/gstreamer/gst/gstpipeline.c'),
    'cerbero': ('cerbero-uninstalled', 'LICENSE.LGPL', 'cerbero/enums.py'),
}


def verify_sources(root: Path = ROOT) -> dict:
    lock = json.loads((root / 'upstream.lock.json').read_text(encoding='utf-8'))
    if lock.get('source_layout') != 'vendored':
        raise RuntimeError('This SDK expects vendored sources in the playback-sdk repository.')
    for name, required in SOURCE_FILES.items():
        source = root / 'third_party' / name
        if (source / '.git').exists():
            raise RuntimeError(f'{name}: nested Git metadata is not part of the vendored layout.')
        for relative in required:
            if not (source / relative).is_file():
                raise RuntimeError(f'{name}: missing {relative}; restore it from this SDK repository, not an upstream clone.')
        spec = lock['sources'][name]
        for field, length in (('commit', 40), ('tree', 40), ('tag_object', 40)):
            if not re.fullmatch(f'[0-9a-f]{{{length}}}', spec[field]):
                raise RuntimeError(f'{name}: invalid recorded upstream {field}')
    version = re.escape(lock['gstreamer_version'])
    meson = (root / 'third_party/gstreamer/meson.build').read_text(encoding='utf-8')
    enums = (root / 'third_party/cerbero/cerbero/enums.py').read_text(encoding='utf-8')
    if not re.search(r"version\s*:\s*'" + version + "'", meson):
        raise RuntimeError('GStreamer version differs from upstream.lock.json; review the source upgrade.')
    if not re.search(r"CERBERO_VERSION\s*=\s*'" + version + "'", enums):
        raise RuntimeError('Cerbero version differs from upstream.lock.json; review the source upgrade.')
    return lock
