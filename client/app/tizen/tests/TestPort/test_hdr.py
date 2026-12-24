"""Exercise the HDR test against an app that is only pretended. Run like test_playback.py."""
import json
import sys
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "app"))
import hdr


class HdrTest(unittest.TestCase):
    def go(self, fails=None):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        now, self.asks, app = [0.0], [], dict(instead=None, playing=None, since=0)

        def ask(_, path, body=None, **query):
            self.asks.append((path, query))
            if path == "/clip":
                app["instead"] = query.get("name")
            elif path == "/key" and query["name"] == "Enter":
                app.update(playing=app["instead"], since=now[0])
            elif path == "/key" and query["name"] == "Stop":
                app["playing"] = None
            elif path == "/shot":
                return b"png", json.dumps(dict(clearInRect=1.0))
            player = None
            if app["playing"]:
                at = int(max(0, now[0] - app["since"] - 3) * 1000)
                player = dict(phase="Failed" if fails == app["playing"] else "Ready", playWhenReady=True, buffering=at == 0, positionMs=at, error="no", tv=dict(positionMs=at))
            return json.dumps(dict(player=player)).encode(), None

        def sleep(seconds):
            now[0] += seconds
        run = hdr.Hdr(SimpleNamespace(folder=Path(folder.name) / "new", again=["Right", "Enter"]))
        with patch.object(hdr.Hdr, "ask", ask), patch.object(time, "sleep", sleep), patch.object(time, "monotonic", lambda: now[0]):
            good = run.go()
        self.report, self.seconds = run.report, now[0]
        self.assertEqual(self.asks[-1], ("/clip", {"stop": 1}))
        return good

    def test_each_clip_plays_in_place_of_the_film(self):
        self.assertTrue(self.go())
        self.assertLess(self.seconds, 120)
        self.assertEqual([q["name"] for p, q in self.asks if p == "/clip" and "name" in q], list(hdr.CLIPS))
        self.assertEqual([q["name"] for p, q in self.asks if p == "/key"], ["Enter", "Stop", "Right", "Enter", "Stop", "Right", "Enter", "Stop"])

    def test_one_that_fails_does_not_stop_the_others(self):
        self.assertFalse(self.go(fails=hdr.CLIPS[0]))
        self.assertEqual([r["error"] for r in self.report.values()], ["no video: no", None, None])


if __name__ == "__main__":
    unittest.main()
