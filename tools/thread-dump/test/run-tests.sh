#!/bin/bash
cd "$(dirname "$0")" || exit 1
run() {
    mode=$1
    d=$(mktemp -d)
    : > "$d/gc.log"; : > "$d/L"; : > "$d/C"
    python3 fake_game.py "$d/gc.log" "$d/L" "$d/C" "$mode" &
    fp=$!
    sleep 1.5
    GC=$d/gc.log L=$d/L C=$d/C PAT='[f]ake_game.py' N=5 GAP=1 MAXMS=50 bash ../dense-dumps.sh > "$d/out.txt" 2>&1
    rc=$?
    kill "$fp"
    echo "== $mode rc=$rc"
    cat "$d/out.txt"
    rm -rf "$d"
}
run normal
run slow3
run wd2
run ignore
