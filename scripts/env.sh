#!/usr/bin/env bash
# PostgreSQL containers of docker-compose.yml.
#   scripts/env.sh up       start the primary (localhost:15432)
#   scripts/env.sh replica  start the streaming replica (localhost:15433) and wait until it has caught up
#   scripts/env.sh status   data size, indexes, partitioning, replicas
#   scripts/env.sh down     stop everything and delete the data volumes
source "$(dirname "$0")/lib.sh"

wait_caught_up() {
    local i lag
    for i in $(seq 600); do
        if [ "$(replicas_streaming)" = 1 ]; then
            lag=$(sql "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn) FROM pg_stat_replication")
            if [ "$lag" = 0 ]; then
                echo "replica is streaming, replay lag 0 bytes"
                return 0
            fi
        fi
        sleep 1
    done
    die "the replica did not catch up, see: docker compose --profile replica logs replica"
}

case "${1:-}" in
    up)
        docker compose up -d primary
        wait_ready primary
        echo "primary is ready on localhost:15432"
        ;;
    replica)
        # pg_basebackup copies the whole primary on the first start, this takes a while on a big data set
        docker compose --profile replica up -d replica
        wait_caught_up
        ;;
    status)
        show_state
        ;;
    down)
        docker compose --profile replica down -v
        ;;
    *)
        echo "usage: $0 up|replica|status|down" >&2
        exit 1
        ;;
esac
