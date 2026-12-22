package nl.koppeltaal.hapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import ca.uhn.fhir.jpa.packages.PackageInstallOutcomeJson;
import ca.uhn.fhir.jpa.packages.PackageInstallationSpec;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.jpa.test.BaseJpaR4Test;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.param.UriParam;
import org.hl7.fhir.r4.model.CodeSystem;
import org.hl7.fhir.r4.model.Enumerations.PublicationStatus;
import org.hl7.fhir.r4.model.MetadataResource;
import org.hl7.fhir.r4.model.ValueSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PackageTerminologyJpaTest extends BaseJpaR4Test {

	@ParameterizedTest
	@ValueSource(strings = {"ValueSet", "CodeSystem"})
	void keepDistinctCanonicalUrlsWhenPackagesReuseAnId(String type) {
		var installer = myAppCtx.getAutowireCapableBeanFactory().createBean(PackageInstallerWithExclusionSvcImpl.class);
		String first = "https://first.example/" + type + "/shared";
		String second = "https://second.example/" + type + "/shared";

		install(installer, type, first);
		install(installer, type, second);

		assertThat(idFor(type, first)).isEqualTo("shared");
		String assigned = idFor(type, second);
		assertThat(assigned).isNotEqualTo("shared");

		install(installer, type, second);
		assertThat(idFor(type, second)).isEqualTo(assigned);
		assertThat(idFor(type, first)).isEqualTo("shared");
	}

	private void install(PackageInstallerWithExclusionSvcImpl installer, String type, String url) {
		MetadataResource resource = type.equals("ValueSet") ? new ValueSet() : new CodeSystem();
		resource.setUrl(url).setStatus(PublicationStatus.ACTIVE);
		resource.setId(type + "/shared");
		installer.create(resource, new PackageInstallationSpec(), new PackageInstallOutcomeJson());
	}

	private String idFor(String type, String url) {
		var search = SearchParameterMap.newSynchronous().add("url", new UriParam(url));
		var results = myDaoRegistry.getResourceDao(type).search(search, new SystemRequestDetails());
		assertThat(results.size()).isEqualTo(1);
		return results.getResources(0, 1).get(0).getIdElement().getIdPart();
	}
}
