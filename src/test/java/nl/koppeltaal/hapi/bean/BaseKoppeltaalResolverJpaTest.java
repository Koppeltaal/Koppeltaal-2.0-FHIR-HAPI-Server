package nl.koppeltaal.hapi.bean;

import ca.uhn.fhir.jpa.searchparam.extractor.SearchParamExtractorService;
import ca.uhn.fhir.jpa.test.BaseJpaR4Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

/** Exercise HAPI's JPA stack with the same reference resolver as the application. */
public abstract class BaseKoppeltaalResolverJpaTest extends BaseJpaR4Test {
	private static final String RESOLVER = "myResourceLinkResolver";

	@Autowired
	private SearchParamExtractorService extractor;
	private Object hapiResolver;

	@BeforeEach
	void useTheKoppeltaalResolver() {
		hapiResolver = ReflectionTestUtils.getField(extractor, RESOLVER);
		ReflectionTestUtils.setField(extractor, RESOLVER,
				myAppCtx.getAutowireCapableBeanFactory().createBean(DaoResourceLinkResolverOverride.class));
	}

	@AfterEach
	void restoreHapisResolver() {
		ReflectionTestUtils.setField(extractor, RESOLVER, hapiResolver);
	}
}
