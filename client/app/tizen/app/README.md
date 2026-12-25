# Quay for Samsung TVs

A TPK for Tizen 9.0 TVs. It is **an early version**: it signs in, syncs each profile's library and watch progress, and has Quay's pages
and its player. 0.4.0 has run on one Samsung TV of 2024: a person saw Home and a film with picture and sound, and the same library with a
test port passed the checks in [tizen-dotnet.md](../../../../docs/tizen-dotnet.md#the-player-on-a-tv). 0.3.0 ended there at random.

| Folder | |
|---|---|
| `scene/` | Quay's screens as a scene for the TV host (Kotlin) |
| `library/` | `libtvscene.so`: the scene, compiled ahead of time, behind the C functions of `tvscene.h` |
| `host/` | the C# app on the TV's .NET 6: window, remote, player; building it makes the TPK |
| `test/` | the library in a process like the TV's, against a fake server |

The host's own code, the tests' GL and the tool chain for the TV's processor come from BierDav/dotktx.compose.tizen at a fixed commit
(`eng/fetch-ports.py`). `.github/workflows/tizen-app.yml` builds and tests all of it.

## Install

The published TPK has no server's address and asks for one, which you type with the TV's keyboard. To build in your server's address
instead, on x64 Linux with Nix:

```
client/app/tizen/app/build.sh https://quay.example.com
```

This writes `Quay.tpk`. Don't commit it, and don't build it in CI: the repository's logs and files are public. To install it, see
[tv-probe.md](https://github.com/BierDav/dotktx.compose.tizen/blob/clr/probe/docs/tv-probe.md#install-with-apps2samsung), with this
file in place of `TvProbe.tpk`.

When something goes wrong, the app says so on the screen and offers to open again or to leave. It also writes to the TV's log: `sdb dlog QuayTv:I '*:S'`. The log has no names,
addresses or codes.

## Test

```
eng/fetch-ports.py && eng/fetch-ports.py --app && eng/generate-sources.sh
dotnet publish app/library -c Release -r linux-x64 -o lib -p:SkikoDir=$PWD/artifacts/skiko/linux-x64 -p:QuayOnlyAvailablePackages=true
dotnet build app/test -c Release -o out-test/test && dotnet build app/test/Server -c Release -o out-test/server
app/test/run.sh linux-x64 lib out-test pictures
```

## Look at it on a TV

A TV shows no screen and no log to a computer, so a test build brings a port for that. `-p:QuayTestPort=true` compiles in `host/TestPort`;
without it nothing of it is in the TPK, and `check-tpk.sh` refuses one that has it. The port is on 127.0.0.1 of the TV only, is reached
through Samsung's `sdb`, and answers no web page. **Never publish a test build**: whoever reaches the port sees the screen and has the remote.

```
host/TestPort/native/build.sh testport                        # libtestport.so, writes down where a crash happened
dotnet build host/Quay.csproj -c Release -p:QuayTestPort=true -p:TestPortDir=$PWD/testport
export QUAY_TV=<address:port of the TV's sdb>
./tv.py install Quay.tpk                                      # signed for this TV
./tv.py start && ./tv.py shot screen.png && ./tv.py state
./tv.py key Down Enter && ./tv.py text "some words"
./tv.py log --previous --lines 20000 > log.txt && ./crash.py log.txt <folder with libtvscene.so.dbg>
```

`playback.py` checks playback, pause, seeking and docking in about a minute and a half. Playing saves the position.
Choose a film longer than ten minutes with time left, preferably the first under "Continue watching". Check the picture
before the second command. The name labels the report. The focused button determines which title plays.

```
./playback.py result --open Down,Enter                        # from Home; look at result/0-title.png
./playback.py result --title "Its name"
```

The test needs two distinct frames from the TV's player, a still picture on pause and a clear area where the video goes.
An unavailable check gives a nonzero exit status. Some TVs do not support raw video and give no frames: the checks of
pictures are then "unknown", the others still count, and only the panel shows whether there is a video. The combined picture places a player frame under the app's drawing.
They are captured separately. Only looking at the panel can confirm what the TV actually displays.

The script records the first observed position in `began-at.txt` and tries to return there even after Ctrl+C. The report
gives the position just before Stop. A lost connection or a crash can leave playback or saved progress changed.
Check the title again in that case. Keep the report, pictures and diagnostic logs private.

`longrun.py` plays a title for hours and writes a line a minute: position, stalls, errors, memory, processor. It stops at the first key of
the remote that it did not press itself, and leaves the title where it was. It can also take the network away for a minute, twice: once
nothing arrives any more, once every connection fails. That is only the app's own network, which then goes through the test port
(`host/TestPort/TestNetwork.cs`); the TV keeps its connection. Standby needs somebody with the remote, the rest nobody.

```
./playback.py night --open Down,Enter && ./longrun.py night --title "Its name" --parts watch --minutes 100
./tv.py network through && ./tv.py stop && ./tv.py start      # then open the title again
./longrun.py gone --title "Its name" --parts network && ./tv.py network usual
./longrun.py standby --title "Its name" --parts standby       # says when to switch the TV off and on
```

`formats.py` plays short clips that need no server and no title: HEVC with E-AC-3 and with AC-3 in 5.1, HDR10 in 1080p and 4K, and one that
is in HEVC and H.264 at once, over a line that gets slow, so that the player has to change between them. It says what somebody in front of
the TV should see and hear. `clips/make.sh` makes the clips on a Mac, with the packaging code of Quay's server; the build takes them from
`$TestPortDir/clips`. For any film, `state` and `log` tell which formats its playlist names.

```
clips/make.sh /tmp/clips <checkout of Quay's main> && cp -R /tmp/clips/clips testport/      # before the test build
./formats.py formats
```

`tv.py openings` tells where the time from OK to the picture goes. After Stop, it opens the last film again in a player of its own, silent
and out of sight, eight times in about two minutes: as Quay does it, with an inexact seek, with less to load first, and with both.
