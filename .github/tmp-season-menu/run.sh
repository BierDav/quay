#!/bin/bash
# run.sh cost | class
mkdir -p logs work; here=$PWD
cp=""; for d in $(ls -d "$here"/cp/* | sort -V); do cp="$cp:$d"; done; cp=${cp#:}
grep -m1 "model name" /proc/cpuinfo; nproc
loop() { # log, class, times, limit, names...
  local log=$here/logs/$1; shift
  ( cd work && java -Xmx512m -ea -Dkotlinx.coroutines.test.default_timeout=6m -Dfile.encoding=UTF-8 -Duser.country=US -Duser.language=en -cp "$cp" "$here/Loop.java" "$@" > "$log" 2>&1 )
}
if [ "$1" = cost ]; then
  loop alone.txt quay.ui.shared.TvCostProbe 1 300 ""; echo "== one process"; grep "^COST" logs/alone.txt
  for i in 1 2 3 4; do loop four$i.txt quay.ui.shared.TvCostProbe 1 300 "" & done; wait; echo "== one of four"; grep "^COST" logs/four1.txt
else
  for i in 1 2 3 4; do loop class$i.txt quay.ui.shared.TvWaysTest 1 430 "" & done; wait
  cat logs/class*.txt | grep "^RUN" | sort -k3 | cut -c1-120
  for f in logs/class*.txt; do grep -h "^HANG\|^FAIL\|^PROBE\|^AWAITER" "$f" | cut -c1-300; done
fi
exit 0
