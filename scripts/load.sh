#!/usr/bin/env bash
# Fresh schema (db/schema.sql, primary keys only) and test data (db/load.sql) on the primary.
# Everything that was there is dropped, including indexes and partitions: the database is in the state of S0.
#   scripts/load.sh [posts] [comments] [likes]      default 1000000 5000000 2000000
source "$(dirname "$0")/lib.sh"

posts=${1:-1000000}
comments=${2:-5000000}
likes=${3:-2000000}

[ "$(replicas_streaming)" = 0 ] || die "a replica is running; S0..S3 are measured without it: scripts/env.sh down && scripts/env.sh up"

echo "loading $posts posts, $comments comments, $likes likes"
psql_on primary -q -c "DROP TABLE IF EXISTS idempotency_keys, likes, comments, posts CASCADE"
psql_on primary -q < db/schema.sql
psql_on primary -q -v posts="$posts" -v comments="$comments" -v likes="$likes" < db/load.sql
show_state
