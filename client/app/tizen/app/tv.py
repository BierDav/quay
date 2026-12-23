#!/usr/bin/env python3
"""Drives a test build of the TV app (-p:QuayTestPort=true) from a computer, over Samsung's sdb. See README.md.

The TV: --tv <address:port>, or the environment variable QUAY_TV. sdb must be on the PATH; "install" also needs Samsung's tizen
command, on the PATH or in TIZEN_CLI, and a TPK that is signed for this TV.
"""
import argparse
import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

APP = "io.github.bierdav.quay"
TV_PORT = 18811


def run(*command):
    done = subprocess.run(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if done.returncode:
        sys.exit(f"{Path(command[0]).name}: {done.stdout.strip()}")
    return done.stdout.strip()


def sdb(options, *command):
    return run("sdb", "-s", options.tv, *command)


def connect(options):
    said = run("sdb", "connect", options.tv)
    if options.tv not in run("sdb", "devices"):
        sys.exit(f"no connection: {said}")


def forward(options):
    connect(options)
    sdb(options, "forward", f"tcp:{options.port}", f"tcp:{TV_PORT}")


def request(options, path, body=None, timeout=150, **query):
    query = {name: value for name, value in query.items() if value is not None}
    url = f"http://127.0.0.1:{options.port}{path}?{urllib.parse.urlencode(query)}"
    req = urllib.request.Request(url, data=body, headers={"X-Quay-Test": "1"}, method="GET" if body is None else "POST")
    # Not through a proxy that the computer may have.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    return opener.open(req, timeout=timeout)


def ask(options, path, body=None, again=True, **query):
    try:
        with request(options, path, body, **query) as answer:
            return answer.read(), answer.headers.get("Quay-Info")
    except urllib.error.HTTPError as e:
        sys.exit(e.read().decode().strip())
    except (urllib.error.URLError, ConnectionError, TimeoutError) as e:
        if again:  # sdb forgets the port when the connection was lost
            forward(options)
            return ask(options, path, body, again=False, **query)
        sys.exit(f"the app does not answer: {e}. Does it run, and is it a test build?")


def install(options):
    connect(options)
    tpk = Path(options.tpk).resolve()
    print(run(os.environ.get("TIZEN_CLI", "tizen"), "install", "-n", tpk.name, "-s", options.tv, "--", str(tpk.parent)))


def picture(options, path, **query):
    png, info = ask(options, path, **query)
    file = Path(options.file).resolve()
    file.write_bytes(png)
    print(file)
    if info:
        print(info)


def show(options, path, **query):
    print(ask(options, path, **query)[0].decode().rstrip())


def start(options):
    connect(options)
    print(sdb(options, "shell", "0", "was_execute", APP))  # it also only shows it when it runs


def stop(options):
    connect(options)
    print(sdb(options, "shell", "0", "was_kill", APP))


def network(options):
    show(options, "/network", body=b"", use=1 if options.how == "through" else 0)


OPENINGS = {"as Quay does": {}, "inexact seek": {"inexact": 1}, "1 s of buffer": {"buffer": 1000}, "both": {"inexact": 1, "buffer": 1000}}


def openings(options):
    times = {name: [] for name in OPENINGS}
    for number in range(options.rounds):
        # Each time in another order: the server and the TV may keep something from one to the next.
        names = list(OPENINGS)
        for name in names[number % 4:] + names[:number % 4]:
            took = json.loads(ask(options, "/opening", body=b"", at=options.at, **OPENINGS[name])[0])
            times[name].append(took["totalMs"])
            print(f"{name}: {took}", flush=True)
    for name, took in times.items():
        print(f"{name}: {sorted(took)[len(took) // 2] / 1000:.1f} s in the middle, {min(took) / 1000:.1f} to {max(took) / 1000:.1f}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tv", default=os.environ.get("QUAY_TV"), help="address:port of the TV's sdb")
    parser.add_argument("--port", type=int, default=TV_PORT, help="port on this computer")
    commands = parser.add_subparsers(dest="command", required=True)

    def command(name, action, help):
        added = commands.add_parser(name, help=help)
        added.set_defaults(action=action)
        return added

    command("connect", connect, "connect to the TV")
    command("forward", forward, "make the app's port reachable here; the others do it when they need it")
    command("install", install, "install a signed TPK over the installed one").add_argument("tpk")
    command("start", start, "start the app")
    command("stop", stop, "stop the app")
    shot = command("shot", lambda o: picture(o, "/shot", width=o.width, video="0" if o.no_video else None), "what the app draws, as a PNG")
    shot.add_argument("file")
    shot.add_argument("--width", type=int, help="smaller, in pixels")
    shot.add_argument("--no-video", action="store_true", help="do not put the video's own picture into it")
    command("video", lambda o: picture(o, "/video"), "the video's picture alone, from the TV's player").add_argument("file")
    command("play", lambda o: show(o, "/play", body=b""), "play the TPK's res/test-video.mp4, behind the page")
    faults = command("faults", lambda o: show(o, "/faults", body=b"", part=o.part, times=o.times), "null accesses on purpose, with tests/Faults in the TPK")
    faults.add_argument("part", type=int)
    faults.add_argument("--times", type=int, default=1)
    key = command("key", lambda o: [show(o, "/key", body=b"", name=n, hold=o.hold) for n in o.names], "press keys of the remote: Up, Down, Enter, Back …")
    key.add_argument("names", nargs="+")
    key.add_argument("--hold", type=int, help="milliseconds")
    text = command("text", lambda o: show(o, "/text", body=(o.text if o.text != "-" else sys.stdin.readline().rstrip("\n")).encode()), "type into the open text field")
    text.add_argument("text", help="- reads it from the standard input")
    log = command("log", lambda o: show(o, "/log", lines=o.lines, previous=1 if o.previous else None), "the last messages")
    log.add_argument("--lines", type=int)
    log.add_argument("--previous", action="store_true", help="of the run before, such as one that crashed")
    way = command("network", network, "from the next start on, let the app and its films go through the test port, which can cut them off (longrun.py)")
    way.add_argument("how", choices=["through", "usual"])
    timed = command("openings", openings, "how long the last film takes to open where Quay did, in four ways; silent, out of sight, after Stop")
    timed.add_argument("--rounds", type=int, default=2)
    timed.add_argument("--at", type=int, help="milliseconds, instead of where Quay went")
    state = command("state", lambda o: show(o, "/state", reset=1 if o.reset else None), "version, times, memory, player, last error")
    state.add_argument("--reset", action="store_true", help="start counting frame times anew afterwards")

    options = parser.parse_args()
    if not options.tv:
        parser.error("which TV? --tv or QUAY_TV")
    options.action(options)


if __name__ == "__main__":
    main()
