#!/usr/bin/env bash
# Use only disposable containers. Run after mvn verify and scripts/check-dependencies.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
baseline=hapiproject/hapi:v8.2.0-2@sha256:df3ec210294f711ac0f89780c449ca843a450b5b5ca6c9a09f5f80509d9d07af
starter="$(sed -nE 's/^FROM (hapiproject\/hapi:[^ ]+@sha256:[0-9a-f]{64}) AS hapi$/\1/p' Dockerfile)"
work="$(mktemp -d)"
db=""
app=""
cleanup() {
  if [[ -n "$app" ]]; then
    docker logs --tail 120 "$app" || true
    docker rm -fv "$app" >/dev/null
  fi
  if [[ -n "$db" ]]; then docker rm -fv "$db" >/dev/null; fi
  rm -rf "$work"
}
trap cleanup EXIT

echo 'Build the pinned HAPI CLIs for the disposable database'
baseline_cli=$(docker build -q --target baseline - < e2e/migration.Dockerfile)
target_cli=$(docker build -q --target target - < e2e/migration.Dockerfile)

# The app and both CLIs use the PostgreSQL container's loopback interface.
export SPRING_DATASOURCE_USERNAME=integration
export SPRING_DATASOURCE_PASSWORD SPRING_DATASOURCE_URL
SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 16)"' #@"\$'
db=$(docker run -d -p 127.0.0.1::8080 -e POSTGRES_USER=integration \
  -e POSTGRES_PASSWORD="$SPRING_DATASOURCE_PASSWORD" postgres:18-alpine)
SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/integration
base="http://$(docker port "$db" 8080/tcp)"
options=(--network "container:$db" -e SPRING_DATASOURCE_USERNAME -e SPRING_DATASOURCE_PASSWORD -e SPRING_DATASOURCE_URL
  -e SPRING_DATASOURCE_DRIVERCLASSNAME=org.postgresql.Driver -e JDK_JAVA_OPTIONS=-Xmx2g)

sql() {
  docker exec "$db" psql -XAtq -v ON_ERROR_STOP=1 -U integration -c "$1"
}

wait_for_server() {
  for _ in {1..120}; do
    if curl -fs --max-time 5 "$base/$1" -o /dev/null; then return; fi
    [[ "$(docker inspect -f '{{.State.Running}}' "$app")" == true ]] || break
    sleep 2
  done
  echo "Server did not start" >&2
  return 1
}

start_extension() {
  app=$(docker run -d "${options[@]}" -v "$work/config:/app/config:ro" -v "$work/jars:/app/extra-classes:ro" \
    -e SPRING_CONFIG_LOCATION=file:/app/config/ -e SPRING_PROFILES_ACTIVE="$1" \
    -e FHIR_SERVER_SECURITY_ISSUER=https://issuer.invalid -e CLEANUP_ENABLED=false "$starter")
}

migrate() {
  docker run --rm --network "container:$db" "$1" -u "$2" -n integration -p "$SPRING_DATASOURCE_PASSWORD" \
    > "$work/cli.log" 2>&1 || { tail -30 "$work/cli.log"; exit 1; }
}

check_schema() {
  local psql=(docker exec -i "$db" psql -XAtq -v ON_ERROR_STOP=1 -U integration -d "$1")
  "${psql[@]}" < src/main/resources/nl/koppeltaal/hapi/require-hapi-9.sql
  local valid
  valid=$("${psql[@]}" <<'SQL'
-- A fresh database also has a history row without a version.
SELECT (SELECT count(version) = 765 AND bool_and(success) FROM "FLY_HFJ_MIGRATION")
   -- Fresh and upgraded databases differ in primary key column order.
   AND EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'public.hfj_resource_modified'::regclass
               AND contype = 'p' AND pg_get_constraintdef(oid) IN (
                 'PRIMARY KEY (res_id, res_ver, resource_type)', 'PRIMARY KEY (res_id, resource_type, res_ver)'))
   AND EXISTS (SELECT FROM information_schema.columns WHERE table_schema = 'public'
               AND table_name = 'hfj_search' AND column_name = 'search_uuid' AND character_maximum_length = 136)
   AND NOT EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                   WHERE c.relnamespace = 'public'::regnamespace AND NOT (i.indisvalid AND i.indisready))
   AND NOT EXISTS (SELECT FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND NOT convalidated);
SQL
)
  [[ "$valid" == t ]] || { echo "Incomplete HAPI 9 schema in $1" >&2; exit 1; }
}

expect_startup_refusal() {
  start_extension prd
  for _ in {1..60}; do
    [[ "$(docker inspect -f '{{.State.Running}}' "$app")" == true ]] || break
    sleep 2
  done
  [[ "$(docker inspect -f '{{.State.ExitCode}}' "$app")" != 0 ]]
  docker logs "$app" 2>&1 | awk '/require-hapi-9.sql/ {found=1} END {exit !found}'
  docker rm -fv "$app" >/dev/null
  app=""
}

for _ in {1..60}; do
  if docker exec "$db" pg_isready -q -h 127.0.0.1 -U integration; then break; fi
  sleep 1
done
echo 'Accept the schema initialized by the official 9.0 CLI'
sql 'CREATE DATABASE fresh'
migrate "$target_cli" jdbc:postgresql://127.0.0.1:5432/fresh
check_schema fresh

echo 'Initialize a HAPI 8.2 database with real CLI history'
migrate "$baseline_cli" "$SPRING_DATASOURCE_URL"
[[ "$(sql 'SELECT count(version) FROM "FLY_HFJ_MIGRATION" WHERE success')" == 728 ]]
app=$(docker run -d "${options[@]}" \
  -e SPRING_APPLICATION_JSON='{"spring":{"jpa":{"properties":{"hibernate.hbm2ddl.auto":"none"}}}}' \
  -e SPRING_JPA_PROPERTIES_HIBERNATE_DIALECT=ca.uhn.fhir.jpa.model.dialect.HapiFhirPostgresDialect "$baseline")
wait_for_server fhir/metadata
curl -fsS -X PUT "$base/fhir/Patient/migration-test" -H 'Content-Type: application/fhir+json' \
  -d '{"resourceType":"Patient","id":"migration-test","active":true}' -o /dev/null
docker rm -fv "$app" >/dev/null
app=""
# Reproduce the legacy text column. A Hibernate update on this schema attempts to convert it to oid.
sql 'ALTER TABLE hfj_res_ver ALTER COLUMN res_text TYPE text USING res_text::text'

mkdir "$work/jars" "$work/config"
cp target/kt2-hapi-extension.jar target/extra-libs/*.jar "$work/jars/"
cp docker/config/application-{staging,prd}.yaml "$work/config/"
# Package downloads are covered by smoke.sh. Keep the migration independent of external registries.
sed '/^  implementationguides:/,/^$/d' docker/config/application.yaml > "$work/config/application.yaml"
chmod -R a+rX "$work/jars" "$work/config"

echo 'Check that the production profile refuses the old schema'
expect_startup_refusal

echo 'Migrate the existing database with the official 9.0 CLI'
migrate "$target_cli" "$SPRING_DATASOURCE_URL"
check_schema integration

echo 'Require a second pass with no migration tasks or SQL statements'
migrate "$target_cli" "$SPRING_DATASOURCE_URL"
if [[ "$(<"$work/cli.log")" != *'Completed executing 0 migration tasks: 0 succeeded, 0 failed.'*' 0 SQL statements were executed.'* ]]; then
  tail -30 "$work/cli.log"
  exit 1
fi

echo 'Reject an incomplete schema even when the migration history is complete'
sql 'ALTER TABLE bt2_work_chunk RENAME COLUMN last_heartbeat TO saved_heartbeat'
expect_startup_refusal
sql 'ALTER TABLE bt2_work_chunk RENAME COLUMN saved_heartbeat TO last_heartbeat'

echo 'Run the extension on the migrated database with schema updates disabled'
start_extension staging
wait_for_server fhir/DEFAULT/.well-known/smart-configuration
curl -fsS "$base/fhir/DEFAULT/Patient/migration-test" | jq -e '.id == "migration-test" and .active'
[[ "$(sql "SELECT data_type FROM information_schema.columns WHERE table_name='hfj_res_ver' AND column_name='res_text'")" == text ]]
docker rm -fv "$app" >/dev/null
app=""
echo 'HAPI 8.2 to 9.0 migration passed'
