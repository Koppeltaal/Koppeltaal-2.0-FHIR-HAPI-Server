package nl.koppeltaal.hapi.interceptor;

import static org.assertj.core.api.Assertions.assertThat;

import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.jpa.test.BaseJpaR4Test;
import ca.uhn.fhir.rest.api.Constants;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.SearchTotalModeEnum;
import ca.uhn.fhir.rest.api.server.IBundleProvider;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.param.ReferenceOrListParam;
import ca.uhn.fhir.rest.param.ReferenceParam;
import ca.uhn.fhir.rest.param.StringParam;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Device;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.SearchParameter;
import org.hl7.fhir.r4.model.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Runs the Task search narrowing against the database. The parameters the interceptor leaves on a search must
 * select the Tasks of the granted origins and the caller's own delete-pending Tasks in a single query, so totals
 * and paging hold, and that query must not grow with the number of granted applications.
 */
class DeleteFlowSearchFilterJpaTest extends BaseJpaR4Test {

	private static final String ORIGIN = "http://koppeltaal.nl/fhir/StructureDefinition/resource-origin";

	private ResourceOriginSearchNarrowingInterceptor interceptor;
	private boolean filterEnabledBefore;
	private String normalA;
	private String secondA;
	private String dpMine;
	private String dpMineWithoutTheOriginOfTheServer;

	@BeforeEach
	void createFixture() {
		filterEnabledBefore = myStorageSettings.isFilterParameterEnabled();
		myStorageSettings.setFilterParameterEnabled(true);

		SearchParameter resourceOrigin = new SearchParameter();
		resourceOrigin.setUrl("http://koppeltaal.nl/fhir/SearchParameter/resource-origin-extension");
		resourceOrigin.setCode("resource-origin");
		resourceOrigin.setStatus(Enumerations.PublicationStatus.ACTIVE);
		resourceOrigin.setType(Enumerations.SearchParamType.REFERENCE);
		resourceOrigin.addBase("Task").addBase("AuditEvent");
		resourceOrigin.setExpression("Task.extension('" + ORIGIN + "') | AuditEvent.extension('" + ORIGIN + "')");
		resourceOrigin.addTarget("Device");
		mySearchParameterDao.create(resourceOrigin, new SystemRequestDetails());
		mySearchParamRegistry.forceRefresh();

		for (String device : List.of("app-a", "app-c", "me", "other", "server")) {
			device(device);
		}
		interceptor = new ResourceOriginSearchNarrowingInterceptor(myDaoRegistry, myDeviceDao, myStorageSettings,
				() -> Optional.of(new IdType("Device", "server")));

		normalA = task("app-a", null, Task.TaskStatus.READY);
		secondA = task("app-a", null, Task.TaskStatus.COMPLETED);
		task("app-c", null, Task.TaskStatus.READY);
		dpMine = task("server", "me", Task.TaskStatus.REQUESTED);
		task("server", "other", Task.TaskStatus.REQUESTED);
		dpMineWithoutTheOriginOfTheServer = task(null, "me", Task.TaskStatus.REQUESTED);
	}

	@AfterEach
	void restoreSettings() {
		myStorageSettings.setFilterParameterEnabled(filterEnabledBefore);
	}

	@Test
	void theGrantedOriginsAndOnlyTheCallersOwnDeletePendingTasksMatch() {
		assertThat(ids(search(narrowed("Device/app-a"), null, null)))
				.containsExactlyInAnyOrder(normalA, secondA, dpMine);
	}

	/**
	 * The search finds delete-pending Tasks by the resource-origin the server gives every one of them. That keeps
	 * the granted origins out of the filter, at a price: a delete-pending Task without that origin is not found.
	 */
	@Test
	void aDeletePendingTaskWithoutTheOriginOfTheServerIsNotFound() {
		assertThat(ids(search(narrowed("Device/app-a"), null, null))).doesNotContain(dpMineWithoutTheOriginOfTheServer);
	}

	@Test
	void theTotalCountsThoseMatchesAndTwoPagesHoldExactlyThem() {
		Map<String, String[]> narrowing = narrowed("Device/app-a");
		IBundleProvider firstPage = search(narrowing, 2, 0);
		List<String> secondPage = ids(search(narrowing, 2, 2));
		assertThat(firstPage.size()).isEqualTo(3);
		assertThat(secondPage).hasSize(1);
		assertThat(Stream.concat(ids(firstPage).stream(), secondPage.stream()))
				.containsExactlyInAnyOrder(normalA, secondA, dpMine);
	}

	@Test
	void anApplicationFilterIsIntersectedWithTheNarrowing() {
		assertThat(ids(search(narrowed("Device/app-a", "status eq requested"), null, null))).containsExactly(dpMine);
	}

	/**
	 * HAPI joins a table for every term of a {@code _filter} and can only narrow those joins afterwards, so the
	 * rows the database has to combine multiply with every term. A filter with a term per granted application
	 * kept the Task searches of an application granted nine others running for half an hour.
	 */
	@Test
	void theQueryDoesNotGrowWithTheNumberOfGrantedApplications() {
		List<String> granted = new ArrayList<>(List.of("Device/app-a"));
		int joinsGrantedOneApplication = joins(narrowed(String.join(",", granted)));

		for (int i = 1; i <= 13; i++) {
			device("granted-" + i);
			granted.add("Device/granted-" + i);
		}
		Map<String, String[]> narrowing = narrowed(String.join(",", granted));

		assertThat(joins(narrowing)).as("joins of a Task search granted %d applications", granted.size())
				.isEqualTo(joinsGrantedOneApplication);
		assertThat(ids(search(narrowing, null, null))).containsExactlyInAnyOrder(normalA, secondA, dpMine);
	}

	/** The parameters the interceptor leaves on a Task search of the application "me", granted these origins. */
	private Map<String, String[]> narrowed(String grantedOrigins, String... applicationFilters) {
		String token = JWT.create()
				.withClaim("azp", "me")
				.withClaim("scope", "system/Task.rs?resource-origin=" + grantedOrigins)
				.sign(Algorithm.HMAC256("super-secret"));
		MockHttpServletRequest servletRequest = new MockHttpServletRequest();
		// as done by the JwtSecurityInterceptor after validating the token
		servletRequest.setAttribute(JwtSecurityInterceptor.VALIDATED_ACCESS_TOKEN_ATTRIBUTE, token);

		ServletRequestDetails request = new ServletRequestDetails();
		request.setServletRequest(servletRequest);
		request.setResourceName("Task");
		request.setRestOperationType(RestOperationTypeEnum.SEARCH_TYPE);
		if (applicationFilters.length > 0) {
			request.setParameters(Map.of(Constants.PARAM_FILTER, applicationFilters));
		}

		interceptor.narrowSearch(request);
		return request.getParameters();
	}

	private IBundleProvider search(Map<String, String[]> narrowing, Integer count, Integer offset) {
		SearchParameterMap map = toSearchParameterMap(narrowing);
		map.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);
		SystemRequestDetails request = new SystemRequestDetails();
		if (count != null) {
			map.setCount(count);
			map.setOffset(offset);
			// BaseHapiFhirResourceDao.setOffsetAndCount reads the paging from the request as well.
			request.setParameters(Map.of(Constants.PARAM_COUNT, new String[] {count.toString()},
					Constants.PARAM_OFFSET, new String[] {offset.toString()}));
		}
		return myTaskDao.search(map, request);
	}

	/** The most joins of any query the search runs against the references of the Tasks. */
	private int joins(Map<String, String[]> narrowing) {
		SearchParameterMap map = toSearchParameterMap(narrowing);
		map.setLoadSynchronous(true);
		myCaptureQueriesListener.clear();
		myTaskDao.search(map, new SystemRequestDetails()).getAllResources();
		return myCaptureQueriesListener.getSelectQueriesForCurrentThread().stream()
				.map(query -> query.getSql(false, false).toUpperCase(Locale.ROOT))
				.filter(sql -> sql.contains("HFJ_RES_LINK"))
				.mapToInt(sql -> StringUtils.countMatches(sql, " JOIN "))
				.max()
				.orElseThrow();
	}

	/** Binds the parameters as the REST layer does, and refuses one this test does not know how to bind. */
	private static SearchParameterMap toSearchParameterMap(Map<String, String[]> parameters) {
		SearchParameterMap map = new SearchParameterMap();
		parameters.forEach((name, values) -> {
			if ("resource-origin".equals(name)) {
				for (String anyOf : values) {
					ReferenceOrListParam references = new ReferenceOrListParam();
					Stream.of(anyOf.split(",")).map(ReferenceParam::new).forEach(references::addOr);
					map.add(name, references);
				}
			} else if (Constants.PARAM_FILTER.equals(name)) {
				// HAPI applies only the first _filter.
				assertThat(values).hasSize(1);
				map.add(name, new StringParam(values[0]));
			} else {
				throw new IllegalStateException("The narrowing left a parameter this test does not bind: " + name);
			}
		});
		return map;
	}

	private List<String> ids(IBundleProvider result) {
		return ids(result.getResources(0, Integer.MAX_VALUE));
	}

	private static List<String> ids(List<IBaseResource> resources) {
		return resources.stream().map(resource -> resource.getIdElement().getIdPart()).toList();
	}

	private void device(String id) {
		Device registration = new Device();
		registration.setId("Device/" + id);
		registration.setStatus(Device.FHIRDeviceStatus.ACTIVE);
		myDeviceDao.update(registration, new SystemRequestDetails());
	}

	private String task(String origin, String deletePendingOwner, Task.TaskStatus status) {
		Task task = new Task().setStatus(status).setIntent(Task.TaskIntent.ORDER);
		if (origin != null) {
			task.addExtension(ORIGIN, new Reference("Device/" + origin));
		}
		if (deletePendingOwner != null) {
			task.getMeta().addSecurity("http://vzvz.nl/fhir/CodeSystem/koppeltaal-security-label", "kt2-delete-flow", null);
			task.setCode(new CodeableConcept(new Coding("http://vzvz.nl/fhir/CodeSystem/koppeltaal-task-code",
					"delete-pending", null)));
			task.setOwner(new Reference("Device/" + deletePendingOwner));
		}
		return myTaskDao.create(task, new SystemRequestDetails()).getId().getIdPart();
	}
}
