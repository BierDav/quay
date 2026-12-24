#!/bin/bash
# run.sh <seconds>: the two tests in fresh processes, four at a time as Gradle runs them
end=$(( $(date +%s) + $1 )); mkdir -p logs work; here=$PWD
cp="$here/cp/classes-0"; for d in $(ls -d "$here"/cp/* | sort -V); do cp="$cp:$d"; done
grep -m1 "model name" /proc/cpuinfo; nproc
worker() {
  n=0
  while [ $(date +%s) -lt $end ]; do n=$((n+1)); log=$here/logs/$1-$n.txt
    ( cd work && timeout $(( end - $(date +%s) + 60 )) java -Xmx512m -ea -Dkotlinx.coroutines.test.default_timeout=6m -Dfile.encoding=UTF-8 -Duser.country=US -Duser.language=en \
      -cp "$cp" "$here/Loop.java" quay.ui.shared.TvWaysTest 3 60 "season menu" "menu taller" > "$log" 2>&1 )
  done
}
for w in 1 2 3 4; do worker $w & done; wait
echo "processes $(ls logs | wc -l), runs $(cat logs/* | grep -c '^RUN'), slowest $(cat logs/* | grep '^RUN' | awk '{print $NF}' | sort -n | tail -1) ms, hangs $(cat logs/* | grep -c '^HANG'), fails $(cat logs/* | grep -c '^FAIL')"
for f in $(grep -l "^HANG\|^FAIL" logs/* | head -3); do echo "== $f"; grep -A400 -m1 "^HANG\|^FAIL" "$f" | cut -c1-600; done
exit 0
