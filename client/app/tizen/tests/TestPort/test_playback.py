"""Exercise the playback check without a TV. Run from client/app/tizen with
python3 -m unittest discover -b -s tests/TestPort
"""
import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "app"))
import playback


def film(at=65_000, playing=True):
    return dict(phase="Ready", durationMs=3_600_000, positionMs=at, playWhenReady=playing,
                buffering=False, rect="Fill", tv={"visible": True})


class PlaybackTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.test = playback.Playback(SimpleNamespace(folder=Path(folder.name), title="Test"))
        self.test.ask = Mock(return_value=(b"", None))
        self.test.key = Mock()
        self.test.shot = Mock()
        sleep = patch.object(playback.time, "sleep")
        sleep.start()
        self.addCleanup(sleep.stop)

    def test_existing_film_is_left_alone(self):
        for before in (film(), film(0), film(playing=False), dict(film(), durationMs=120_000)):
            with self.subTest(before=before):
                self.test.player = Mock(return_value=before)
                self.test.wait = Mock(side_effect=playback.Stopped("unexpected key"))
                self.assertFalse(self.test.go())
                with self.assertRaises(playback.Stopped):
                    self.test.open()
                self.test.key.assert_not_called()

    def test_interrupt_stops_our_film(self):
        self.test.player = Mock(side_effect=[{}, film(), film()])
        self.test.wait = Mock(side_effect=[film(), KeyboardInterrupt(), film(), {}])
        self.assertFalse(self.test.go())
        self.assertEqual([c.args[0] for c in self.test.key.call_args_list], ["Enter", "Stop"])
        self.assertEqual(self.test.report["endMs"], 65_000)

    def test_resume_waits_for_the_seek_before_recording_the_position(self):
        opened = film(0, playing=False)
        seeking = dict(film(1_800_000, playing=True), buffering=True, tv={"positionMs": 0})
        self.test.player = Mock(side_effect=[{}, opened, seeking, film(1_800_000), KeyboardInterrupt(), {}])
        self.assertFalse(self.test.go())
        self.assertEqual(self.test.report["startMs"], 1_800_000)
        self.assertIn("1800000 ms", (self.test.folder / "began-at.txt").read_text())

    def test_cannot_pass_without_pictures(self):
        def missing_frames():
            self.test.report["endMs"] = 65_000
            self.test.check("video frames", None)
        self.test.play = missing_frames
        self.assertFalse(self.test.go())

    def test_without_raw_video_the_pictures_are_unknown_and_the_rest_counts(self):
        full, small = film(), dict(film(), rect="Rect 1216,656 640x360")
        full["tv"], small["tv"] = ({"visible": True, "rawVideo": False} for _ in range(2))
        picture = dict(window="1920x1080", clearInRect=1, keyboardOnTop=False, messageOnTop=None, video="missing: not supported")
        self.assertIsNone(playback.no_pictures(film()))
        for name, clear, visible, docked in (("good", 1, True, True), ("covered", 0.5, True, False), ("hidden", 1, False, False)):
            with self.subTest(name):
                self.test.report["checks"] = []
                self.test.unseen = playback.no_pictures(full)
                small["tv"]["visible"] = visible
                self.test.shot.side_effect = [picture, dict(picture, clearInRect=clear), picture]
                self.test.player = Mock(return_value=full)
                self.test.wait = Mock(side_effect=[small, full])
                self.test.dock()
                self.assertEqual([c["ok"] for c in self.test.report["checks"]], [docked, None, True])
                self.assertEqual(self.test.report["checks"][1]["detail"], "the TV does not support raw video")

    def test_missing_frames_fail_where_the_tv_supports_them(self):
        self.assertFalse(self.test.in_picture({"video": "missing: timed out"})[0])

    def test_missing_player_during_cleanup(self):
        self.test.player = Mock(side_effect=[{}, {}])
        self.test.wait = Mock(side_effect=[film(), playback.Stopped("playback stopped")])
        self.assertFalse(self.test.go())
        self.assertIsNone(self.test.report["checks"][-1]["ok"])

    def test_stop_between_automatic_retries(self):
        # On the TV a failed open closes the native player until the next retry.
        opening = dict(film(0, playing=False), phase="Opening", durationMs=0)
        for last in (None, dict(opening, phase="Failed", error="Track count unavailable")):
            with self.subTest(last=last):
                states = [None, opening, None, last]
                self.test.ask.side_effect = [(json.dumps(dict(startedUtc="run", nowUtc="now", player=p,
                                                               message=None)).encode(), None) for p in states] + [(b"", None)]
                self.test.key.reset_mock()
                with patch.object(playback.time, "monotonic", side_effect=[0, 0, 0, 41]):
                    self.assertFalse(self.test.go())
                self.assertEqual([c.args[0] for c in self.test.key.call_args_list], ["Enter", "Stop"])
                self.assertNotIn("endMs", self.test.report)

    def test_disconnect_leaves_a_record_for_manual_recovery(self):
        self.test.player = Mock(side_effect=[{}, ConnectionError()])
        self.test.wait = Mock(side_effect=[film(), ConnectionError()])
        self.assertFalse(self.test.go())
        self.assertIn("65000 ms", (self.test.folder / "began-at.txt").read_text())
        self.assertIsNone(self.test.report["checks"][-1]["ok"])
        self.test.key.assert_called_once_with("Enter")

    def test_solid_colour_has_no_contrast(self):
        with patch.object(playback, "pixels", return_value=((16, 16), bytes([255, 0, 0]) * 4)):
            self.assertEqual(playback.spread(b""), 0)

    def test_frozen_position_is_a_failed_check(self):
        state = dict(startedUtc="run", message=None, player=film())
        self.test.ask.side_effect = [(json.dumps(dict(state, nowUtc=utc)).encode(), None)
                                     for utc in ("2026-01-01T12:00:00Z", "2026-01-01T12:00:05Z")]
        with patch.object(playback.time, "monotonic", side_effect=[0, 0, 5]):
            self.test.frames()
        self.assertFalse(self.test.report["checks"][0]["ok"])
