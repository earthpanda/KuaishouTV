"""Negative controls for the isolated low-water evidence verifier."""
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import json

from run_kotlin_network_subtitle_test import tight_audio_gap, verify_offline_low_water


def trace(body):
    return (b'event=test_cached_sync_offline_start\n'
            b'event=test_cached_sync_seek round=1\n' + body +
            b'event=test_cached_sync_offline_end\n')


class OfflineEvidenceTest(unittest.TestCase):
    def test_debug_requires_the_same_segment(self):
        body = (b'event=first_buffer generation=1 stream=audio segment=42\n'
                b'event=cache_audio_evidence sequence=41 observed=1\n'
                b'event=sample state=PLAYING rate=1 buffering_pct=0 audio_segment=42\n')
        with self.assertRaises(AssertionError):
            verify_offline_low_water(trace(body), 1, True)
        self.assertEqual(verify_offline_low_water(trace(body.replace(b'sequence=41', b'sequence=42')), 1, True), [['42']])

    def test_debug_requires_playing_below_full_watermark(self):
        body = (b'event=first_buffer generation=1 stream=audio segment=42\n'
                b'event=cache_audio_evidence sequence=42 observed=1\n'
                b'event=sample state=PLAYING rate=1 buffering_pct=100 audio_segment=42\n')
        with self.assertRaises(AssertionError):
            verify_offline_low_water(trace(body), 1, True)

    def test_release_observation_requires_target_frame_and_low_water(self):
        valid = b'event=test_cached_low_water percent=0 frame_ns=222500000000\n'
        self.assertEqual(verify_offline_low_water(trace(valid), 1, False), [[222500000000]])
        for invalid in (valid.replace(b'percent=0', b'percent=100'),
                        valid.replace(b'222500000000', b'10000000000')):
            with self.assertRaises(AssertionError):
                verify_offline_low_water(trace(invalid), 1, False)

    def test_evidence_outside_offline_window_does_not_count(self):
        body = b'event=test_cached_low_water percent=0 frame_ns=222500000000\n'
        with self.assertRaises(AssertionError):
            verify_offline_low_water(body + trace(b''), 1, False)

    def test_tight_gap_preserves_the_immediately_preceding_packet(self):
        packets = [
            {'pts_time': '221.952', 'duration_time': '.021333', 'pos': '1000', 'size': '20'},
            {'pts_time': '221.973333', 'duration_time': '.021334', 'pos': '1040', 'size': '30'},
            {'pts_time': '221.994667', 'duration_time': '.021333', 'pos': '1070', 'size': '30'},
        ]
        response = SimpleNamespace(stdout=json.dumps({'packets': packets}).encode())
        with patch('run_kotlin_network_subtitle_test.subprocess.run', return_value=response):
            self.assertEqual(tight_audio_gap('fixture.mp4'), (1000, 40, 30))

    def test_tight_gap_rejects_a_block_boundary(self):
        packets = [
            {'pts_time': '221.952', 'duration_time': '.021333', 'pos': '262140', 'size': '4'},
            {'pts_time': '221.973333', 'duration_time': '.021334', 'pos': '262150', 'size': '30'},
            {'pts_time': '221.994667', 'duration_time': '.021333', 'pos': '262180', 'size': '30'},
        ]
        response = SimpleNamespace(stdout=json.dumps({'packets': packets}).encode())
        with patch('run_kotlin_network_subtitle_test.subprocess.run', return_value=response):
            with self.assertRaises(ValueError):
                tight_audio_gap('fixture.mp4')


if __name__ == '__main__':
    unittest.main()
