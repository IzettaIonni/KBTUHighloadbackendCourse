#!/usr/bin/env bash
# Query plans of the current database state: EXPLAIN (ANALYZE, BUFFERS) of every repository query (db/explain.sql).
# scripts/stage.sh calls it before each stage; can be run alone.
#   scripts/explain.sh <label>      writes results/explain/<label>.txt
source "$(dirname "$0")/lib.sh"

label=${1:?usage: scripts/explain.sh <label>}
mkdir -p "$RESULTS/explain"
out="$RESULTS/explain/$label.txt"
psql_on primary -q < db/explain.sql > "$out"
echo "plans: $out"
