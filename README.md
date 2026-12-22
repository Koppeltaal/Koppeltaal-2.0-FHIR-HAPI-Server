# Koppeltaal 2.0 FHIR server

The Koppeltaal extension for the unmodified [HAPI FHIR JPA starter](https://github.com/hapifhir/hapi-fhir-jpaserver-starter). This repository holds only Koppeltaal code and configuration:

- **Code:** `src/main/java/nl/koppeltaal/hapi` is one jar. The starter loads it from `/app/extra-classes` through the Spring Boot auto-configuration `KoppeltaalAutoConfiguration`.
- **Configuration:** `docker/config/` holds the configuration; the image restricts Spring to it (`SPRING_CONFIG_LOCATION`).
- **Image:** the `Dockerfile` copies the starter's WAR out of the pinned `hapiproject/hapi` image onto our own distroless Java base image.

## Build and test

Use JDK 17 and Maven 3.9 or newer.

```bash
scripts/install-starter.sh   # the starter's classes for the tests, and target/starter-war-lib.txt; run it again after mvn clean
mvn verify
scripts/check-dependencies.sh
./e2e/migration.sh           # migrates a disposable 8.2 PostgreSQL database twice and reads an existing Patient
./e2e/smoke.sh               # builds the image and checks both a fresh install and a restart
```

`ServerWiringContractTest` pins the server's wiring in `src/test/resources/contract`. When a change to the wiring is intended, regenerate the snapshots with `mvn test -Dtest=ServerWiringContractTest -Dcontract.update=true` and review their diff.

## Run locally

- **From Maven, for development:** `mvn spring-boot:run` starts the starter's `Application` with this extension and `docker/config/`, without building an image. It needs JDK 17 and the starter classes from `scripts/install-starter.sh`. It connects to the datasource in `docker/config/application.yaml` (`127.0.0.1:5432/hapi_fhir_server_dev`); override that with environment variables such as `SPRING_DATASOURCE_URL` and `SPRING_DATASOURCE_USERNAME`. Spring Boot's overlays in the working directory, such as `config/application.yaml`, apply on top. `SPRING_CONFIG_LOCATION`, or a `spring.config.location` system property such as one in `JAVA_TOOL_OPTIONS`, replaces all of these locations. Security is off in that configuration; `FHIR_SERVER_SECURITY_ENABLED=true` switches the token checks on. For a debugger, add `-Dspring-boot.run.jvmArguments="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=5005"`.
- **In Docker:** `docker compose up --build` starts the image with a Postgres container on host port 5432. That container has no volume, so `docker compose down` discards its data.

The FHIR base is `http://localhost:8080/fhir/DEFAULT` in both cases.

## Runtime settings

- **JVM options:** the image sets `JDK_JAVA_OPTIONS` (heap, GC log, heap dump). Setting `JDK_JAVA_OPTIONS` in an environment replaces all of them. `JAVA_TOOL_OPTIONS` adds flags; for a flag that both set, `JDK_JAVA_OPTIONS` wins.
- **Replaced starter settings:** Koppeltaal replaces four starter features with its own, each under its own key. `koppeltaal.cascading-deletes` replaces `hapi.fhir.allow_cascading_deletes`, `koppeltaal.cors` replaces `hapi.fhir.cors`, `koppeltaal.repository-validation` replaces `hapi.fhir.enable_repository_validating_interceptor`, and `koppeltaal.implementationguides` replaces `hapi.fhir.implementationguides`, with the same keys per guide, installed in configuration order. The starter keys must not be set anywhere: the server refuses to start when a configuration file, an environment variable, `SPRING_APPLICATION_JSON`, a system property or a command-line argument sets one, whatever its value, and names each setting with where it comes from. `koppeltaal.cascading-deletes.enabled` takes the same values as the starter's switch (`true`, `on`, `yes`, `1`). An environment therefore sets `KOPPELTAAL_IMPLEMENTATIONGUIDES_KT2_VERSION`, not `HAPI_FHIR_IMPLEMENTATIONGUIDES_KT2_VERSION`.
- **Extension guards:** the server starts only with an active extension. Without the jar, the import of `nl/koppeltaal/hapi/extension.yaml` in `docker/config/application.yaml` fails. With the jar, `KoppeltaalActivationGuard` refuses a switched-off or excluded `KoppeltaalAutoConfiguration` before the application context starts. The `KoppeltaalExtensionPresent` marker in `hapi.fhir.custom-interceptor-classes` is a third check; an override of that list replaces it, so keep the marker in it.

### Guide installation on restart

With `STORE_AND_INSTALL` and `fetchDependencies: true`, an uncached guide version installs its
dependencies. On restart the same version replays only the primary guide (KOP-770). HAPI can
cache a package before installation finishes. If initial installation fails, check dependency
installation before reopening traffic. For a failed bootstrap, start again on an empty database.

## Migrate an existing PostgreSQL database from HAPI 8.2 to 9.0

Use the [HAPI upgrade guide](https://hapifhir.io/hapi-fhir/docs/server_jpa/upgrading.html)
and its `migrate-database` command. The [migration image](docker/migration/Dockerfile)
contains the official [HAPI 9.0.0 CLI](https://github.com/hapifhir/hapi-fhir/releases/tag/v9.0.0).
It runs separately from the server, once per database upgrade. The command uses
`-d POSTGRES_9_4` (HAPI's driver name for PostgreSQL), `--no-column-shrink` and the default
selection of tasks. It does not skip version IDs or opt into heavyweight migrations.

The [9.0.0-1 starter](https://github.com/hapifhir/hapi-fhir-jpaserver-starter/blob/f92bae7270959181d4a9cb04b997a9bf7d7d02fc/src/main/resources/application.yaml#L136-L138)
defaults to Hibernate schema updates. We set `hibernate.hbm2ddl.auto=none` for staging and
production because Hibernate attempted a `text` to `oid` conversion of legacy payloads and
large index builds. Both profiles check required columns before JPA starts.

### Release steps

1. **Merge and build.** The GitHub mirror sends `master` to GitLab. [Auto DevOps](.gitlab-ci.yml)
   builds the server and CLI images for that commit. Staging and production each require a
   manual start. Confirm the pipeline shows a blocking `staging` job and `production_manual`.
   Cancel any older pending releases. Do not deploy an older pipeline over the new schema.
2. **Prepare staging.** Rehearse on a restricted restore. Record the deployed image and verify
   a fresh, restorable backup or recovery point for this environment. Arrange a maintenance
   window, drain traffic and pause external writers. Check queued subscriptions and Batch2 work.
   The manual confirmation records the operator's decision. The pipeline does not create a backup.
3. **Start `staging`.** The [deployment script](.gitlab/migrate.sh) runs a read-only Kubernetes
   Job against the existing application's secret. It checks the environment, database name, JDBC
   URL against the incoming release, and the exact set of successful HAPI migration versions.
   Missing, failed or unexpected history stops the release before scaling down.
4. **Migrate offline.** For the known 8.2 baseline the script scales HAPI to zero and waits for
   the pods to exit. A separate Job refuses other connected clients, runs the CLI and verifies the
   resulting history, required columns, primary key, search UUID width, indexes and constraints.
   Expect 37 successful tasks and 32 SQL statements on the rehearsed baseline. A second CLI pass
   must execute zero tasks and zero SQL statements. An already verified 9.0 database skips the
   scale-down and migration. Ordinary pod restarts never run a database upgrade.
5. **Validate staging.** On success the normal GitLab Auto Deploy script rolls out HAPI with
   `Recreate`. Check health, warm up metadata, compare resource, version and large-object counts,
   and check legacy payload references. Exercise authenticated traffic, guide installation,
   audit, cleanup on synthetic records, isolated notifications, Batch2 and the ValueSets clients
   use. Restart once to confirm that only the primary guide is reinstalled. Readiness alone
   does not cover these checks.
6. **Promote the same commit.** After staging passes, repeat the backup, traffic and writer
   checks for production. Start `production_manual` and verify production before reopening traffic.

The upgrade jobs target the existing GitLab environments with one HAPI Deployment per namespace.
They require access to Jobs, pods, logs and Deployment scaling. The deployed and incoming
`SPRING_DATASOURCE_URL` must match and use `jdbc:postgresql://host:port/database`. Keep
`K8S_SECRET_SPRING_PROFILES_ACTIVE` set to `staging` or `prd` as appropriate.
The [built-in DB_MIGRATE hook](https://gitlab.com/gitlab-org/cluster-integration/auto-deploy-image/-/blob/v2.143.0/assets/auto-deploy-app/templates/db-migrate-hook.yaml#L1-27)
uses a shell in the application image and runs before the old pods stop. Leave it unset.

### Failure and recovery

The CLI can record successful migrations on an existing schema without running the required
DDL ([HAPI #8027](https://github.com/hapifhir/hapi-fhir/issues/8027)). Never populate missing
history by hand. Compare a restricted copy against the expected baseline and investigate any
partial migration. The [CLI job](docker/migration/migrate.sh) checks both history and physical schema.

After scale-down, a failed migration leaves HAPI stopped. Keep traffic paused. Inspect the Job
and database before retrying. Individual tasks can commit before a later failure. Automatic Helm
rollback is disabled for these deployments because it cannot reverse the schema. If rollback
is required, stop the new service, restore the affected database to the recorded recovery point
and deploy the matching previous image. Reconcile any later writes before reopening traffic.
Avoid restoring unrelated databases in a shared instance.

## Initialize a new, empty PostgreSQL database

The upgrade jobs require an existing release and migration history. Provision a new environment
separately. On a private network verify that the intended database has an empty public schema,
then use the official 9.0.0 CLI once with the database owner's credentials. The following command
shows the arguments with placeholders. Supply credentials through the deployment secret mechanism.

```bash
java -jar hapi-fhir-cli.jar migrate-database -d POSTGRES_9_4 --no-column-shrink \
  -u '<jdbc-url>' -n '<database-owner>' -p '<password>'
```

Verify the schema before the first application start. Never use this bootstrap procedure on an
existing installation or a restore. Local development and the smoke test use a disposable database.

## Upgrade HAPI

1. Bump the `hapiproject/hapi` tag and digest in the `Dockerfile`, and `hapi.starter.image.version` and the parent in `pom.xml`.
   Update the CLI release and its checksum in `docker/migration/Dockerfile`. Rehearse the new
   version on a restricted restore before updating the history and schema checks.
2. Run `scripts/install-starter.sh`, then align `pom.xml` with the starter's embedded pom until `scripts/check-dependencies.sh` passes. Update `scripts/dependency-exceptions.txt` only for reviewed differences. The versions of the two extra jars also appear in the `Dockerfile` and in `scripts/check-dependencies.sh`.
3. Diff the starter's `application.yaml` with the previous version, and carry over or switch off new settings in `docker/config/`.
4. Fix the Koppeltaal code where HAPI internals changed, then run `mvn verify`, `e2e/migration.sh` and `e2e/smoke.sh`. Where the upgrade changes the wiring on purpose, regenerate the contract snapshots and review their diff.
