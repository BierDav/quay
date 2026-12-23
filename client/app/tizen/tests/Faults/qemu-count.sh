#!/usr/bin/env bash
# In place of qemu-arm, with the same arguments: also fails, with 99, if the program had a memory fault, of which .NET makes a
# NullReferenceException here but not on a TV. qemu-arm and libcount.so (count.c) are in client/app/tizen.
# The first faults are in the output; app/crash.py <output> <folder with *.dbg> names their places.
here=$(cd "$(dirname "$0")/../.." && pwd) said=$(mktemp)
trap 'rm -f "$said"' EXIT
{ "$here/qemu-arm" -E LD_PRELOAD="$here/libcount.so" "$@" 2>&1 1>&3 3>&- | tee "$said" >&2; code=${PIPESTATUS[0]}; } 3>&1
if [ "$(grep -a '^faults ' "$said" | tail -1)" != "faults counted: 0" ]; then
  echo "memory faults, which would end the app on a TV: $(grep -a '^faults ' "$said" | tail -1 | grep . || echo 'the program did not get to its end')" >&2
  [ "$code" != 0 ] || code=99
fi
exit "$code"
