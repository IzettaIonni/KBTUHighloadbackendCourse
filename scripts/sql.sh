#!/usr/bin/env bash
# Runs one SQL file on the primary and prints how long each statement took.
#   scripts/sql.sh db/indexes.sql      before S1
#   scripts/sql.sh db/partition.sql    before S3
source "$(dirname "$0")/lib.sh"

file=${1:?usage: scripts/sql.sh <file.sql>}
[ -f "$file" ] || die "no such file: $file"
psql_on primary -c '\timing on' -f - < "$file"
