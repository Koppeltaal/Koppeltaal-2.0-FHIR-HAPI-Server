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

# Share a loopback interface between the app and PostgreSQL. Never inherit a developer's datasource.
export SPRING_DATASOURCE_USERNAME=integration
export SPRING_DATASOURCE_PASSWORD SPRING_DATASOURCE_URL
SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 16)"
db=$(docker run -d -p 127.0.0.1::5432 -p 127.0.0.1::8080 -e POSTGRES_USER=integration \
  -e POSTGRES_PASSWORD="$SPRING_DATASOURCE_PASSWORD" postgres:18-alpine)
SPRING_DATASOURCE_URL="jdbc:postgresql://$(docker port "$db" 5432/tcp)/integration"
base="http://$(docker port "$db" 8080/tcp)"
options=(--network "container:$db" -e SPRING_DATASOURCE_USERNAME -e SPRING_DATASOURCE_PASSWORD
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/integration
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

echo 'Initialize a HAPI 8.2 database'
app=$(docker run -d "${options[@]}" \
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

echo 'Check the target database and apply the upgrade twice'
migrate=(java -cp 'target/resolved-libs/*' scripts/MigrateHapi82.java --apply)
if "${migrate[@]}" other > "$work/target.log" 2>&1; then
  echo 'Migration accepted an unexpected database name' >&2
  exit 1
fi
awk '/Unexpected database/ {found=1} END {exit !found}' "$work/target.log"
"${migrate[@]}" integration
"${migrate[@]}" integration > "$work/repeat.log" 2>&1 || { cat "$work/repeat.log"; exit 1; }
tail -1 "$work/repeat.log"
[[ "$(tail -1 "$work/repeat.log")" == *" 0 SQL statements were executed." ]]
[[ "$(sql "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='hfj_resource_modified'::regclass AND contype='p'")" == *resource_type* ]]
[[ "$(sql "SELECT character_maximum_length FROM information_schema.columns WHERE table_name='hfj_search' AND column_name='search_uuid'")" == 136 ]]

echo 'Run the extension on the migrated database with schema updates disabled'
start_extension staging
wait_for_server fhir/DEFAULT/.well-known/smart-configuration
curl -fsS "$base/fhir/DEFAULT/Patient/migration-test" | jq -e '.id == "migration-test" and .active'
[[ "$(sql "SELECT data_type FROM information_schema.columns WHERE table_name='hfj_res_ver' AND column_name='res_text'")" == text ]]
docker rm -fv "$app" >/dev/null
app=""
echo 'HAPI 8.2 to 9.0 migration passed'
