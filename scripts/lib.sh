# Helpers shared by the SIS #3 scripts (sourced, not run). Works with the bash 3.2 of macOS.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
RESULTS="$ROOT/results"

die() {
    echo "error: $*" >&2
    exit 1
}

# psql inside a container (primary or replica), database blog; stdin is passed through (-T)
psql_on() {
    local service=$1
    shift
    docker compose --profile replica exec -T "$service" psql -X -U postgres -d blog -v ON_ERROR_STOP=1 "$@"
}

# one value from the primary
sql() {
    psql_on primary -At -c "$1"
}

# over TCP: during the first start the image runs a temporary server for the init scripts on the socket only
wait_ready() {
    local service=$1 i
    for i in $(seq 60); do
        if docker compose --profile replica exec -T "$service" pg_isready -h 127.0.0.1 -U postgres -d blog -q 2>/dev/null; then
            return 0
        fi
        sleep 1
    done
    die "$service did not start, see: docker compose logs $service"
}

# what the stages differ in: secondary indexes, plain or partitioned comments, a streaming replica
indexes_present() {
    sql "SELECT count(*) FROM pg_indexes WHERE indexname IN ('posts_feed_idx', 'comments_post_idx')"
}

comments_kind() {
    sql "SELECT relkind FROM pg_class WHERE relname = 'comments' AND relnamespace = 'public'::regnamespace"
}

replicas_streaming() {
    sql "SELECT count(*) FROM pg_stat_replication WHERE state = 'streaming'"
}

show_state() {
    psql_on primary -c "SELECT (SELECT count(*) FROM posts) AS posts, (SELECT count(*) FROM comments) AS comments,
                               (SELECT count(*) FROM likes) AS likes,
                               pg_size_pretty(pg_database_size('blog')) AS size"
    echo "secondary indexes: $(indexes_present) of 2 (db/indexes.sql)"
    echo "comments: $(comments_kind) (r = plain table, p = partitioned, db/partition.sql)"
    echo "streaming replicas: $(replicas_streaming)"
}
