#!/bin/bash
# run.sh cost | class
mkdir -p logs work; here=$PWD
cp=""; for d in $(ls -d "$here"/cp/* | sort -V); do cp="$cp:$d"; done; cp=${cp#:}
grep -m1 "model name" /proc/cpuinfo; nproc
loop() { # log, class, times, limit, names...
  local log=$here/logs/$1; shift
  ( cd work && java -Xmx512m -ea -Dkotlinx.coroutines.test.default_timeout=6m -Dfile.encoding=UTF-8 -Duser.country=US -Duser.language=en -cp "$cp" "$here/Loop.java" "$@" > "$log" 2>&1 )
}
for i in 1 2 3 4; do loop loop$i.txt quay.ui.shared.TvWaysTest 6 430 "season menu" "taller" & done; wait
grep -h "^RUN\|^FAIL\|^HANG\|^DONE" logs/loop*.txt | cut -c1-200
exit 0
