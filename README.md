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

The [HAPI upgrade guide](https://hapifhir.io/hapi-fhir/docs/server_jpa/upgrading.html) documents
backups and explicit migrations. Its `hibernate.hbm2ddl.auto=none` example concerns the older 3.5
migration. The [9.0.0-1 starter](https://github.com/hapifhir/hapi-fhir-jpaserver-starter/blob/f92bae7270959181d4a9cb04b997a9bf7d7d02fc/src/main/resources/application.yaml#L136-L138)
defaults to `update`. We choose `none` for staging and production because Hibernate tried to convert
the legacy `hfj_res_ver.res_text` column from `text` to `oid` and build large indexes during startup.
Both profiles run read-only checks in `require-hapi-9.sql` before JPA starts. They reject the 8.2
schema. Use the migration results below to verify the entire upgrade.

**Before merging**, hold automatic deployments or finish the migration during the maintenance
window. The deployment uses `Recreate`, so a failed startup can leave the service unavailable.

1. Rehearse on a restricted restore. Before rollout, take a database backup, record the deployed
   image and stop all writers, including old HAPI replicas and scheduled jobs. Check pending
   subscriptions and Batch2 work before allowing the new version to process them.
2. Run the build and dependency check above from this checkout. The migration uses the same
   HAPI jars as the pinned WAR. Supply `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`
   and `SPRING_DATASOURCE_PASSWORD` through the environment for the intended database owner.
   Verify the host and database independently. A restore can have the same database name as production.
3. Set `EXPECTED_DATABASE_NAME` to the intended database name. This command changes the schema in place.
   It applies the [HAPI JPA migrations](https://hapifhir.io/hapi-fhir/docs/server_jpa/upgrading.html)
   after 8.2 through 9.0 in the public schema, without optional heavyweight tasks or column shrinking.

   ```bash
   java -cp 'target/resolved-libs/*' scripts/MigrateHapi82.java --apply "$EXPECTED_DATABASE_NAME"
   ```

4. Confirm zero failures and repeat the command. Expect zero executed SQL statements on the second
   run. Check the primary key on `hfj_resource_modified` includes `resource_type`. Compare resource,
   version and large-object counts with the baseline. Check invalid indexes and missing payload references.
5. Start one upgraded replica and check health, metadata, the Koppeltaal guide, authentication,
   subscriptions and audit logging before reopening traffic. On staging also run cleanup against
   synthetic records, test notifications with an isolated receiver and restart once to confirm
   that only the primary guide is installed. Keep the remaining replicas stopped until verification
   succeeds. Review optional indexes separately.
6. Check the Batch2 jobs after startup. A fresh guide installation can queue thousands of
   `PRE_EXPAND_VALUESET` jobs, and a successful health check can precede a job failure. Both
   deployed profiles use HAPI's database-backed terminology expansion with Hibernate Search
   disabled. Test the ValueSet filters used by clients on staging.

The migration records individual tasks and can commit changes before a later task fails. For rollback,
stop the upgraded service and restore the matching database backup with the previous image.
Reconcile any writes accepted after the backup before switching traffic.

## Initialize a new, empty PostgreSQL database

Local development and the smoke test create tables automatically. For a new staging or production
environment, first verify the host, database name and empty public schema. Keep traffic and all
other writers stopped. Use the unmodified starter pinned by this checkout once on a private
Docker network with access to the new database. Supply the datasource variables from the
migration section and set `PRIVATE_NETWORK` to that network. Leave all HTTP ports unpublished.

```bash
starter=$(awk '/^FROM hapiproject\/hapi:/ {print $2}' Dockerfile)
docker run --rm --network "$PRIVATE_NETWORK" \
  -e SPRING_DATASOURCE_URL -e SPRING_DATASOURCE_USERNAME -e SPRING_DATASOURCE_PASSWORD \
  -e SPRING_DATASOURCE_DRIVERCLASSNAME=org.postgresql.Driver \
  -e SPRING_JPA_PROPERTIES_HIBERNATE_DIALECT=ca.uhn.fhir.jpa.model.dialect.HapiFhirPostgresDialect \
  "$starter"
```

Stop that container after successful startup. Start the Koppeltaal image with its normal
`staging` or `prd` profile and verify the guide installation before opening traffic.
Never use this bootstrap command on an existing database or a restore.

## Upgrade HAPI

1. Bump the `hapiproject/hapi` tag and digest in the `Dockerfile`, and `hapi.starter.image.version` and the parent in `pom.xml`.
2. Run `scripts/install-starter.sh`, then align `pom.xml` with the starter's embedded pom until `scripts/check-dependencies.sh` passes. Update `scripts/dependency-exceptions.txt` only for reviewed differences. The versions of the two extra jars also appear in the `Dockerfile` and in `scripts/check-dependencies.sh`.
3. Diff the starter's `application.yaml` with the previous version, and carry over or switch off new settings in `docker/config/`.
4. Fix the Koppeltaal code where HAPI internals changed, then run `mvn verify` and the smoke test. Where the upgrade changes the wiring on purpose, regenerate the contract snapshots and review their diff.
