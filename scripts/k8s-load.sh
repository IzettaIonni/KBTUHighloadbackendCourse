#!/usr/bin/env bash
# Test data of SIS #3 (db/load.sql) into the Postgres of the cluster. The schema with the indexes and the SIS #4
# tables was created on the first start of the pod (ConfigMap pg-init).
#   scripts/k8s-load.sh [posts] [comments] [likes]      default 1000000 5000000 2000000
source "$(dirname "$0")/k8s-lib.sh"

posts=${1:-1000000}
comments=${2:-5000000}
likes=${3:-2000000}

echo "loading $posts posts, $comments comments, $likes likes into postgres-0"
psql_k8s -q -c "TRUNCATE outbox, processed_events, idempotency_keys, likes, comments, posts RESTART IDENTITY CASCADE"
psql_k8s -q -v posts="$posts" -v comments="$comments" -v likes="$likes" < db/load.sql
psql_k8s -c "SELECT (SELECT count(*) FROM posts) AS posts, (SELECT count(*) FROM comments) AS comments,
                    (SELECT count(*) FROM likes) AS likes, pg_size_pretty(pg_database_size('blog')) AS size"
