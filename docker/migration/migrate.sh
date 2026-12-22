#!/usr/bin/env bash
# The CLI can mark every task successful on a database without migration history (HAPI #8027).
set -euo pipefail

fail() { echo "$*" >&2; exit 1; }
[[ $# == 2 && ( $1 == --check || $1 == --apply ) ]] || fail 'Usage: migrate.sh --check|--apply <expected-database>'
url_hash=$(printf %s "${SPRING_DATASOURCE_URL:?}" | sha256sum | cut -d' ' -f1)
[[ $url_hash == "${EXPECTED_URL_SHA256:?}" ]] || fail 'Deployed and incoming JDBC URLs differ'
[[ $SPRING_DATASOURCE_URL =~ ^jdbc:postgresql://([a-zA-Z0-9.-]+):([0-9]+)/([a-zA-Z0-9_]+)$ ]] || fail 'Expected a single PostgreSQL host, port and database'
export PGHOST="${BASH_REMATCH[1]}" PGPORT="${BASH_REMATCH[2]}" PGDATABASE="${BASH_REMATCH[3]}"
[[ $PGDATABASE == "$2" ]] || fail 'Unexpected database'
export PGUSER="${SPRING_DATASOURCE_USERNAME:?}" PGCONNECT_TIMEOUT=15 PGSSLMODE=require
if [[ $PGHOST == 127.0.0.1 ]]; then PGSSLMODE=disable; fi
sql() {
  PGPASSWORD="${SPRING_DATASOURCE_PASSWORD:?}" PGOPTIONS='-c default_transaction_read_only=on' \
    psql -XAtqw -v ON_ERROR_STOP=1 "$@"
}

# SHA-256 of one successful version per line, sorted in C order, including the final LF.
history82=62c7c90ed7bbd1fb4b71d66ed7ba0e8094b897fb83b2e41b5622a89209cf6793
history90=93698a591fd8f031cfe395558e3a4206f19699aff3d735ee307e7ce609130853
history() {
  sql <<'SQL'
SELECT encode(sha256(convert_to(string_agg(version || chr(10), '' ORDER BY version COLLATE "C"), 'UTF8')), 'hex')
FROM public."FLY_HFJ_MIGRATION"
HAVING bool_and(success) AND current_schema() = 'public'
   AND to_regclass('public.hfj_resource') IS NOT NULL
   AND to_regclass('public.hfj_res_ver') IS NOT NULL
   AND to_regclass('public.bt2_work_chunk') IS NOT NULL
   AND to_regclass('public.hfj_resource_modified') IS NOT NULL;
SQL
}

verify_schema() {
  sql -f /require-hapi-9.sql
  local valid
  valid=$(sql <<'SQL'
-- The initial schema and the upgrade have different primary key column orders.
SELECT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'public.hfj_resource_modified'::regclass
               AND contype = 'p' AND pg_get_constraintdef(oid) IN (
                 'PRIMARY KEY (res_id, res_ver, resource_type)', 'PRIMARY KEY (res_id, resource_type, res_ver)'))
   AND EXISTS (SELECT FROM information_schema.columns WHERE table_schema = 'public'
               AND table_name = 'hfj_search' AND column_name = 'search_uuid' AND character_maximum_length = 136)
   AND NOT EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                   WHERE c.relnamespace = 'public'::regnamespace AND NOT (i.indisvalid AND i.indisready))
   AND NOT EXISTS (SELECT FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND NOT convalidated);
SQL
)
  [[ $valid == t ]] || fail 'Incomplete HAPI 9 schema'
}

# Supply quoted launcher arguments privately, including passwords with spaces or punctuation.
cli() {
  local arg
  for arg in -Xmx1g -jar /hapi-fhir-cli.jar migrate-database -d POSTGRES_9_4 --no-column-shrink \
    -u "$SPRING_DATASOURCE_URL?sslmode=$PGSSLMODE" -n "$PGUSER" -p "$SPRING_DATASOURCE_PASSWORD"; do
    [[ $arg != *$'\n'* && $arg != *$'\r'* ]] || fail 'Unexpected line break in CLI argument'
    arg=${arg//\\/\\\\}
    printf '"%s"\n' "${arg//\"/\\\"}"
  done | java @/dev/stdin
}

current=$(history)
if [[ $current == "$history90" ]]; then
  verify_schema
  echo '9.0'
  exit 0
fi
[[ $current == "$history82" ]] || fail 'Expected verified HAPI 8.2 or 9.0 history. Investigate before retrying.'
if [[ $1 == --check ]]; then
  echo '8.2'
  exit 0
fi
[[ $(sql -c "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()
             AND pid <> pg_backend_pid() AND (backend_type IS NULL OR backend_type = 'client backend')") == 0 ]] ||
  fail 'Other database clients are still connected'

cli
[[ $(history) == "$history90" ]] || fail 'Incomplete migration history after upgrade'
verify_schema
repeat=$(cli)
echo "$repeat"
[[ $repeat == *'Completed executing 0 migration tasks: 0 succeeded, 0 failed.'*' 0 SQL statements were executed.'* ]] ||
  fail 'Expected no changes on the second CLI run'
