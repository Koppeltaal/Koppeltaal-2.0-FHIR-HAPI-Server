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

echo 'Build the official CLI images for the test baseline and the deployment job'
baseline_cli=$(docker build -f docker/migration/Dockerfile --target baseline -q .)
migration_image=$(docker build -f docker/migration/Dockerfile -q .)

# Share a loopback interface between the app, the migration job and PostgreSQL.
export SPRING_DATASOURCE_USERNAME=integration
export SPRING_DATASOURCE_PASSWORD SPRING_DATASOURCE_URL
SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 16)"' #@"\$'
db=$(docker run -d -p 127.0.0.1::8080 -e POSTGRES_USER=integration \
  -e POSTGRES_PASSWORD="$SPRING_DATASOURCE_PASSWORD" postgres:18-alpine)
SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/integration
base="http://$(docker port "$db" 8080/tcp)"
datasource=(--network "container:$db" -e SPRING_DATASOURCE_USERNAME -e SPRING_DATASOURCE_PASSWORD -e SPRING_DATASOURCE_URL)
options=("${datasource[@]}"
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

initialize() {
  docker run --rm --network "container:$db" --entrypoint java "$1" -jar /hapi-fhir-cli.jar migrate-database \
    -d POSTGRES_9_4 -u "$2" -n integration -p "$SPRING_DATASOURCE_PASSWORD" --no-column-shrink \
    > "$work/init.log" 2>&1 || { tail -30 "$work/init.log"; exit 1; }
}

for _ in {1..60}; do
  if docker exec "$db" pg_isready -q -h 127.0.0.1 -U integration; then break; fi
  sleep 1
done
echo 'Accept the schema initialized by the official 9.0 CLI'
sql 'CREATE DATABASE fresh'
fresh_url=jdbc:postgresql://127.0.0.1:5432/fresh
initialize "$migration_image" "$fresh_url"
docker run --rm "${datasource[@]}" -e SPRING_DATASOURCE_URL="$fresh_url" \
  -e EXPECTED_URL_SHA256="$(printf %s "$fresh_url" | shasum -a 256 | cut -d' ' -f1)" \
  "$migration_image" --check fresh

echo 'Initialize a HAPI 8.2 database with real CLI history'
initialize "$baseline_cli" "$SPRING_DATASOURCE_URL"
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
start_extension prd
for _ in {1..60}; do
  [[ "$(docker inspect -f '{{.State.Running}}' "$app")" == true ]] || break
  sleep 2
done
[[ "$(docker inspect -f '{{.State.ExitCode}}' "$app")" != 0 ]]
docker logs "$app" 2>&1 | awk '/require-hapi-9.sql/ {found=1} END {exit !found}'
docker rm -fv "$app" >/dev/null
app=""

echo 'Reject incorrect targets and missing or incomplete history before running the CLI'
url_hash=$(printf %s "$SPRING_DATASOURCE_URL" | shasum -a 256 | cut -d' ' -f1)
migrate=(docker run --rm "${datasource[@]}" -e EXPECTED_URL_SHA256="$url_hash" "$migration_image")
reject() {
  if "${migrate[@]}" --apply "$@" > "$work/refusal.log" 2>&1; then
    echo "Migration unexpectedly accepted $*" >&2
    exit 1
  fi
  [[ "$(sql "SELECT to_regclass('public.hfj_resource_type') IS NULL")" == t ]]
}
reject other
if docker run --rm "${datasource[@]}" -e EXPECTED_URL_SHA256=wrong "$migration_image" --check integration \
    > "$work/wrong-url.log" 2>&1; then
  echo 'Preflight accepted different deployed and incoming JDBC URLs' >&2
  exit 1
fi
sql 'ALTER TABLE "FLY_HFJ_MIGRATION" RENAME TO saved_history'
reject integration
[[ "$(sql "SELECT to_regclass('public.\"FLY_HFJ_MIGRATION\"') IS NULL")" == t ]]
sql 'ALTER TABLE saved_history RENAME TO "FLY_HFJ_MIGRATION"'
sql "UPDATE \"FLY_HFJ_MIGRATION\" SET version='8.2.0.19990101.1' WHERE version='8.2.0.20250408.1'"
reject integration
sql "UPDATE \"FLY_HFJ_MIGRATION\" SET version='8.2.0.20250408.1' WHERE version='8.2.0.19990101.1'"

echo 'Allow read-only checks with an active client but refuse an offline migration'
docker exec -d -e PGAPPNAME=old-server "$db" psql -U integration -c 'SELECT pg_sleep(60)'
for _ in {1..30}; do
  [[ "$(sql "SELECT count(*) FROM pg_stat_activity WHERE application_name='old-server'")" == 1 ]] && break
  sleep 1
done
[[ "$("${migrate[@]}" --check integration)" == 8.2 ]]
reject integration
[[ "$(sql "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE application_name='old-server'")" == t ]]

echo 'Run the deployment job, including its second CLI pass'
"${migrate[@]}" --apply integration
[[ "$(sql 'SELECT count(version) FROM "FLY_HFJ_MIGRATION" WHERE success')" == 765 ]]
[[ "$(sql "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='hfj_resource_modified'::regclass AND contype='p'")" == *resource_type* ]]
[[ "$(sql "SELECT character_maximum_length FROM information_schema.columns WHERE table_name='hfj_search' AND column_name='search_uuid'")" == 136 ]]
echo 'Accept a completed upgrade and refuse a damaged schema even with complete history'
[[ "$("${migrate[@]}" --check integration)" == 9.0 ]]
"${migrate[@]}" --apply integration
sql 'ALTER TABLE bt2_work_chunk RENAME COLUMN last_heartbeat TO saved_heartbeat'
if "${migrate[@]}" --check integration > "$work/damaged.log" 2>&1; then
  echo 'Migration accepted an incomplete schema' >&2
  exit 1
fi
sql 'ALTER TABLE bt2_work_chunk RENAME COLUMN saved_heartbeat TO last_heartbeat'

echo 'Run the extension on the migrated database with schema updates disabled'
start_extension staging
wait_for_server fhir/DEFAULT/.well-known/smart-configuration
curl -fsS "$base/fhir/DEFAULT/Patient/migration-test" | jq -e '.id == "migration-test" and .active'
[[ "$(sql "SELECT data_type FROM information_schema.columns WHERE table_name='hfj_res_ver' AND column_name='res_text'")" == text ]]
docker rm -fv "$app" >/dev/null
app=""
echo 'HAPI 8.2 to 9.0 migration passed'
