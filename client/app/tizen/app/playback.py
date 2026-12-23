#!/usr/bin/env python3
"""Checks video playback in a test build (README.md) and tries to leave the title where it was.

  playback.py <new folder> --open Down,Enter     from Home: presses these keys and takes a picture. Look at it: is the watch button of
                                                 the right title focused?
  playback.py <the folder> --title "Its name"    plays it for about a minute and a half, and writes pictures, report.json and a summary

Quay saves the position every ten seconds, on each pause and at the end, and Home lists every title that has one above 0. So take the
title that is first under "Continue watching": this plays on from its position, seeks back, and stops where it began. A title that was
never started is rewound to its beginning, which Home does not list if the TV then says exactly 0; the summary says whether it did.
The pictures show the user's library: keep them private.
"""
import argparse
import json
import os
import struct
import subprocess
import sys
import time
import zlib
from datetime import datetime
from pathlib import Path
from urllib.error import HTTPError

import tv


class Stopped(Exception):
    pass


def pixels(png):
    """Every eighth pixel of a picture as Picture.cs writes it (one IDAT, RGB rows without a filter), as (size, bytes)."""
    width, height = struct.unpack_from(">II", png, 16)
    if png[24:26] != bytes([8, 2]) or png[37:41] != b"IDAT":
        raise ValueError("not a picture of the test port")
    rows, stride = zlib.decompress(png[41:-16]), width * 3 + 1
    if len(rows) != height * stride or any(rows[::stride]):
        raise ValueError("not a picture of the test port")
    return (width, height), b"".join(rows[y * stride + 1 + x * 3:y * stride + 4 + x * 3] for y in range(0, height, 8) for x in range(0, width, 8))


def difference(first, second):
    """How much of the picture changed, 0..1: values that differ by more than noise."""
    (size, a), (other, b) = pixels(first), pixels(second)
    if size != other:
        return None
    return round(sum(abs(x - y) > 12 for x, y in zip(a, b)) / len(a), 4)


def spread(png):
    """Contrast within a colour channel, ignoring the outer hundredths. A solid red frame has none."""
    rgb = pixels(png)[1]
    return max(values[len(values) * 99 // 100] - values[len(values) // 100]
               for values in (sorted(rgb[i::3]) for i in range(3)))


def position(player):
    native = (player.get("tv") or {}).get("positionMs")
    return native if isinstance(native, int) else player.get("positionMs", 0)


def playing(player):
    return player.get("phase") == "Ready" and player["playWhenReady"] and not player["buffering"]


def paused(player):
    return player.get("phase") == "Ready" and not player["playWhenReady"] and not player["buffering"]


def no_pictures(player):
    """Why this TV can give no picture of any video, or None. Such a TV can still play it."""
    return "the TV does not support raw video" if (player.get("tv") or {}).get("rawVideo") is False else None


def size(player, window):
    """The share of the window that the video has."""
    rect = player.get("rect", "")
    if rect.startswith("Fill"):
        return 1.0
    if not rect.startswith(("Rect", "Crop")):
        return 0.0
    (w, h), (ww, wh) = (map(int, s.split("x")) for s in (rect.split()[-1], window))
    return w * h / (ww * wh)


class Playback:
    def __init__(self, options):
        self.options, self.folder = options, options.folder.resolve()
        self.report = {"title": options.title, "checks": [], "keys": [], "samples": [], "pictures": {}, "states": {}}
        self.run, self.window, self.clock = None, "1920x1080", time.monotonic()
        self.unseen = None

    # A key is never sent twice: when only its answer got lost, a second one would do something else.
    def ask(self, path, **query):
        with tv.request(self.options, path, timeout=20, **query) as answer:
            return answer.read(), answer.headers.get("Quay-Info")

    def key(self, name):
        self.report["keys"].append([round(time.monotonic() - self.clock, 1), name])
        self.ask("/key", body=b"", name=name)

    def player(self, name=None, *, allow_failed=False):
        self.state = state = json.loads(self.ask("/state")[0])
        if self.run not in (None, state["startedUtc"]):
            raise Stopped("the app has started anew: it ended in between (tv.py log --previous)")
        self.run = state["startedUtc"]
        player = state["player"] or {}
        if name:
            self.report["states"][name] = state
        if player:
            self.report["samples"].append({
                "utc": state["nowUtc"], "positionMs": position(player), "phase": player["phase"], "plays": player["playWhenReady"],
                "buffering": player["buffering"], "rect": player["rect"], "tv": player["tv"]})
        if state["message"] or (not allow_failed and player.get("phase") == "Failed"):
            raise Stopped(f"the app says: {state['message'] or player['error']}")
        return player

    def wait(self, name, condition, seconds=8.0):
        end = time.monotonic() + seconds
        while True:
            player = self.player(name)
            if condition(player):
                return player
            if time.monotonic() > end:
                raise Stopped(f"not reached in {seconds:.0f} s: {name}; it is in report.json")
            time.sleep(0.2)

    def check(self, what, ok, detail=""):
        """ok None: could not be told."""
        word = {True: "ok     ", False: "FAILED ", None: "unknown"}[ok]
        self.report["checks"].append({"what": what, "ok": ok, "detail": detail})
        print(f"{word} {what}{f': {detail}' if detail else ''}", flush=True)
        self.save()

    def save(self):
        (self.folder / "report.json").write_text(json.dumps(self.report, indent=1, ensure_ascii=False) + "\n")

    def shot(self, name, **query):
        png, info = self.ask("/shot", **query)
        (self.folder / f"{name}.png").write_bytes(png)
        info = self.report["pictures"][name] = json.loads(info)
        self.window = info["window"]
        return info

    def video(self, name):
        """The video alone, from the TV's player, or None."""
        began = time.monotonic()
        try:
            png = self.ask("/video")[0]
        except HTTPError as e:
            self.report["pictures"][name] = {"error": e.read().decode().strip()}
            return None
        (self.folder / f"{name}.png").write_bytes(png)
        self.report["pictures"][name] = {"seconds": round(time.monotonic() - began, 1), "size": pixels(png)[0], "spread": spread(png)}
        return png

    def two(self, name, seconds):
        first = self.video(f"{name}-1")
        time.sleep(seconds)
        second = self.video(f"{name}-2")
        return (difference(first, second), min(spread(first), spread(second))) if first and second else (None, None)

    def in_picture(self, info):
        """Whether the video is in this picture of the app: result and detail of a check."""
        return (None, self.unseen) if self.unseen else (info["video"].startswith("put into"), info["video"])

    def require_idle(self):
        # Tizen has no automatic previews. Even a paused or short video belongs to the viewer.
        if self.player("before"):
            raise Stopped("a video is already open or loading")

    def open(self):
        self.require_idle()
        self.folder.mkdir(mode=0o700, parents=True)
        for key in self.options.open.split(","):
            self.key(key)
            time.sleep(1.2)
        self.shot("0-title", width=1280, video=0)
        print(self.folder / "0-title.png")

    def start(self):
        self.require_idle()
        self.started = True
        self.key("Enter")
        pressed = time.monotonic()
        # A resumed title is Ready but paused at zero until PlayerSession.openAt finishes its seek.
        opened = self.wait("opened", lambda p: playing(p) and p["durationMs"] > 600_000 and size(p, self.window) == 1, 40)
        self.begin = position(opened)
        self.duration = opened["durationMs"]
        self.report["startMs"], self.report["durationMs"] = self.begin, self.duration
        # At once: if the app ends before this is over, somebody has to put it back by hand.
        (self.folder / "began-at.txt").write_text(f"{self.options.title}: {self.begin} ms, {self.begin // 60_000} min {self.begin // 1000 % 60} s\n")
        if self.begin + 120_000 > self.duration * 0.85:
            raise Stopped("too near its end: Quay would mark it as watched")
        self.wait("plays", lambda p: playing(p) and position(p) > self.begin + 300, 30)
        self.check("the title starts", True, f"{time.monotonic() - pressed:.1f} s after OK, at {self.begin / 1000:.0f} of {self.duration / 1000:.0f} s")

        time.sleep(4.5)  # until the controls have gone

    def play(self):
        self.start()
        self.frames()
        self.nothing_over_it()
        self.unseen = no_pictures(self.player())
        difference_playing, contrast = self.two("1-video", 3)
        if difference_playing is None:
            self.check("a. the TV's player gives pictures of the video", None, self.unseen or str(self.report["pictures"]["1-video-1"]))
        else:
            self.check("a. the TV's player gives pictures of the video", contrast > 24, f"{self.report['pictures']['1-video-1']}")
            self.check("a. two pictures, seconds apart, differ", difference_playing > 0.02, f"{difference_playing:.1%} of the picture")
        info = self.shot("2-playing", width=1280)
        self.check("a. put together with the app's own picture", *self.in_picture(info))

        self.key("Pause")
        self.wait("paused", paused)
        still = position(self.player())
        same, contrast = self.two("3-paused", 1)
        moved = position(self.player()) - still
        self.check("pause: the position stands", abs(moved) < 200, f"{moved} ms")
        self.check("pause: two visible pictures are the same", None if same is None else same < 0.01 and contrast > 24,
                   (self.unseen or "") if same is None else f"{same:.1%} differs, contrast {contrast}")
        self.shot("4-paused", width=1280)

        self.back_past_the_beginning()
        self.dock()
        if self.options.during:
            done = subprocess.run(self.options.during, shell=True, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            (self.folder / "during.txt").write_text(done.stdout)
            self.check("the command while it plays", done.returncode == 0, "during.txt")

    def frames(self):
        first = self.player("moving")
        start = self.report["samples"][-1]
        end, stood, buffered = time.monotonic() + 5, 0, 0
        last = first
        while time.monotonic() < end:
            time.sleep(0.5)
            now = self.player("moving")
            stood += position(now) <= position(last)
            buffered += now["buffering"]
            last = now
        at = [datetime.fromisoformat(s["utc"][:26].rstrip("Z")) for s in (self.report["samples"][-1], start)]
        elapsed = (at[0] - at[1]).total_seconds()
        if elapsed <= 0:
            raise Stopped("the TV's clock did not advance")
        rate = (position(last) - position(first)) / (elapsed * 1000)
        self.check("c. the position moves with the clock", 0.9 < rate < 1.1 and not stood, f"{rate:.3f} of real time, stood still {stood} times, buffering {buffered} times")
        native = last["tv"] or {}
        self.check("c. the TV's player says it plays", native.get("state") == "Playing", json.dumps(native))

    def nothing_over_it(self):
        info = self.shot("2-app-alone", width=1280, video=0)
        visible = (self.player()["tv"] or {}).get("visible")
        self.check("b. nothing of the app covers the video", info["clearInRect"] > 0.98 and visible is True and not info["keyboardOnTop"] and not info["messageOnTop"],
                   f"{info['clearInRect']:.1%} of {info['videoRect']} is see-through, the player's display is visible: {visible}")

    def rewind(self, by):
        """Presses for about this many milliseconds: each is a hundredth of the video, 5 s to a minute (TvSeek.kt)."""
        step = min(max(self.duration // 100, 5_000), 60_000)
        times = max(1, -(-by // step))
        before = position(self.player())
        for _ in range(times):
            self.key("Rewind")
            time.sleep(0.35)  # apart from each other, but one seek
        wanted = max(0, before - times * step)
        after = self.wait("rewound", lambda p: p and not p["buffering"] and position(p) < max(before - times * step // 2, 500), 15)
        return before, wanted, position(after)

    def back_past_the_beginning(self):
        now = position(self.player())
        # Enough before it that the rest plays up to it.
        before, wanted, after = self.rewind(now - self.begin + (0 if self.begin < 1_500 else 20_000))
        self.check("seek back", abs(after - wanted) < 1_500, f"from {before / 1000:.1f} to {after / 1000:.1f} s, wanted {wanted / 1000:.1f}")
        self.key("Play")
        self.wait("plays after the seek", lambda p: playing(p) and position(p) > after + 300)
        self.video("5-after-seek")

    def dock(self):
        # Not while the controls show or go: 0.3.0 can end with an error then (quay#123).
        time.sleep(4)
        for _ in range(4):
            if self.shot("5-controls-gone", width=480, video=0)["clearInRect"] > 0.98:
                break
            time.sleep(1.5)
        else:
            raise Stopped("the controls stay, so it is not docked")
        small = lambda p: playing(p) and 0 < size(p, self.window) < 0.5
        self.key("Back")
        time.sleep(1)
        # The first Back may only have taken the remote back to the video.
        if size(self.player(), self.window) == 1:
            self.key("Back")
        at = self.wait("docked", small)
        time.sleep(1)
        info = self.shot("6-docked", width=1280)
        self.check("docked, it plays on in its place",
                   info["clearInRect"] > 0.98 and (at.get("tv") or {}).get("visible") is True
                   and not info["keyboardOnTop"] and not info["messageOnTop"],
                   f"{at['rect']}, {info['clearInRect']:.1%} see-through, the player's display is visible: {(at.get('tv') or {}).get('visible')}")
        self.check("docked, the video is in the picture", *self.in_picture(info))
        # From the title's page to Home, and there back to the player. While one is docked, Back never leaves the app.
        for _ in range(4):
            if size(self.player(), self.window) == 1:
                break
            self.key("Back")
            time.sleep(1.2)
        at = self.wait("full again", lambda p: playing(p) and size(p, self.window) == 1)
        self.shot("7-full-again", width=1280)
        self.check("back to the whole screen, it plays on", True, f"at {position(at) / 1000:.1f} s")

    def leave(self):
        """Also after a failure: the title goes back to where it was, as far as the player still can."""
        player = self.player(allow_failed=True)
        if not player or player.get("phase") == "Failed":
            # Quay closes the native player while counting down to another attempt.
            if self.report["samples"]:
                self.key("Stop")
                raise Stopped("sent Stop to cancel retries, cannot confirm the position")
            raise Stopped("no player was seen, cannot confirm the position")
        if self.begin is None:
            self.key("Stop")
            raise Stopped("sent Stop before the starting position was available")
        if abs(player["durationMs"] - self.duration) > 2_000:
            raise Stopped("the duration changed, cannot tell whether it is still the same film")
        fresh = self.begin < 1_500
        try:
            if fresh:
                self.key("Pause")
                self.wait("paused at the end", paused)
                self.rewind(position(self.player()) + 1)
                time.sleep(1.5)
            else:
                if position(player) > self.begin + 1_500:
                    self.rewind(position(player) - self.begin + 2_000)
                    self.key("Play")
                elif position(player) < self.begin - 400 and not player["playWhenReady"]:
                    self.key("Play")
                self.wait("where it began", lambda p: position(p) >= self.begin - 400, 75)
        except Stopped as e:
            self.check("the title goes back to where it was", False, str(e))
        last = position(self.player("before stop"))
        self.key("Stop")
        self.wait("stopped", lambda p: not p or p.get("tv") is None)
        self.report["endMs"] = last
        self.check("position just before Stop", last == 0 if fresh else abs(last - self.begin) < 2_000, f"{self.begin / 1000:.3f} s before, about {last / 1000:.3f} s now")
        time.sleep(1.5)
        self.shot("8-stopped", width=1280, video=0)

    def go(self):
        self.folder.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.begin = None
        self.started = False
        try:
            try:
                self.play()
            except (Stopped, OSError, ValueError, KeyError, KeyboardInterrupt) as e:
                self.check("went to its end", False, f"{type(e).__name__}: {e}")
            finally:
                if self.started:
                    try:
                        self.leave()
                    except (Stopped, OSError, ValueError, KeyError, KeyboardInterrupt) as e:
                        self.check("restored the position", None, f"{type(e).__name__}: {e}")
        finally:
            self.save()
            print(self.folder / "report.json")
            try:
                (self.folder / "log.txt").write_bytes(self.ask("/log", lines=400)[0])
            except OSError as e:
                print(f"no log: {e}")
        if self.unseen:
            print(f"No picture proves that the video shows: {self.unseen}. Look at the panel.")
        return "endMs" in self.report and all(c["ok"] is True for c in self.report["checks"])


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    what = parser.add_mutually_exclusive_group(required=True)
    what.add_argument("--open", metavar="KEYS", help="separated by commas")
    what.add_argument("--title", help="what plays, for the report")
    parser.add_argument("--during", metavar="COMMAND", help="also run this on the computer while the video plays")
    parser.add_argument("--tv", default=os.environ.get("QUAY_TV"), help="address:port of the TV's sdb")
    parser.add_argument("--port", type=int, default=tv.TV_PORT)
    options = parser.parse_args()
    if not options.tv:
        parser.error("which TV? --tv or QUAY_TV")
    tv.forward(options)
    playback = Playback(options)
    if options.open:
        try:
            playback.open()
        except Stopped as e:
            sys.exit(str(e))
    else:
        sys.exit(0 if playback.go() else 1)


if __name__ == "__main__":
    main()
