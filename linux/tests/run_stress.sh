#!/bin/bash
# Runs the OfflineStore stress test over a seed range.
# usage: ./run_stress.sh <binary> <first-seed> <last-seed> <ops> <rounds> <log>
set -u
bin=${1:?usage: run_stress.sh <binary> <first-seed> <last-seed> <ops> <rounds> <log>}
first=$2
last=$3
ops=$4
rounds=$5
log=$6
if [[ "$bin" == */* ]]; then
    run=$bin
else
    run=./$bin
fi
: > "$log"
fails=0
for s in $(seq "$first" "$last"); do
    "$run" "$s" "$ops" "$rounds" >> "$log" 2>&1
    status=$?
    if [ "$status" -ne 0 ]; then
        echo "FAIL seed=$s exit=$status" >> "$log"
        fails=$((fails + 1))
    fi
done
echo "done: $((last - first + 1)) seeds, $fails failure(s), log=$log"
exit $((fails > 0))
