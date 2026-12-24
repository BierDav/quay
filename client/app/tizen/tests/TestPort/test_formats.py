"""Exercise the clips' check against an app that is only pretended. Run like test_playback.py."""
import json
import sys
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "app"))
import formats


class FormatsTest(unittest.TestCase):
    def go(self, only, fails=None, asked="fallback x2, main x9, fallback x8, main x9", remote_at=None):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        now, asks = [0.0], []
        clip = {}

        def ask(_, path, body=None, **query):
            asks.append((path, query))
            if path == "/clip":
                clip.clear()
                if "name" in query:
                    clip.update(name=query["name"], since=now[0])
            if path != "/state":
                return b""
            player = None
            if clip:
                at = max(0, now[0] - clip["since"] - 3)
                failed = fails == clip["name"]
                player = dict(phase="Failed" if failed else "Ready", playWhenReady=True, buffering=at == 0, positionMs=int(at * 1000), errorKind="Codec", error="no",
                              variants=["x"], tv=dict(positionMs=int(at * 1000), codec="hevc", stream="1920x1080", audio="eac3, 6 channels, 48000 Hz"))
            return json.dumps(dict(startedUtc="1", remotePresses=int(remote_at is not None and now[0] > remote_at), player=player, films=dict(count=0), clipAsked=asked)).encode()

        def sleep(seconds):
            now[0] += seconds
        run = formats.Formats(SimpleNamespace(folder=Path(folder.name) / "new", only=only))
        with patch.object(formats.Formats, "ask", ask), patch.object(time, "sleep", sleep), patch.object(time, "monotonic", lambda: now[0]):
            good = run.go()
        self.assertEqual(asks[-1], ("/clip", {"stop": 1}))
        self.report, self.seconds = run.report, now[0]
        return good

    def test_all_play(self):
        self.assertTrue(self.go(list(formats.CLIPS)))
        self.assertLess(self.seconds, 240)
        self.assertEqual(self.report["eac3"]["player"], ["hevc 1920x1080, sound: eac3, 6 channels, 48000 Hz"])

    def test_one_that_fails_does_not_stop_the_others(self):
        self.assertFalse(self.go(["eac3", "ac3"], fails="eac3"))
        self.assertEqual([r["ok"] for r in self.report.values()], [False, True])
        self.assertEqual(self.report["eac3"]["error"], "Codec: no")

    def test_mixed_counts_only_when_the_player_changed(self):
        self.assertFalse(self.go(["mixed"], asked="main x30"))
        self.assertIsNone(self.report["mixed"]["ok"])

    def test_leaves_the_tv_to_somebody_with_the_remote(self):
        self.assertFalse(self.go(["eac3", "ac3"], remote_at=10))
        self.assertLess(self.seconds, 12)


if __name__ == "__main__":
    unittest.main()
