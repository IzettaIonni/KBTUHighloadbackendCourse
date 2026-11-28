#!/usr/bin/env bash
# What one database connection costs, without the application: pgbench runs "SELECT 1" for 10 s,
# once reusing its connections and once (-C) opening a new connection for every transaction, like blog.db.pool=none.
#   - inside the primary container: the cost in Postgres itself (TCP, new backend process, SCRAM login);
#   - from the host through the published port 15432, like the application: plus Docker's port forwarding.
#     Needs pgbench on the host (e.g. Postgres.app); skipped otherwise.
# Output: results/connections.txt
source "$(dirname "$0")/lib.sh"

mkdir -p "$RESULTS"
out="$RESULTS/connections.txt"
script="SELECT 1;"

measure() {   # where, clients, mode ("" or -C), pgbench command...
    local where=$1 clients=$2 mode=$3
    shift 3
    local label="reused connections"
    [ -z "$mode" ] || label="new connection per tx"
    printf "%-9s %2s clients  %-22s " "$where" "$clients" "$label"
    "$@" -n $mode -c "$clients" -j 4 -T 10 2>/dev/null \
        | grep -E "latency average|^tps" | sed 's/ (.*)//' | tr '\n' ' '
    echo
}

{
    echo "pgbench, SELECT 1, 10 s per line ($(date '+%Y-%m-%d %H:%M'))"
    for mode in "" -C; do
        for clients in 1 16; do
            measure container "$clients" "$mode" docker compose --profile replica exec -T -e PGPASSWORD=postgres primary \
                sh -c "echo '$script' > /tmp/one.sql && pgbench -h 127.0.0.1 -U postgres -f /tmp/one.sql blog \"\$@\"" pgbench
        done
    done
    host_pgbench=$(command -v pgbench || ls /Applications/Postgres.app/Contents/Versions/latest/bin/pgbench 2>/dev/null || true)
    if [ -n "$host_pgbench" ]; then
        echo "$script" > "$RESULTS/.one.sql"
        for mode in "" -C; do
            for clients in 1 16; do
                measure host "$clients" "$mode" env PGPASSWORD=postgres "$host_pgbench" -h localhost -p 15432 -U postgres \
                    -f "$RESULTS/.one.sql" blog
            done
        done
        rm -f "$RESULTS/.one.sql"
    else
        echo "host: no pgbench on the host, skipped"
    fi
} | tee "$out"
