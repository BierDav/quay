#!/usr/bin/env python3
"""Why does the TV show no HDR picture? Plays three clips with a large number (clips/make.py "try") in Quay's own player, 15 s each. Then one
question to the person in front of the TV: which numbers were there, and what was there instead of the others? About a minute and a half.

  hdr.py <new folder> [--again Right,Enter]

Before: a film's page is open with the focus on its watch button. When the player closes, the focus may be elsewhere: --again has the keys that
open the film once more. Try it once with nobody there and look at the pictures. Quay saves the clip's position for that film, so take one that is at its
start, and put it back afterwards. hdr.json has what the TV's player said, and for each clip how much of Quay's window was see-through.

  1 2 3   HDR works in Quay; the formats' clips hid it by the way they are shown
  . 2 .   HDR itself
  . 2 3   the playlist has to say that it is HDR
  . . .   not HDR: 10 bits, or sound and picture in one file
"""
import argparse
import json
import os
import sys
import time
from pathlib import Path

import tv
from playback import playing, position

CLIPS = ("try-1-hdr", "try-2-sdr", "try-3-hdr-listed")
SECONDS = 15


class Hdr:
    def __init__(self, options):
        self.options, self.report = options, {}

    def ask(self, path, **query):
        with tv.request(self.options, path, timeout=20, **query) as answer:
            return answer.read(), answer.headers.get("Quay-Info")

    def player(self):
        return json.loads(self.ask("/state")[0])["player"] or {}

    def key(self, name):
        self.ask("/key", body=b"", name=name)

    def wait(self, what, met, seconds=25):
        end = time.monotonic() + seconds
        while not met(player := self.player()):
            if player.get("phase") == "Failed" or time.monotonic() > end:
                return f"no {what}: {player.get('error') or player.get('phase')}"
            time.sleep(0.5)
        return None

    def clip(self, name, keys):
        self.ask("/clip", body=b"", name=name, instead=1)
        for key in keys:
            self.key(key)
            time.sleep(1)
        error = self.wait("video", lambda p: playing(p) and position(p) > 1000)
        entry = self.report[name] = dict(at=time.strftime("%H:%M:%S"), error=error)
        print(f"{entry['at']} {name}: {error or 'plays'}", flush=True)
        if not error:
            time.sleep(SECONDS / 2)
            # The controls are away by now. Without the video: the TV gives none.
            png, info = self.ask("/shot", video=0)
            (self.options.folder / f"{name}.png").write_bytes(png)
            time.sleep(SECONDS / 2)
            entry.update(window=json.loads(info), player=self.player())
            print(f"         {entry['window']['clearInRect']:.0%} of the window over the video is see-through, {entry['player'].get('tv')}", flush=True)
        self.key("Stop")
        self.wait("end", lambda p: not p)
        time.sleep(3)

    def go(self):
        if self.player():
            sys.exit("a video is open: Stop closes it")
        self.options.folder.mkdir(mode=0o700, parents=True, exist_ok=True)
        try:
            for name in CLIPS:
                self.clip(name, ["Enter"] if name == CLIPS[0] else self.options.again)
        finally:
            self.ask("/clip", body=b"", stop=1)
            (self.options.folder / "hdr.json").write_text(json.dumps(self.report, indent=1) + "\n")
        return all(r["error"] is None for r in self.report.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--again", default=["Right", "Enter"], type=lambda s: s.split(","))
    parser.add_argument("--tv", default=os.environ.get("QUAY_TV"), help="address:port of the TV's sdb")
    parser.add_argument("--port", type=int, default=tv.TV_PORT)
    options = parser.parse_args()
    if not options.tv:
        parser.error("which TV? --tv or QUAY_TV")
    tv.forward(options)
    sys.exit(0 if Hdr(options).go() else 1)


if __name__ == "__main__":
    main()
