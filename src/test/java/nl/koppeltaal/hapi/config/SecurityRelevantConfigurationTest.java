package nl.koppeltaal.hapi.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * These HAPI features bypass the resource-origin checks of the ResourceOriginAuthorizationInterceptor, so they must
 * stay disabled. Cascading deletes are allowed, those are authorized per resource by the
 * ResourceOriginCascadingDeleteInterceptor. The test resources contain another application.yaml, hence the explicit
 * paths. The starter's keys for features Koppeltaal replaces stay unset in every environment, so they keep the starter's
 * defaults (off); ReplacedStarterSwitchGuard refuses them at startup.
 */
class SecurityRelevantConfigurationTest {

  private static final List<String> REPLACED_STARTER_KEYS = List.of("hapi.fhir.allow_cascading_deletes",
    "hapi.fhir.enable_repository_validating_interceptor", "hapi.fhir.cors", "hapi.fhir.implementationguides");

  private static final List<String> DISABLED_FEATURES = List.of(
    "hapi.fhir.expunge_enabled",
    "hapi.fhir.allow_multiple_delete",
    "spring.ai.mcp.server.enabled"
  );

  @Test
  void shouldDisableFeaturesThatBypassTheResourceOriginChecks() {
    Properties configuration = load("docker/config/application.yaml");

    for (String feature : DISABLED_FEATURES) {
      assertEquals("false", configuration.getProperty(feature), feature + " must be false");
    }
  }

  @Test
  void shouldNotEnableThemInAnEnvironmentProfile() {
    for (String profile : List.of("docker/config/application-staging.yaml", "docker/config/application-prd.yaml")) {
      Properties configuration = load(profile);

      for (String feature : DISABLED_FEATURES) {
        assertNotEquals("true", configuration.getProperty(feature), feature + " must not be enabled in " + profile);
      }
    }
  }

  @Test
  void deployedProfilesRequireExplicitSchemaMigration() {
    for (String profile : List.of("staging", "prd")) {
      Properties configuration = loadAll("docker/config/application.yaml",
        "docker/config/application-" + profile + ".yaml");
      assertEquals("none", configuration.getProperty("spring.jpa.properties.hibernate.hbm2ddl.auto"), profile);
      assertEquals("always", configuration.getProperty("spring.sql.init.mode"), profile);
      assertEquals("classpath:nl/koppeltaal/hapi/require-hapi-9.sql",
        configuration.getProperty("spring.sql.init.schema-locations"), profile);
    }
  }

  @Test
  void shouldLeaveTheStarterSwitchesOfReplacedFeaturesOffInEveryEnvironment() {
    for (String profile : List.of("staging", "prd")) {
      Properties configuration = loadAll("docker/config/application.yaml",
        "docker/config/application-" + profile + ".yaml");
      assertTrue(configuration.keySet().stream().map(String::valueOf)
        .noneMatch(key -> REPLACED_STARTER_KEYS.stream().anyMatch(key::startsWith)), profile);
      assertEquals("true", configuration.getProperty("koppeltaal.cascading-deletes.enabled"), profile);
      assertEquals("true", configuration.getProperty("koppeltaal.cors.enabled"), profile);
      assertEquals("true", configuration.getProperty("koppeltaal.repository-validation.enabled"), profile);
      assertEquals("nl.koppeltaal.hapi.autoconfigure.KoppeltaalExtensionPresent",
        configuration.getProperty("hapi.fhir.custom-interceptor-classes"), profile);
      assertEquals("UUID", configuration.getProperty("hapi.fhir.server_id_strategy"), profile);
      // also when an environment variable replaces the custom-interceptor list, and so the marker
      assertEquals("classpath:nl/koppeltaal/hapi/extension.yaml", configuration.getProperty("spring.config.import"),
        profile);
    }
  }

  /** Later files override earlier ones, as Spring layers a profile file over the base file. */
  private static Properties loadAll(String... paths) {
    YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
    factory.setResources(Stream.of(paths).map(FileSystemResource::new).toArray(Resource[]::new));
    return factory.getObject();
  }

  private static Properties load(String path) {
    YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
    factory.setResources(new FileSystemResource(path));
    return factory.getObject();
  }
}
