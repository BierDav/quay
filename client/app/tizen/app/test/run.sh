#!/usr/bin/env bash
# run.sh <linux-x64 | linux-armel> <folder with libtvscene.so> <folder with test/ and server/> <folder for the pictures>
# All parts of QuaySceneTest against QuayTestServer. linux-armel runs in Tizen 9.0's own .NET 6.0.9 under QEMU (/tmp/tizen9 or
# $TIZEN_ROOT, from tools/tizen9-armel/fetch.sh of BierDav/dotktx.compose.tizen); softpipe is slow there, so its frames are smaller.
# QUAY_FROM=<folder with an older version's libtvscene.so>: only an update from it. That version signs in, this one goes on.
# If that version syncs already, it also leaves a library and watch progress that the server has not got, and this one must have
# all of that: first without the server, when the databases are compared row by row, and then with it.
set -uo pipefail
rid=$1 lib=$(realpath "$2") programs=$(realpath "$3"); mkdir -p "$4"; pictures=$(realpath "$4")
work=$(mktemp -d); height=1080
export DOTNET_ROLL_FORWARD=LatestMajor LIBGL_ALWAYS_SOFTWARE=1
if [ "$rid" = linux-armel ]; then
  height=${QUAY_HEIGHT:-360} host=$(realpath artifacts/tizen-host/tools/tizen9-armel/run.sh)
  chmod +x qemu-arm; QEMU=$(realpath tests/Faults/qemu-count.sh); export QEMU # no part may have a memory fault
  run() { timeout 2400 "$host" "${TIZEN_ROOT:-/tmp/tizen9}" "$programs/test/QuaySceneTest.dll" "$lib/libtvscene.so" "$@"; }
else
  # Without a GPU, the pictures for replays take longer than the app has patience for. Under QEMU it gives up on them, as it should.
  export QUAY_PICTURE_LIMIT_MS=2000
  # The TV's .NET, if it is there.
  run() { DOTNET_ROLL_FORWARD=${QUAY_ROLL_FORWARD:-LatestPatch} timeout 300 dotnet "$programs/test/QuaySceneTest.dll" "$lib/libtvscene.so" "$@"; }
fi
mkdir "$work/server"
dotnet "$programs/server/QuayTestServer.dll" "$work/server" > "$work/server.txt" 2>&1 &
trap 'touch "$work/server/stop"; wait' EXIT
for _ in $(seq 100); do [ -s "$work/server/polls.txt" ] && break; sleep 0.1; done
[ -s "$work/server/address.txt" ] || { cat "$work/server.txt"; exit 1; }

failed=0 from=${QUAY_FROM:+$(realpath "$QUAY_FROM")}
part() { # <name> <data folder> [NAME=value]...
  local name=$1 data=$2; shift 2
  ( [ $# = 0 ] || export "$@"; run "$name" "$work/$data" $height "$pictures" "$work/server" ) > "$work/$name.txt" 2>&1 || echo "exit code $?" >> "$work/$name.txt"
  grep -q "^Quay scene test passed: $name" "$work/$name.txt" && ! grep -q "^exit code" "$work/$name.txt"
}
trust="SSL_CERT_DIR=$work/server/certificates"
pages() { # one after the other, with the same data
  part sign-in data "$trust" "lib=${from:-$lib}" "QUAY_OLDER=$from" && part library data "$trust" && part restart data || failed=1
}
finish() {
  for name in "$@"; do echo "== $name"; cut -c1-1500 "$work/$name.txt" 2>/dev/null || echo "did not run"; done
  exit $failed
}
if [ -n "$from" ] && grep -qa powersync_replace_schema "$from/libtvscene.so"; then
  part sign-in data "$trust" "lib=$from" "QUAY_OLDER=$from" && part leave data "$trust" "lib=$from" "QUAY_OLDER=$from" && cp -r "$work/data" "$work/before" &&
    part restart data && { python3 "$(dirname "$0")/compare-databases.py" "$work/before" "$work/data" > "$work/databases.txt" 2>&1 || failed=1; } &&
    part updated data "$trust" || failed=1
  finish sign-in leave restart databases updated
fi
[ -z "$from" ] || { pages; finish sign-in library restart; }
mkdir "$work/website" && echo -n https://example.com > "$work/website/server.txt"
part ask empty & ask=$!
# Before the others sign in: it checks that the server hears nothing.
part untrusted untrusted || failed=1
# Only with the certificates in the app: under QEMU a file that Tizen's root lacks is taken from this computer.
mkdir "$work/no-certificates"
part website website "SSL_CERT_DIR=$work/no-certificates" & website=$!
pages
wait $ask || failed=1
wait $website || failed=1
finish ask untrusted website sign-in library restart
