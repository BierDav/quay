"""Exercise the long run against an app that is only pretended, with hours that pass at once. Run like test_playback.py."""
import json
import sys
import time
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "app"))
import longrun
import playback


class FakeTv:
    """Quay on a TV: a clock, a film of two hours, the keys that the script presses, and what happens to it at a certain second."""

    def __init__(self, begin=900):
        self.now, self.at, self.begin = 0.0, 0.0, begin
        self.open = self.plays = False
        self.keys, self.presses, self.run, self.rss = [], 0, "run 1", 140.0
        self.shown, self.reachable, self.growth = True, True, 0.0
        self.cut_until = self.stalled = self.failures = self.opened = 0
        self.buffer, self.through, self.comes_back = 20, dict(filmRequests=9, appConnections=4), True
        self.events = {}

    def sleep(self, seconds):
        for _ in range(max(1, round(seconds * 10))):
            self.now += 0.1
            self.rss += self.growth / 600
            for second in [s for s in self.events if s <= self.now]:
                self.events.pop(second)()
            gone = self.now < self.cut_until
            self.buffer = max(0, self.buffer - 0.1) if gone else 20 if self.comes_back or not self.cut_until else self.buffer
            if self.open and self.plays and self.buffer > 0:
                self.at += 0.1
            elif self.open and self.plays:
                self.stalled += 100

    def ask(self, path, body=None, **query):
        if not self.reachable:
            raise ConnectionError("asleep")
        if path == "/key":
            self.keys.append(query["name"])
            getattr(self, query["name"].lower(), lambda: None)()
        elif path == "/network":
            self.cut_until = self.now + query["cut"]
        elif path == "/state":
            return json.dumps(self.state()).encode(), None
        return b"", None

    def enter(self):
        self.open = self.plays = True
        self.opened += 1
        self.at = self.begin

    def rewind(self):
        self.at = max(0, self.at - 60)

    def play(self):
        self.plays = True

    def pause(self):
        self.plays = False

    def stop(self):
        self.open = self.plays = False

    def state(self):
        player = dict(phase="Ready", durationMs=7_200_000, positionMs=int(self.at * 1000), playWhenReady=self.plays, buffering=self.buffer <= 0,
                      rect="Fill 0,0 1920x1080", error=None, tv={"visible": True, "stream": "1920x800"}) if self.open else None
        return dict(startedUtc=self.run, nowUtc=(datetime(2026, 1, 1) + timedelta(seconds=self.now)).isoformat(), message=None, lastError=None,
                    memoryMb=dict(rss=round(self.rss), highestRss=200, managedHost=3, freeOnTv=500), threads=60, processorSeconds=self.now * 0.3,
                    player=player, films=dict(opened=self.opened, count=int(self.stalled > 0), totalMs=self.stalled, failures=self.failures, lastFailure=None),
                    remotePresses=self.presses, shown=self.shown, display="On" if self.shown else "Off",
                    network=self.through and dict(self.through, cutMsLeft=max(0, (self.cut_until - self.now) * 1000)))


class LongRunTest(unittest.TestCase):
    def go(self, parts, minutes=40, **tv):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.tv = FakeTv()
        for name, value in tv.items():
            setattr(self.tv, name, value)
        options = SimpleNamespace(folder=Path(folder.name) / "new", title="Test", parts=parts, minutes=minutes, gone=60, tell=None, tv="tv", port=1, patience=60)
        run = self.run_ = longrun.LongRun(options)
        with patch.object(time, "sleep", self.tv.sleep), patch.object(time, "monotonic", lambda: self.tv.now), \
                patch.object(playback.Playback, "ask", lambda _, path, **query: self.tv.ask(path, **query)), \
                patch.object(longrun.LongRun, "shot", lambda *_, **__: None), patch.object(longrun.LongRun, "reconnect", lambda _: None):
            good = run.go()
        self.checks = {c["what"]: c for c in run.report["checks"]}
        return good

    def test_watches_and_goes_back(self):
        self.assertTrue(self.go(["watch"]))
        minutes = len(self.run_.report["minutes"])
        self.assertIn(minutes, (40, 41))
        self.assertAlmostEqual(self.run_.report["endMs"], 900_000, delta=2_000)
        self.assertEqual(self.tv.keys[-1], "Stop")
        lines = (self.run_.folder / "minutes.tsv").read_text().splitlines()
        self.assertEqual((len(lines), lines[0].split("\t")), (minutes + 1, longrun.COLUMNS))
        self.assertEqual({len(line.split("\t")) for line in lines}, {len(longrun.COLUMNS)})

    def test_never_plays_into_the_end(self):
        furthest = []
        sleep = FakeTv.sleep

        def watched(tv, seconds):
            sleep(tv, seconds)
            furthest.append(tv.at)
        with patch.object(FakeTv, "sleep", watched):
            self.assertTrue(self.go(["watch"], minutes=200))
        self.assertLess(max(furthest), 7_200 * 0.85)
        self.assertGreater(max(furthest), 7_200 * 0.8)
        self.assertAlmostEqual(self.run_.report["endMs"], 900_000, delta=2_000)

    def test_presses_nothing_once_somebody_has_the_remote(self):
        tv = {}

        def somebody():
            self.tv.presses += 1
            tv["keys"] = list(self.tv.keys)
        self.assertFalse(self.go(["watch"], events={600: somebody}))
        self.assertEqual(self.tv.keys, tv["keys"])
        self.assertTrue(self.tv.open)
        self.assertIn("900000 ms", self.checks["restored the position"]["detail"])

    def test_tells_stalls_and_growing_memory(self):
        def stall():
            self.tv.buffer, self.tv.cut_until = 0, self.tv.now + 60
        self.assertFalse(self.go(["watch"], events={600: stall}, growth=2.0))
        self.assertFalse(self.checks["without standing still for long"]["ok"])
        self.assertFalse(self.checks["the memory does not grow"]["ok"])
        self.assertAlmostEqual(self.run_.report["endMs"], 900_000, delta=2_000)

    def test_a_film_that_somebody_paused_elsewhere_ends_the_run(self):
        self.assertFalse(self.go(["watch"], events={600: lambda: self.tv.pause()}))
        self.assertIn("paused", self.checks["went to its end"]["detail"])

    def test_network_gone_and_back(self):
        self.assertTrue(self.go(["network"]))
        detail = self.checks["without a network for 60 s, nothing arrives"]["detail"]
        self.assertRegex(detail, r"stood still after 2\d s and played again [012] s after")
        self.assertIn("without a network for 60 s, every connection fails", self.checks)

    def test_a_film_that_does_not_come_back(self):
        self.assertFalse(self.go(["network"], comes_back=False))
        self.assertFalse(self.checks["without a network for 60 s, nothing arrives"]["ok"])

    def test_says_when_the_test_port_has_not_all_connections(self):
        for through in (None, dict(filmRequests=0, appConnections=3)):
            self.assertFalse(self.go(["network"], through=through))
            self.assertIsNone(self.checks["without a network, nothing arrives"]["ok"])
            self.assertAlmostEqual(self.run_.report["endMs"], 900_000, delta=2_000)

    def standby(self, **tv):
        def off():
            self.tv.shown = self.tv.plays = False
            self.tv.presses += 1

        def on():
            self.tv.shown, self.tv.reachable = True, True
        events = {60: off, 63: lambda: setattr(self.tv, "reachable", False), 150: on}
        events.update(tv.pop("events", {}))
        return self.go(["standby"], events=events, **tv)

    def test_standby(self):
        self.assertTrue(self.standby())
        self.assertTrue(self.checks["it plays on after standby"]["ok"])
        self.assertAlmostEqual(self.run_.report["endMs"], 900_000, delta=2_000)

    def test_an_app_that_ends_in_standby(self):
        def died():
            self.tv.run, self.tv.open = "run 2", False
        self.assertFalse(self.standby(events={100: died}))
        self.assertFalse(self.checks["the app is still there after standby"]["ok"])


if __name__ == "__main__":
    unittest.main()
