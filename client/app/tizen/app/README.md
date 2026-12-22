# Quay for Samsung TVs

A TPK for Tizen 9.0 TVs. It is **an early version**: signing in, profiles, Quay's pages and its player are there, but the library stays
empty, so there is nothing to play yet ([why](../../../../docs/tizen-dotnet.md#next-steps)). It has not run on a TV, only in Tizen
9.0's own .NET under QEMU, and the player only with a fake one in place of the TV's.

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
