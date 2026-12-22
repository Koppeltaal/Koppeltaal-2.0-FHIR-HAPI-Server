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

## Deployment and schema upgrades

The [GitHub mirror](.github/workflows/gitlab-mirror.yaml) pushes branches to GitLab. The temporary HAPI 9 migration jobs and manual gates have been retired.

- **Before pushing a branch**, check whether [review apps](https://gitlab.com/gitlab-org/gitlab/-/blob/master/lib/gitlab/ci/templates/Jobs/Deploy.gitlab-ci.yml#L25-32) are enabled. [Scope the database secrets](https://docs.gitlab.com/ci/environments/#limit-the-environment-scope-of-a-cicd-variable) to their respective environments. Give review apps a disposable database or set `REVIEW_DISABLED`.
- **Before merging to `master`**, confirm [Auto DevOps](https://docs.gitlab.com/topics/autodevops/#enable-or-disable-auto-devops) is enabled. Check the [deployment strategy](https://docs.gitlab.com/topics/autodevops/requirements/#auto-devops-deployment-strategy) and the effective values of `STAGING_ENABLED`, `CANARY_ENABLED`, `INCREMENTAL_ROLLOUT_MODE` and `INCREMENTAL_ROLLOUT_ENABLED`. A merge can deploy directly to production. Allow for downtime with the [`Recreate` strategy](.gitlab/auto-deploy-values.yaml).
- **For each environment**, leave `DB_MIGRATE` unset and verify `K8S_SECRET_SPRING_PROFILES_ACTIVE` is `staging` for staging and `prd` for production. Without these profiles the [base configuration](docker/config/application.yaml) enables Hibernate schema updates and skips the [startup checks](src/main/resources/nl/koppeltaal/hapi/require-hapi-9.sql). Both profiles set `hibernate.hbm2ddl.auto=none` because Hibernate attempted to convert legacy payloads from `text` to `oid` and build large indexes.

### Releases that change the schema

1. **Hold both deployments before merging.** In a temporary `.gitlab-ci.yml`, include the Auto DevOps template and make staging and production blocking manual jobs. Disable automatic, canary and incremental deployments. [Simulate the default branch pipeline](https://docs.gitlab.com/ci/yaml/lint/#simulate-a-pipeline) and check for older pending deployments. A deploy freeze alone leaves [staging](https://gitlab.com/gitlab-org/gitlab/-/blob/master/lib/gitlab/ci/templates/Jobs/Deploy.gitlab-ci.yml#L60-79) eligible to run.
2. Follow the [HAPI upgrade guide](https://hapifhir.io/hapi-fhir/docs/server_jpa/upgrading.html) and rehearse on a restricted restore. Record the deployed image and verify a fresh recovery point. Check migration history against the physical schema before proceeding ([HAPI #8027](https://github.com/hapifhir/hapi-fhir/issues/8027)).
3. Drain traffic, stop writers and wait for old pods to exit. Check `pg_stat_activity` for remaining clients on the target database. Long-running reads can outlive their pods.
4. Run the target release's official `migrate-database` CLI offline. Verify the migration history, columns, constraints and indexes. Require a second pass with zero tasks and zero SQL statements. Investigate any partial migration before retrying.
5. For the schema rollout, set [`AUTO_DEVOPS_ATOMIC_RELEASE=false`](https://docs.gitlab.com/topics/autodevops/cicd_variables/) in the deploy jobs to prevent Helm from rolling back to the previous image against the migrated database. Deploy the matching image. Verify metadata, authenticated requests, legacy payloads, audit, subscriptions, cleanup and Batch2 jobs.

After staging passes, repeat steps 2–5 for production with the same image. Restore normal deployment settings once both environments pass.

For rollback after a schema change, stop writes and restore the affected database to the recorded recovery point. Deploy the matching previous image and reconcile later writes before reopening traffic. A Helm rollback alone cannot reverse database changes.

For an 8.2 restore, use the [archived procedure](https://github.com/Koppeltaal/Koppeltaal-2.0-FHIR-HAPI-Server/blob/4a539fb47f46a22f995e4424ef91f04fbfd7934a/README.md#migrate-an-existing-postgresql-database-from-hapi-82-to-90) for the expected baseline and CLI options. Follow the offline steps above with the official 9.0.0 CLI. Do not replay old pipelines. The [migration test](e2e/migration.sh) runs the pinned [CLIs](e2e/migration.Dockerfile) against disposable PostgreSQL databases only.

## Initialize a new, empty PostgreSQL database

On a private network, verify that the intended database has an empty public schema.
Run the official [HAPI 9.0.0 CLI](https://github.com/hapifhir/hapi-fhir/releases/tag/v9.0.0)
once with the database owner's credentials. Supply the placeholders below through the
deployment secret mechanism.

```bash
java -jar hapi-fhir-cli.jar migrate-database -d POSTGRES_9_4 --no-column-shrink \
  -u '<jdbc-url>' -n '<database-owner>' -p '<password>'
```

Verify the schema before the first application start. Never use this bootstrap procedure on an
existing installation or a restore. Local development and the smoke test use a disposable database.

## Upgrade HAPI

Check the [deployment procedure](#releases-that-change-the-schema) before merging a schema change. Update the startup checks to require the new schema and verify that they reject the previous one.

1. Bump the `hapiproject/hapi` tag and digest in the `Dockerfile`, and `hapi.starter.image.version` and the parent in `pom.xml`.
   Update the baseline and target CLIs and their checksums in `e2e/migration.Dockerfile`.
   Rehearse on a restricted restore before updating the migration test and startup checks.
2. Run `scripts/install-starter.sh`, then align `pom.xml` with the starter's embedded pom until `scripts/check-dependencies.sh` passes. Update `scripts/dependency-exceptions.txt` only for reviewed differences. The versions of the two extra jars also appear in the `Dockerfile` and in `scripts/check-dependencies.sh`.
3. Diff the starter's `application.yaml` with the previous version, and carry over or switch off new settings in `docker/config/`.
4. Fix the Koppeltaal code where HAPI internals changed, then run `mvn verify`, `e2e/migration.sh` and `e2e/smoke.sh`. Where the upgrade changes the wiring on purpose, regenerate the contract snapshots and review their diff.
