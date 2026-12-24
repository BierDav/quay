#!/usr/bin/env python3
"""Plays the clips of a test build (clips/make.sh), one format after the other, and says in German what the person in front of the TV should
see and hear. About four minutes, with sound.

  formats.py <new folder> [--only eac3,hdr10-2160]

The clips are the test's own, so Quay saves nothing. No other video may be open. formats.json has what the TV's player said of each.
"""
import argparse
import json
import os
import sys
import time
from pathlib import Path

import tv
from playback import playing, position

CLIPS = {  # seconds, what the person should notice
    "eac3": (28, "Du hörst nacheinander „Vorne links“, „Mitte“, „Vorne rechts“, „Hinten rechts“, „Hinten links“, jedes Mal leuchtet das passende Feld gelb; der tiefe Ton am Schluss darf über die Lautsprecher des Fernsehers fehlen."),
    "ac3": (28, "Dasselbe noch einmal: Du hörst wieder alle fünf Namen, passend zum gelben Feld."),
    "hdr10-1080": (26, "Du siehst bunte Felder, und jedes hat die Farbe, die darin steht: „ROT“ ist kräftig rot und nicht braun, und die weißen Felder werden nach rechts immer heller."),
    "hdr10-2160": (26, "Dasselbe Bild in 4K: wieder kräftige, richtige Farben, und der weiße Balken unten wandert, ohne zu ruckeln."),
    "mixed": (60, "Eine Zahl zählt jede Sekunde weiter und es piept dazu; die Farbe wechselt ein paarmal zwischen Orange (H.264) und Blau (HEVC), ohne schwarzes Bild und ohne Pause."),
}


class Formats:
    def __init__(self, options):
        self.options, self.report = options, {}

    def ask(self, path, **query):
        with tv.request(self.options, path, timeout=20, **query) as answer:
            return answer.read()

    def state(self):
        return json.loads(self.ask("/state"))

    def clip(self, name):
        seconds, expected = CLIPS[name]
        print(f"\n{time.strftime('%H:%M:%S')} {name}: {expected}", flush=True)
        before = self.state()
        self.ask("/clip", body=b"", name=name, slow=1 if name == "mixed" else None)
        start, first, last, error, seen, stood = time.monotonic(), None, 0, None, [], 0
        while time.monotonic() - start < seconds + 25:
            time.sleep(0.5)
            state = self.state()
            if state["startedUtc"] != before["startedUtc"]:
                sys.exit("the app has started anew: it ended in between (tv.py log --previous)")
            if state["remotePresses"] != before["remotePresses"]:
                raise KeyboardInterrupt("somebody uses the remote")
            player = state["player"] or {}
            if player.get("phase") == "Failed":
                error = f"{player['errorKind']}: {player['error']}"
                break
            if player.get("phase") == "Ended" or position(player) > seconds * 1000 - 700:
                last = max(last, position(player))
                break
            if playing(player):
                at = position(player)
                first = first or time.monotonic() - start
                stood += at <= last
                last = max(last, at)
                native = player["tv"] or {}
                if (what := f"{native.get('codec')} {native.get('stream')}, sound: {native.get('audio')}") not in seen:
                    seen.append(what)
        state = self.state()
        stalls = state["films"]["count"] - before["films"]["count"]
        asked = state["clipAsked"]
        good = error is None and last > (seconds - 3) * 1000
        if name == "mixed":
            # Down to the small picture and up again.
            order = [part.split()[0] for part in asked.split(", ") if part.split()[0] in ("main", "fallback")]
            changes = sum(a != b for a, b in zip(order, order[1:]))
            good = good and (True if changes >= 2 else None)
        self.report[name] = dict(ok=good, playedMs=last, firstPictureAfter=first and round(first, 1), error=error, stalls=stalls, stoodStill=stood,
                                 asked=asked, variants=(state["player"] or {}).get("variants"), player=seen, expected=expected)
        word = {True: "played ", False: "FAILED ", None: "no change of the picture's size:"}[good]
        print(f"{word} {last / 1000:.0f} of {seconds} s, the first after {first or 0:.1f} s, {stalls} stalls, {error or 'no error'}; {seen}; asked for {asked}", flush=True)

    def go(self):
        if self.state()["player"]:
            sys.exit("a video is open: Stop closes it")
        self.options.folder.mkdir(mode=0o700, parents=True, exist_ok=True)
        try:
            for name in self.options.only:
                self.clip(name)
        except KeyboardInterrupt as e:
            print(f"stopped: {e}")
        finally:
            self.ask("/clip", body=b"", stop=1)
            (self.options.folder / "formats.json").write_text(json.dumps(self.report, indent=1, ensure_ascii=False) + "\n")
        return len(self.report) == len(self.options.only) and all(r["ok"] for r in self.report.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--only", default=list(CLIPS), type=lambda s: s.split(","))
    parser.add_argument("--tv", default=os.environ.get("QUAY_TV"), help="address:port of the TV's sdb")
    parser.add_argument("--port", type=int, default=tv.TV_PORT)
    options = parser.parse_args()
    if not options.tv:
        parser.error("which TV? --tv or QUAY_TV")
    if set(options.only) - set(CLIPS):
        parser.error(f"--only: {', '.join(CLIPS)}")
    tv.forward(options)
    sys.exit(0 if Formats(options).go() else 1)


if __name__ == "__main__":
    main()
