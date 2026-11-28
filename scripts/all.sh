#!/usr/bin/env bash
# The whole before/after benchmark from scratch, about an hour with the default data set:
# a fresh database, test data, then S0..S4 in order, each stage adding one change to the previous one.
#   scripts/all.sh [posts] [comments] [likes]      default 1000000 5000000 2000000
# Everything is written to results/ (load, index and partitioning timings in results/setup.txt).
source "$(dirname "$0")/lib.sh"

[ ! -e "$RESULTS" ] || die "results/ exists: it would mix with the new run, move or delete it first"
mkdir -p "$RESULTS"
setup="$RESULTS/setup.txt"

scripts/env.sh down
scripts/env.sh up
{ echo "== scripts/load.sh $*"; scripts/load.sh "$@"; } 2>&1 | tee -a "$setup"
./mvnw -q -DskipTests package
export SKIP_BUILD=1

scripts/stage.sh 0
{ echo "== scripts/sql.sh db/indexes.sql"; scripts/sql.sh db/indexes.sql; } 2>&1 | tee -a "$setup"
scripts/stage.sh 1
scripts/stage.sh 2
{ echo "== scripts/sql.sh db/partition.sql"; scripts/sql.sh db/partition.sql; } 2>&1 | tee -a "$setup"
scripts/stage.sh 3
{ echo "== scripts/env.sh replica"; time scripts/env.sh replica; } 2>&1 | tee -a "$setup"
scripts/stage.sh 4
{ echo "== final state"; scripts/env.sh status; } 2>&1 | tee -a "$setup"
echo "done: $RESULTS/results.md"
