#!/usr/bin/env bash
# One stage of the before/after benchmark:
#   1. checks that the database is in the state of the stage (indexes, partitioning, replica);
#   2. records the query plans (results/explain/S<n>.txt);
#   3. starts the application with the settings of the stage (log: results/logs/S<n>_app.log);
#   4. runs Bench against it (results/S<n>.csv, results/results.md);
#   5. records what Postgres saw: top statements, connections and transactions (results/S<n>_db.txt),
#      for S4 also the replication lag once per second (results/S4_lag.csv); stops the application.
#
#   scripts/stage.sh 0|1|2|3|4
#   BENCH_OPTS="-Dbench.runs=1 -Dbench.warmup=2 -Dbench.duration=5" scripts/stage.sh 0     quick try
#   SKIP_BUILD=1 scripts/stage.sh 1                                                          reuse target/*.jar
source "$(dirname "$0")/lib.sh"

n=${1:?usage: scripts/stage.sh 0|1|2|3|4}
replica_url="jdbc:postgresql://localhost:15433/blog"
# every stage keeps the changes of the previous ones and adds one
case "$n" in
    0) want_indexes=0 want_kind=r want_replicas=0 app_args="--blog.db.pool=none"
       description="baseline: primary keys only, a new connection per transaction" ;;
    1) want_indexes=2 want_kind=r want_replicas=0 app_args="--blog.db.pool=none"
       description="+ indexes posts (created_at DESC, id DESC) and comments (post_id, created_at, id)" ;;
    2) want_indexes=2 want_kind=r want_replicas=0 app_args="--blog.db.pool=hikari"
       description="+ HikariCP connection pool, 10 connections" ;;
    3) want_indexes=2 want_kind=p want_replicas=0 app_args="--blog.db.pool=hikari"
       description="+ comments partitioned by HASH (post_id), 8 partitions" ;;
    4) want_indexes=2 want_kind=p want_replicas=1 app_args="--blog.db.pool=hikari --blog.db.replica-url=$replica_url"
       description="+ read-only transactions on the streaming replica" ;;
    *) die "stage must be 0..4" ;;
esac
stage="S$n"

# 1. the database state of the stage
[ "$(sql "SELECT count(*) FROM pg_class WHERE relname = 'posts'")" = 1 ] || die "no schema: scripts/load.sh"
posts=$(sql "SELECT coalesce(max(id), 0) FROM posts")
[ "$posts" -gt 0 ] || die "no data: scripts/load.sh"
indexes=$(indexes_present)
kind=$(comments_kind)
replicas=$(replicas_streaming)
if [ "$indexes" != "$want_indexes" ]; then
    [ "$want_indexes" = 0 ] && die "$stage is measured without secondary indexes: reload with scripts/load.sh"
    die "$stage needs the indexes: scripts/sql.sh db/indexes.sql"
fi
if [ "$kind" != "$want_kind" ]; then
    [ "$want_kind" = p ] && die "$stage needs partitioned comments: scripts/sql.sh db/partition.sql"
    die "$stage is measured on the plain comments table: scripts/load.sh, then scripts/sql.sh db/indexes.sql"
fi
if [ "$replicas" != "$want_replicas" ]; then
    [ "$want_replicas" = 1 ] && die "$stage needs the replica: scripts/env.sh replica"
    die "$stage is measured without the replica: docker compose --profile replica stop replica"
fi
if curl -s -o /dev/null --max-time 2 http://localhost:8080/; then
    die "something already listens on localhost:8080, stop it first"
fi
echo "== $stage: $description"
echo "   posts 1..$posts, secondary indexes $indexes, comments relkind $kind, streaming replicas $replicas"

# 2. query plans
"$ROOT/scripts/explain.sh" "$stage"

# 3. the application
if [ "${SKIP_BUILD:-0}" != 1 ]; then
    ./mvnw -q -DskipTests package
fi
jar=$(ls target/blogplatform-*.jar | grep -v plain | head -1)
mkdir -p "$RESULTS/logs"
app_log="$RESULTS/logs/${stage}_app.log"
# shellcheck disable=SC2086 # app_args is a list of arguments
# fixed heap: the same memory in every stage, and the 8 GB laptop keeps room for Docker and the benchmark JVM
java -Xms512m -Xmx512m -jar "$jar" --spring.profiles.active=pg $app_args > "$app_log" 2>&1 &
app_pid=$!
lag_pid=
cleanup() {
    [ -n "$lag_pid" ] && kill "$lag_pid" 2>/dev/null || true
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
}
trap cleanup EXIT
for i in $(seq 60); do
    kill -0 "$app_pid" 2>/dev/null || { tail -30 "$app_log"; die "the application stopped, log: $app_log"; }
    curl -s -o /dev/null --max-time 2 "http://localhost:8080/posts/1" && break
    [ "$i" = 60 ] && die "the application did not start in 60 s, log: $app_log"
    sleep 1
done
echo "   $(grep -m1 'DB mode' "$app_log")"

# 4. the benchmark; Postgres counters are reset / remembered right before it
sql "SELECT pg_stat_statements_reset()" > /dev/null
if [ "$want_replicas" = 1 ]; then
    psql_on replica -At -c "SELECT pg_stat_statements_reset()" > /dev/null
fi
db_counters="SELECT sessions || ' ' || xact_commit || ' ' || xact_rollback FROM pg_stat_database WHERE datname = 'blog'"
read -r sessions0 commits0 rollbacks0 <<< "$(sql "$db_counters")"
if [ "$want_replicas" = 1 ]; then
    read -r rsessions0 rcommits0 rrollbacks0 <<< "$(psql_on replica -At -c "$db_counters")"
    echo "time,replay_lag_bytes,replay_lag_ms" > "$RESULTS/${stage}_lag.csv"
    (
        while true; do
            sql "SELECT to_char(clock_timestamp(), 'HH24:MI:SS') || ',' || pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)
                        || ',' || coalesce(round(extract(epoch FROM replay_lag) * 1000, 1), 0)
                 FROM pg_stat_replication" >> "$RESULTS/${stage}_lag.csv" || true
            sleep 1
        done
    ) &
    lag_pid=$!
fi

MAVEN_OPTS="-Xmx512m" ./mvnw -q exec:java -Dexec.mainClass=kz.insar.blogplatform.bench.Bench \
    -Dbench.stage="$stage" -Dbench.description="$description" -Dbench.posts="$posts" ${BENCH_OPTS:-}

# 5. what the database saw during the benchmark
read -r sessions1 commits1 rollbacks1 <<< "$(sql "$db_counters")"
statements="SELECT calls, round(total_exec_time::numeric, 1) AS total_ms, round(mean_exec_time::numeric, 3) AS mean_ms,
                   round(max_exec_time::numeric, 1) AS max_ms, rows,
                   shared_blks_hit AS blks_hit, shared_blks_read AS blks_read,
                   round(shared_blk_read_time::numeric, 1) AS read_ms,
                   left(regexp_replace(query, '\s+', ' ', 'g'), 110) AS query
            FROM pg_stat_statements
            WHERE dbid = (SELECT oid FROM pg_database WHERE datname = 'blog') AND query NOT LIKE '%pg_stat%'
            ORDER BY total_exec_time DESC LIMIT 15"
db_report="$RESULTS/${stage}_db.txt"
{
    echo "$stage: $description"
    echo
    echo "primary, during the benchmark incl. warm-ups (S4: incl. the lag sampler, one connection per second):"
    echo "  connections opened: $((sessions1 - sessions0))"
    echo "  transactions committed: $((commits1 - commits0)), rolled back: $((rollbacks1 - rollbacks0))"
    echo
    echo "primary, top statements by total execution time (pg_stat_statements):"
    psql_on primary -c "$statements"
    if [ "$want_replicas" = 1 ]; then
        read -r rsessions1 rcommits1 rrollbacks1 <<< "$(psql_on replica -At -c "$db_counters")"
        echo "replica, during the benchmark incl. warm-ups:"
        echo "  connections opened: $((rsessions1 - rsessions0))"
        echo "  transactions committed: $((rcommits1 - rcommits0)), rolled back: $((rrollbacks1 - rrollbacks0))"
        echo
        echo "replica, top statements by total execution time (pg_stat_statements):"
        psql_on replica -c "$statements"
    fi
} > "$db_report"
echo "database: $db_report"
[ "$want_replicas" = 1 ] && echo "replication lag: $RESULTS/${stage}_lag.csv"
echo "== $stage done"
