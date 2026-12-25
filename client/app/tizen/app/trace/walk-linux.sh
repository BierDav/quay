#!/usr/bin/env bash
# walk-linux.sh <folder with libtvscene.so> <folder with test/ and server/> <out folder> <screens>:<switches>[:DOTNET_NAME=VALUE]...
# The walk of QuaySceneTest with a library that measures itself (patch.py), once for each: into <out>/<name>.trace, for walk.py report.
# As root in a network namespace of its own (sudo unshare -n -m), where TMDB is the test server. HEIGHT: of the frames; without a GPU small
# ones, so that drawing doesn't take the time that the lists need. What a key's handling takes has nothing to do with it.
set -uo pipefail
lib=$(realpath "$1") programs=$(realpath "$2"); mkdir -p "$3"; out=$(realpath "$3"); shift 3
ip link set lo up; hosts=$(mktemp); printf '127.0.0.1 localhost image.tmdb.org\n' > "$hosts"; mount --bind "$hosts" "$(readlink -f /etc/hosts)"
export DOTNET_ROLL_FORWARD=LatestMajor QUAY_PICTURE_LIMIT_MS=2000; failed=0
for what in "$@"; do
  IFS=: read -r screens switches extra <<< "$what"; name=$screens-$switches${extra:+-${extra%%=*}}; work=$(mktemp -d); mkdir "$work/server"
  dotnet "$programs/server/QuayTestServer.dll" "$work/server" many > "$work/server.txt" 2>&1 & server=$!
  for _ in $(seq 150); do [ -s "$work/server/polls.txt" ] && break; sleep 0.1; done
  run() { SSL_CERT_DIR=$work/server/certificates timeout 280 dotnet "$programs/test/QuaySceneTest.dll" "$lib/libtvscene.so" "$1" "$work/data" "${HEIGHT:-360}" "$work/pictures" "$work/server" > "$out/$name-$1.txt" 2>&1; }
  QuayTvScreens=shared run sign-in || { echo "$name: signing in failed"; tail -5 "$out/$name-sign-in.txt"; }
  ( [ -z "$extra" ] || export "${extra?}"; QuayTvScreens=$screens QUAY_SWITCHES=$switches run walk ); code=$?
  echo "$name: exit $code, load $(cut -d' ' -f1 /proc/loadavg)"; [ $code = 0 ] || failed=1
  touch "$work/server/stop"; wait $server; cp "$work/pictures/trace.txt" "$out/$name.trace"; mkdir -p "$out/$name"; cp "$work"/pictures/walk-*.png "$out/$name/"
done
exit $failed
