#!/bin/bash
# Runs once, when the primary is initialized (docker-entrypoint-initdb.d).
# Creates the user the replica connects with and allows replication connections in pg_hba.conf;
# the replica then copies the primary with pg_basebackup and follows its WAL stream.
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<-'SQL'
    CREATE ROLE replicator WITH REPLICATION LOGIN PASSWORD 'replicator';
SQL

echo "host replication replicator all scram-sha-256" >> "$PGDATA/pg_hba.conf"
