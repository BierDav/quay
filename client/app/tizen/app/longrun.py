#!/usr/bin/env python3
"""Plays a film for hours in a test build (README.md) and writes down once a minute how that goes. Nobody has to watch it.

  playback.py <new folder> --open Down,Enter             from Home, as for playback.py: is the right title's watch button focused?
  longrun.py <the folder> --title "Its name"             100 minutes, then the network gone twice for a minute
  longrun.py <the folder> --title "Its name" --parts standby     somebody has to switch the TV off and on again, when this says so

--parts takes any of watch, network and standby, in the order in which they are to run. For "network", first
"tv.py network through", then stop and start the app: only then its connections go through the test port, which can cut them off. The TV's
own network stays as it is. "tv.py network usual" and another start end that.

It never plays past 85% of the title, where Quay would soon mark it as watched, but goes back to where it began and on from there. At the
end the title goes back to where it was. When somebody uses the remote, it presses nothing any more: the TV is theirs, and began-at.txt
says where the title was. minutes.tsv has the minutes, report.json all there is. Keep them private.
"""
import argparse
import http.client
import os
import subprocess
import sys
import time
import urllib.error
from pathlib import Path

import playback
import tv
from playback import Stopped, playing, position

COLUMNS = ["utc", "minute", "film_s", "of_real_time", "stalls", "stalled_s", "failures", "opened", "rss_mb", "highest_mb", "managed_mb",
           "free_on_tv_mb", "threads", "processor_percent", "video", "last_error"]


class Used(Stopped):
    """Somebody has the remote."""


class LongRun(playback.Playback):
    def __init__(self, options):
        super().__init__(options)
        self.presses, self.used, self.alone = None, False, True
        self.report["minutes"] = []

    # What only reads may be asked again: over hours, the connection to the TV breaks off now and then.
    def ask(self, path, **query):
        if query.get("body") is not None:
            return super().ask(path, **query)
        end = time.monotonic() + self.options.patience
        while True:
            try:
                return super().ask(path, **query)
            except urllib.error.HTTPError:
                raise
            except (OSError, http.client.HTTPException) as e:
                if time.monotonic() > end:
                    raise Stopped(f"the app does not answer: {e}") from e
            time.sleep(2)
            self.reconnect()

    def reconnect(self):
        subprocess.run(["sdb", "disconnect", self.options.tv], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            tv.forward(self.options)
        except SystemExit:
            pass  # the TV does not answer yet

    def key(self, name):
        if self.used:
            raise Used(f"did not press {name}")
        super().key(name)

    def player(self, name=None, *, allow_failed=False):
        try:
            return super().player(name, allow_failed=allow_failed)
        finally:
            presses = getattr(self, "state", {}).get("remotePresses", 0)
            if self.presses is None:
                self.presses = presses
            elif self.alone and presses != self.presses:
                self.used = True
                raise Used("somebody uses the remote")

    # Parts

    def play(self):
        self.start()
        for part in self.options.parts:
            getattr(self, part)()

    def watch(self):
        """The film, a line for each minute."""
        with open(self.folder / "minutes.tsv", "a") as lines:
            if not lines.tell():
                print(*COLUMNS, sep="\t", file=lines)
            self.player()
            mark = first = self.mark()
            away, played, elapsed = None, 0.0, 0.0
            while mark["at"] - first["at"] < self.options.minutes * 60:
                time.sleep(5)
                player = self.player(allow_failed=True)
                now = self.mark()
                # Quay opens a film that failed again by itself: within two minutes at the latest, if it can.
                if playing(player):
                    away = None
                elif player.get("phase") == "Ready" and not player["playWhenReady"]:
                    raise Stopped("the film is paused, and this did not do it")
                else:
                    away = away or now["at"]
                    if now["at"] - away > 120:
                        raise Stopped("the film has not played for two minutes")
                if now["at"] - mark["at"] > 57 or self.past_the_limit(player):
                    played += self.minute(first, mark, now, player, lines)
                    elapsed += now["at"] - mark["at"]
                    if self.past_the_limit(player):
                        self.again_from_the_beginning()
                        now = self.mark()
                    mark = now
        self.judge(played, elapsed)

    def past_the_limit(self, player):
        return playing(player) and position(player) > self.duration * 0.85 - 60_000

    def mark(self):
        return {"at": time.monotonic(), "state": self.state, "position": position(self.state["player"] or {})}

    def minute(self, first, before, now, player, lines):
        old, new = before["state"], now["state"]
        films, were, seconds = new["films"], old["films"], now["at"] - before["at"]
        moved = (now["position"] - before["position"]) / 1000 if now["position"] else 0
        line = dict(zip(COLUMNS, [
            new["nowUtc"][:19], round((now["at"] - first["at"]) / 60, 1), now["position"] // 1000, round(moved / seconds, 3),
            films["count"] - were["count"], round((films["totalMs"] - were["totalMs"]) / 1000, 1), films["failures"] - were["failures"],
            films["opened"] - were["opened"], new["memoryMb"]["rss"], new["memoryMb"]["highestRss"], new["memoryMb"]["managedHost"],
            new["memoryMb"]["freeOnTv"], new["threads"], round((new["processorSeconds"] - old["processorSeconds"]) / seconds * 100),
            (player.get("tv") or {}).get("stream", ""), new["lastError"] if new["lastError"] != old["lastError"] else ""]))
        self.report["minutes"].append(line)
        text = "\t".join(str(v).replace("\t", " ").replace("\n", " ") for v in line.values())
        print(text, file=lines, flush=True)
        print(text, flush=True)
        self.save()
        return moved

    def again_from_the_beginning(self):
        self.rewind(position(self.player()) - self.begin)
        self.key("Play")
        self.wait("plays again from where it began", playing, 30)

    def judge(self, played, elapsed):
        minutes = self.report["minutes"]
        total = sum(m["stalled_s"] for m in minutes)
        failures = sum(m["failures"] for m in minutes)
        self.check("the film played on", played > elapsed * 0.97, f"{played / 60:.1f} of {elapsed / 60:.1f} minutes")
        self.check("without an error", failures == 0, f"{failures}, the last: {self.state['films']['lastFailure']}")
        self.check("without standing still for long", total < elapsed * 0.01, f"{sum(m['stalls'] for m in minutes)} times, {total:.0f} s in all")
        rss = [m["rss_mb"] for m in minutes[5:]]  # it settles first
        if len(rss) < 20:
            self.check("the memory does not grow", None, "too short to tell: 25 minutes at least")
        else:
            early, late = (sorted(part)[len(part) // 2] for part in (rss[:10], rss[-10:]))
            self.check("the memory does not grow", late - early < 30, f"{early} MB at first, {late} MB at the end, {minutes[-1]['highest_mb']} MB at the most")

    def network(self):
        for refuse, how in ((0, "nothing arrives"), (1, "every connection fails")):
            self.wait("plays before the network goes", playing, 60)
            through = self.state["network"]
            if not through or not through["filmRequests"] or not through["appConnections"]:
                self.check(f"without a network, {how}", None, f"not everything goes through the test port: {through}. tv.py network through, then start the app anew")
                return
            self.gone(refuse, how)
            time.sleep(35)  # until Quay's pauses between two tries are short again

    def gone(self, refuse, how):
        self.ask("/network", body=b"", cut=self.options.gone, refuse=refuse)
        start, tries = time.monotonic(), self.state["films"]["opened"]
        what = f"without a network for {self.options.gone} s, {how}"
        stood = stopped_at = back = None
        last = position(self.player(allow_failed=True))
        while True:
            time.sleep(1)
            player, now = self.player(allow_failed=True), time.monotonic()
            at = position(player) if player else 0
            moves, before, last = playing(player) and at > last, last, at
            if back is None and self.state["network"]["cutMsLeft"] == 0:
                back = now
            if not moves:
                if stood is None:
                    stood, stopped_at = now, before
            elif back is None:
                stood = None  # it only waited for a moment
            elif stood is not None:
                break
            if back is not None and stood is None and now - back > 60:
                self.check(what, True, "it had enough of the film to play on")
                return
            if back is not None and now - back > 120:
                self.check(what, False, "it does not play again two minutes after the network came back")
                raise Stopped("the film does not come back")
        self.check(what, abs(at - stopped_at) < 10_000,
                   f"it stood still after {stood - start:.0f} s and played again {now - back:.0f} s after the network came back, "
                   f"{(at - stopped_at) / 1000:+.1f} s from there, after {self.state['films']['opened'] - tries} tries")

    def standby(self):
        self.wait("plays before standby", playing, 60)
        before, run = position(self.player()), self.run
        self.alone = False  # the remote is somebody's now, as asked
        off = lambda: not self.state["shown"] or self.state["display"] == "Off"
        self.say("NOW: switch the TV off with its remote. Wait for a minute, then switch it on again.")
        end = time.monotonic() + 600
        gone = False
        while not gone:
            if time.monotonic() > end:
                raise Stopped("nobody switched the TV off")
            time.sleep(1)
            try:
                self.look(5)
                gone = off()
            except (Stopped, OSError):
                gone = True  # it sleeps deeply enough that nothing answers
        asleep = time.monotonic()
        self.check("standby", True, f"the TV went off at {before / 1000:.0f} s or later")
        paused = None
        while True:
            if time.monotonic() - asleep > 3600:
                raise Stopped("nobody switched the TV on again")
            time.sleep(2)
            try:
                self.look(5)
            except (Stopped, OSError):
                self.reconnect()
                continue
            player = self.state["player"] or {}
            if self.state["startedUtc"] != run or not off():
                break
            paused = not player.get("playWhenReady", False)
        slept = time.monotonic() - asleep
        if self.state["startedUtc"] != run:
            self.check("the app is still there after standby", False, f"it ended, after {slept:.0f} s; Quay has the position it saved")
            raise Stopped("the app has started anew")
        self.check("the app is still there after standby", True, f"{slept:.0f} s later")
        self.check("in standby the film was paused", paused)
        self.presses, self.alone = self.state["remotePresses"], True
        player = self.wait("the film after standby", lambda p: p, 60)
        if not playing(player):
            self.key("Play")
        pressed = time.monotonic()
        at = position(self.wait("plays after standby", lambda p: playing(p) and position(p) > 0, 90))
        self.check("it plays on after standby", at > before - 5_000, f"{time.monotonic() - pressed:.0f} s after Play, at {at / 1000:.0f} s; it was at {before / 1000:.0f} s")

    def look(self, seconds):
        """Only the state, without waiting for a TV that sleeps."""
        patience, self.options.patience = self.options.patience, seconds
        try:
            super().player(allow_failed=True)
        except Stopped:
            if self.state["startedUtc"] == self.run:
                raise
        finally:
            self.options.patience = patience

    def say(self, text):
        print(f"\a{time.strftime('%H:%M:%S')} {text}", flush=True)
        if self.options.tell:
            subprocess.run([*self.options.tell.split(), text], stdout=subprocess.DEVNULL)

    def leave(self):
        if self.used:
            self.check("restored the position", None, f"somebody uses the TV, so nothing was pressed. {(self.folder / 'began-at.txt').read_text().strip()}")
            return
        super().leave()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--title", required=True, help="what plays, for the report")
    parser.add_argument("--parts", default="watch,network", type=lambda s: s.split(","))
    parser.add_argument("--minutes", type=float, default=100, help="how long to watch")
    parser.add_argument("--gone", type=int, default=60, help="how many seconds the network is gone each time")
    parser.add_argument("--tell", metavar="COMMAND", help="also runs this, with what somebody has to do as its last argument")
    parser.add_argument("--tv", default=os.environ.get("QUAY_TV"), help="address:port of the TV's sdb")
    parser.add_argument("--port", type=int, default=tv.TV_PORT)
    options = parser.parse_args()
    options.patience = 60
    if not options.tv:
        parser.error("which TV? --tv or QUAY_TV")
    if not options.parts or set(options.parts) - {"watch", "network", "standby"}:
        parser.error("--parts: watch, network, standby")
    tv.forward(options)
    sys.exit(0 if LongRun(options).go() else 1)


if __name__ == "__main__":
    main()
