#!/usr/bin/env bash
# Recreate an empty database and apply all migrations. Usage: PGHOST=.. PGPORT=.. PGUSER=.. ./reset_db.sh [dbname]
set -euo pipefail
DB="${1:-wallet}"
cd "$(dirname "$0")/.."
psql -d postgres -q -c "DROP DATABASE IF EXISTS $DB WITH (FORCE)" -c "CREATE DATABASE $DB"
for f in src/main/resources/db/migration/V*.sql; do psql -d "$DB" -q -v ON_ERROR_STOP=1 -f "$f"; done
