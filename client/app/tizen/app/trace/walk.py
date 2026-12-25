#!/usr/bin/env python3
"""The same way through the TV app each time, and what every frame of it took. Needs a test build whose library measures itself (patch.py).

  walk.py run <folder> <name> home [--switches 4]    from the big picture's button: ten rows down, up, and along the second row. Stops on a card
  walk.py run <folder> <name> page [--switches 4]    opens that card's page, down, up, and Back. Stops when the card starts a video instead
  walk.py run <folder> <name> search [--switches 4]  after "go search": opens it, down to its cards and on, up, and Back
  walk.py go top | search                            to the big picture's button; from a row to the sidebar's Search. LOOK
  walk.py report <folder> [<name>...]                a table of what the runs took
  --screens android  with Android TV's own pages (QuayTvScreens): the same rows, but there a row's title takes no focus, so one press is a row
A key's handling scrolls, which composes and lays out what comes in: that is in no frame's time. Only keys, so that all is the same for both
kinds of pages. QUAY_PORT is where the test port is forwarded to (tv.py forward), else 18811. Switches: 4: no pictures for the session replays,
256: the lists prepare nothing between the frames, as before, 2: wait for the GPU; only in the shared pages 8: no focus ring, 16: it jumps,
32: cards stay, 64: the big picture stays (Timeline.cs, TvExperiment.kt).
"""
import json
import os
import statistics
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

# number: name, key, times, ms from one press to the next
STEPS = {
    1: ("at rest, 3 s", None, 1, 3000),
    2: ("Home: 10 rows down", "Down", 10, 600),
    3: ("Home: 10 rows up", "Up", 10, 600),
    4: ("Home: to the second row", "Down", 2, 500),
    5: ("Home: 15 x Right in a row", "Right", 15, 400),
    6: ("Home: Left held", "Left", 1, 0),
    8: ("a page opens", "Enter", 1, 2500),
    9: ("page: 10 x Down", "Down", 10, 500),
    10: ("page: 10 x Up", "Up", 10, 500),
    11: ("the page closes", "Back", 1, 2000),
    12: ("Search opens", "Enter", 1, 2500),
    14: ("Search: 7 x Down", "Down", 7, 500),
    15: ("Search: 7 x Up", "Up", 7, 500),
    16: ("Search closes", "Back", 1, 2000),
}
# How often a step presses its key, where the pages differ; and the ways.
TIMES = {"shared": {2: 20, 3: 20, 4: 3}, "android": {}}
TOP = {"shared": ["Up"] * 6, "android": ["Up"] * 4}
SEARCH = {"shared": TOP["shared"] + ["Left", "Left", "Up", "Up", "Down"], "android": TOP["android"] + ["Back", "Up"]}
PARTS = {"home": (1, 2, 3, 4, 5), "page": (8, 9, 10, 11), "search": (12, 14, 15, 16)}
FED, CAME, GOT, FRAME, MARK = 1, 2, 3, 4, 5
PHASES = ("setup", "effects", "compose", "draw", "Skia", "submit", "picture")
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def ask(path, post=False, **query):
    url = f"http://127.0.0.1:{os.environ.get('QUAY_PORT', '18811')}{path}?{urllib.parse.urlencode(query)}"
    request = urllib.request.Request(url, data=b"" if post else None, headers={"X-Quay-Test": "1"}, method="POST" if post else "GET")
    return opener.open(request, timeout=30).read()


def run(folder, name, part, switches, screens):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / f"{name}-{part}-machine.txt").write_bytes(ask("/machine"))
    print(ask("/trace", True, switches=switches | 1).decode())
    print(ask("/profile", True, on=1).decode())
    start = time.monotonic()
    for number in PARTS[part]:
        what, key, times, gap = STEPS[number]
        times = TIMES[screens].get(number, times)
        ask("/trace", True, mark=number)
        for _ in range(times):
            next_one = time.monotonic() + gap / 1000
            if key:
                ask("/key", True, name=key, hold=60)
            time.sleep(max(0, next_one - time.monotonic()))
        if number == 8 and (json.loads(ask("/state"))["player"] or {}).get("tv"):
            ask("/key", True, name="Back")
            sys.exit("NOT MEASURED: the card has started a video. Pressed Back; look, and take another card")
    ask("/trace", True, mark=99)
    print(f"{time.monotonic() - start:.0f} s. {ask('/profile', True, on=0).decode()}")
    (folder / f"{name}-{part}.trace").write_bytes(ask("/trace"))
    (folder / f"{name}-{part}.profile").write_bytes(ask("/profile"))
    (folder / f"{name}-{part}-end.png").write_bytes(ask("/shot", width=1280, video=0))
    report(folder, [f"{name}-{part}"])


def load(file):
    host, library = [], []
    for line in filter(str.strip, file.read_text().splitlines()):
        kind, *numbers = line.split()
        (host if kind == "H" else library).append([int(n) for n in numbers])
    return host, library


def at(values, share):
    values = sorted(values)
    return values[min(len(values) - 1, int(len(values) * share))] if values else 0.0


def ms(ns):
    return ns / 1e6


def steps(host, library):
    """For each step: its keys (when fed, when the window had it, when the scene) and its frames."""
    marks = [(r[1], r[2]) for r in host if r[0] == MARK] + [(float("inf"), 0)]
    for (start, number), (end, _) in zip(marks, marks[1:]):
        if number not in STEPS:
            continue
        inside = lambda t: start <= t < end
        frames = [r for r in library if r[0] == 1 and inside(r[1])]
        keys = [r for r in host if r[0] == GOT and r[2] % 10 == 1 and inside(r[1])]
        # In the library: a press's row, and the row before it, for what was allocated and collected meanwhile.
        presses = [(r, library[i - 1] if i else r) for i, r in enumerate(library) if r[0] == 2 and r[9] % 10 == 0 and inside(r[1])]
        fed = [r[1] for r in host if r[0] == FED and r[3] == 1 and inside(r[1])]
        came = [r[1] for r in host if r[0] == CAME and r[2] % 10 == 1 and inside(r[1])]
        calls = [r for r in host if r[0] == FRAME and inside(r[1])]
        ahead = [r for r in library if r[0] == 3 and inside(r[1])]
        yield number, fed, came, keys, frames, presses, ahead


def report(folder, names):
    for name in names or sorted(p.stem for p in folder.glob("*.trace")):
        host, library = load(folder / f"{name}.trace")
        print(f"\n## {name}\n")
        print("| step | frames drawn | frame's work: median / 95 % / worst ms | from frame to frame: median / 95 % / worst ms | over 33 ms | key to window / to scene / to picture: median ms | worst key to picture | handling the key: median / worst ms | GC in that: median / worst ms | MB in that: median / worst | frames until rest, ms | " + " | ".join(PHASES) + " | GC: pauses, ms | KB per frame | ring asked | prepared ahead: times, median / worst ms |")
        print("|" + "---|" * (16 + len(PHASES)))
        each = []
        for number, fed, came, keys, frames, presses, ahead in steps(host, library):
            drawn = [f for f in frames if f[9] & 8]
            work = [ms(f[8] - f[1]) for f in frames]
            gaps = [ms(b[1] - a[1]) for a, b in zip(drawn, drawn[1:]) if b[1] - a[1] < 1e9]
            # What follows a pause is no slow frame.
            gaps = [g for g, (a, b) in zip(gaps, zip(drawn, drawn[1:])) if g < 100 or b[9] & 2]
            to_picture, until_rest, counts = [], [], []
            for i, key in enumerate(keys):
                begin = fed[i] if len(fed) == len(keys) else key[1]
                following = keys[i + 1][1] if i + 1 < len(keys) else float("inf")
                mine = [f for f in drawn if key[1] <= f[1] < following]
                if mine:
                    to_picture.append(ms(mine[0][8] - begin))
                    until_rest.append(ms(mine[-1][8] - begin))
                    counts.append(len(mine))
            window = [ms(c - f) for f, c in zip(fed, came)] if len(fed) == len(came) else []
            scene = [ms(k[1] - f) for f, k in zip(fed, keys)] if len(fed) == len(keys) else []
            parts = []
            for p in range(len(PHASES)):
                ends = [(f[2 + p], max([t for t in f[1:2 + p] if t])) for f in drawn if f[2 + p]]
                parts.append([ms(a - b) for a, b in ends])
            total = sum(sum(p) for p in parts) or 1
            pauses = ms((frames[-1][12] - frames[0][12]) * 100) if frames else 0
            collections = [(frames[-1][11] // d - frames[0][11] // d) % 1000 for d in (1, 1000, 1000000)] if frames else [0, 0, 0]
            memory = (drawn[-1][13] - drawn[0][13]) / 1024 / max(1, len(drawn) - 1) if len(drawn) > 1 else 0
            ring = sum(1 for f in drawn if f[9] >> 8 & 1), sum(1 for f in drawn if f[9] >> 8 & 2)
            handling = [ms(k[3] - k[1]) for k, _ in presses]
            collecting = [(k[12] - before[12]) / 1e4 for k, before in presses]
            allocated = [(k[13] - before[13]) / 1048576 for k, before in presses]
            both = lambda v: f"{at(v, .5):.0f} / {max(v):.0f}" if v else "?"
            med = lambda v: f"{at(v, .5):.0f}" if v else "?"
            if keys:
                each.append(f"- {STEPS[number][0]}: handling " + " ".join(f"{h:.0f}" for h in handling) + "; key to picture " + " ".join(f"{p:.0f}" for p in to_picture))
            print(f"| {STEPS[number][0]} | {len(drawn)} | {at(work, .5):.1f} / {at(work, .95):.1f} / {max(work, default=0):.0f} | "
                  f"{at(gaps, .5):.1f} / {at(gaps, .95):.1f} / {max(gaps, default=0):.0f} | {sum(g > 33.4 for g in gaps)} | "
                  f"{med(window)} / {med(scene)} / {med(to_picture)} | {max(to_picture, default=0):.0f} | {both(handling)} | {both(collecting)} | {both(allocated)} | "
                  f"{statistics.mean(counts) if counts else 0:.0f}, {med(until_rest)} | "
                  + " | ".join(f"{sum(p) / total:.0%} ({at(p, .5):.1f}, worst {max(p, default=0):.0f})" for p in parts)
                  + f" | {collections[0]}+{collections[1]}+{collections[2]}, {pauses:.0f} | {memory:.0f} | {ring[0]}, moved {ring[1]} | {len(ahead)}, {both([ms(r[3] - r[1]) for r in ahead])} |")
        print("\nEach press, ms:\n" + "\n".join(each))
        print("\nThe slowest frames, ms: " + ", ".join(PHASES))
        for f in sorted((f for f in library if f[0] == 1), key=lambda f: f[1] - f[8])[:8]:
            step = [STEPS[n][0] for n, _, _, _, frames, _, _ in steps(host, library) if f in frames]
            times, last = [], f[1]
            for t in f[2:9]:
                times.append(ms(t - last) if t else 0)
                last = t or last
            print(f"- {ms(f[8] - f[1]):.0f}: " + " ".join(f"{t:.0f}" for t in times) + f"; {f[10]} effects, asked {f[9] & 7}, {(step or ['?'])[0]}")


if __name__ == "__main__":
    args = sys.argv[1:]
    options = {"--switches": "0", "--screens": "shared"}
    for option in options:
        if option in args:
            i = args.index(option)
            options[option] = args[i + 1]
            del args[i:i + 2]
    screens = options["--screens"]
    if len(args) == 4 and args[0] == "run" and args[3] in PARTS and screens in TIMES:
        run(Path(args[1]), args[2], args[3], int(options["--switches"]), screens)
    elif args in (["go", "top"], ["go", "search"]) and screens in TIMES:
        for name in (TOP if args[1] == "top" else SEARCH)[screens]:
            ask("/key", True, name=name, hold=60)
            time.sleep(.5)
    elif len(args) > 1 and args[0] == "report":
        report(Path(args[1]), args[2:])
    else:
        sys.exit(__doc__)
