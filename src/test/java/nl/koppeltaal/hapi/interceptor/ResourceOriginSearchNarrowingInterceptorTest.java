package nl.koppeltaal.hapi.interceptor;

import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import nl.koppeltaal.hapi.util.ResourceOriginUtil;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.Device;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.ResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;

@ExtendWith(MockitoExtension.class)
class ResourceOriginSearchNarrowingInterceptorTest extends BaseResourceOriginTest {

	/** Of the server's Tasks only the caller's own delete-pending ones pass; the origins stay out of the filter. */
	private static final String OWN_DELETE_PENDING_TASKS_OF_THE_SERVER = "resource-origin ne Device/server or "
			+ "(code eq http://vzvz.nl/fhir/CodeSystem/koppeltaal-task-code|delete-pending and owner eq Device/me)";

	private ResourceOriginSearchNarrowingInterceptor interceptor;
	private final JpaStorageSettings storageSettings = new JpaStorageSettings();
	private Optional<IIdType> serverDevice = Optional.of(new IdType("Device", "server"));
	private final Device device = new Device();

	@BeforeEach
	void init(@Mock DaoRegistry daoRegistry, @Mock IFhirResourceDao<Device> deviceDao) {

    this.daoRegistry = daoRegistry;
		storageSettings.setFilterParameterEnabled(true);
		interceptor = new ResourceOriginSearchNarrowingInterceptor(daoRegistry, deviceDao, storageSettings,
				() -> serverDevice);

		device.setIdElement(new IdType("Device", 123L));
		device.setStatus(Device.FHIRDeviceStatus.ACTIVE);

		resourceOriginUtil.when(() -> ResourceOriginUtil.getDevice(any(RequestDetails.class), any()))
			.thenReturn(Optional.of(device));
		resourceOriginUtil.when(() -> ResourceOriginUtil.getRequesterClientId(any(RequestDetails.class)))
			.thenReturn(Optional.of("me"));
	}

	@Test
	void aGrantedTaskSearchAlsoMatchesTheCallersOwnDeletePendingTask() {

		RequestDetails requestDetails = search(ResourceType.Task, "Device/2,Device/1");

		interceptor.narrowSearch(requestDetails);

		assertEquals(Set.of("Device/1", "Device/2", "Device/server"), origins(requestDetails));
		assertArrayEquals(new String[] {OWN_DELETE_PENDING_TASKS_OF_THE_SERVER},
				requestDetails.getParameters().get("_filter"));
	}

	/** Granted the server's Tasks, the application reads its delete-pending Tasks as it reads the others. */
	@Test
	void aTaskSearchGrantedTheTasksOfTheServerKeepsToTheOrigins() {

		RequestDetails requestDetails = search(ResourceType.Task, "Device/1,Device/server");

		interceptor.narrowSearch(requestDetails);

		assertEquals(Set.of("Device/1", "Device/server"), origins(requestDetails));
		assertNull(requestDetails.getParameters().get("_filter"));
	}

	/** Without the server's Device there are no delete-pending Tasks to add. */
	@Test
	void withoutAKnownServerDeviceATaskSearchKeepsToTheOrigins() {

		serverDevice = Optional.empty();
		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
		assertNull(requestDetails.getParameters().get("_filter"));
	}

	@Test
	void aTaskSearchDoesNotLetTheRequestOverrideTheNarrowedResourceOrigin() {

		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");
		requestDetails.setParameters(Map.of("resource-origin", new String[] {"Device/456"}));

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1,Device/server"}, requestDetails.getParameters().get("resource-origin"));
	}

	@Test
	void anApplicationFilterOnTaskIsIntersectedWithTheNarrowing() {

		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");
		requestDetails.setParameters(Map.of("_filter", new String[] {"status eq requested"}));

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"(status eq requested) and (" + OWN_DELETE_PENDING_TASKS_OF_THE_SERVER + ")"},
				requestDetails.getParameters().get("_filter"));
		assertArrayEquals(new String[] {"Device/1,Device/server"}, requestDetails.getParameters().get("resource-origin"));
	}

	@Test
	void anApplicationFilterThatClosesTheGroupEarlyIsRefused() {

		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");
		requestDetails.setParameters(Map.of("_filter", new String[] {"status eq requested) or (status eq ready"}));

		assertThrows(InvalidRequestException.class, () -> interceptor.narrowSearch(requestDetails));
	}

	@Test
	void withoutFilterSupportATaskSearchKeepsToTheOrigins() {

		storageSettings.setFilterParameterEnabled(false);
		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
		assertNull(requestDetails.getParameters().get("_filter"));
	}

	@Test
	void withoutAKnownCallerATaskSearchKeepsToTheOrigins() {

		resourceOriginUtil.when(() -> ResourceOriginUtil.getRequesterClientId(any(RequestDetails.class)))
			.thenReturn(Optional.empty());
		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
		assertNull(requestDetails.getParameters().get("_filter"));
	}

	@Test
	void aGrantedAuditEventSearchAlsoMatchesTheDeleteFlowEventsOfTheServer() {

		RequestDetails requestDetails = search(ResourceType.AuditEvent, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1,Device/server"}, requestDetails.getParameters().get("resource-origin"));
	}

	/** The marker grants nothing to an application that no longer takes part, so its search must not count it. */
	@Test
	void anInactiveApplicationsTaskSearchKeepsToTheOrigins() {

		device.setStatus(Device.FHIRDeviceStatus.INACTIVE);
		RequestDetails requestDetails = search(ResourceType.Task, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
		assertNull(requestDetails.getParameters().get("_filter"));
	}

	@Test
	void anInactiveApplicationsAuditEventSearchKeepsToTheOrigins() {

		device.setStatus(Device.FHIRDeviceStatus.INACTIVE);
		RequestDetails requestDetails = search(ResourceType.AuditEvent, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
	}

	@Test
	void withoutAKnownServerDeviceAnAuditEventSearchKeepsToTheOrigins() {

		serverDevice = Optional.empty();
		RequestDetails requestDetails = search(ResourceType.AuditEvent, "Device/1");

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] {"Device/1"}, requestDetails.getParameters().get("resource-origin"));
	}

	/** The alternatives of the one resource-origin parameter; their order follows the scope and is not pinned. */
	private static Set<String> origins(RequestDetails requestDetails) {
		final String[] values = requestDetails.getParameters().get("resource-origin");
		assertEquals(1, values.length, "Several resource-origin parameters would be intersected");
		return Set.of(values[0].split(","));
	}

	private RequestDetails search(ResourceType resourceType, String resourceOrigins) {
		RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, resourceType, null, "r",
				resourceOrigins);
		requestDetails.setRestOperationType(RestOperationTypeEnum.SEARCH_TYPE);
		return requestDetails;
	}

	@Test
	public void shouldNarrowOwnPermission() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, ResourceType.Patient, null, "r", "Device/123");

		interceptor.narrowSearch(requestDetails);

		final Map<String, String[]> parameters = requestDetails.getParameters();
		final String[] resourceOrigins = parameters.get("resource-origin");
		assertEquals(1, resourceOrigins.length,  "Should only contain one narrowed Device");
		assertEquals("Device/123", resourceOrigins[0], "Should narrow to OWN");
	}

	@Test
	public void shouldNarrowGrantedPermission() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, ResourceType.Patient, null, "r", "Device/2,Device/1");

    interceptor.narrowSearch(requestDetails);

		final Map<String, String[]> parameters = requestDetails.getParameters();
		final String[] resourceOrigins = parameters.get("resource-origin");
		assertEquals(1, resourceOrigins.length,  "Should contain two granted Devices");
		assertEquals("Device/2,Device/1", resourceOrigins[0], "Expected to narrow Device/1,Device/2");
	}

	@Test
	public void shouldNotNarrow() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, ResourceType.Task, null, "r");

		interceptor.narrowSearch(requestDetails);

		final Map<String, String[]> parameters = requestDetails.getParameters();
		final String[] resourceOrigins = parameters.get("resource-origin");
		assertNull(resourceOrigins,  "Should not narrow an ALL permission");
	}

	@Test
	public void shouldNarrowPostSearch() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.POST, ResourceType.Patient, null, "rs", "Device/123");
    requestDetails.setRestOperationType(RestOperationTypeEnum.SEARCH_TYPE);

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] { "Device/123" }, requestDetails.getParameters().get("resource-origin"), "Should narrow a POST search to OWN");
	}

	@Test
	public void shouldNotLetTheRequestOverrideTheNarrowedResourceOrigin() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, ResourceType.Patient, null, "rs", "Device/123");
    requestDetails.setParameters(Map.of("resource-origin", new String[] { "Device/456" }));

		interceptor.narrowSearch(requestDetails);

		assertArrayEquals(new String[] { "Device/123" }, requestDetails.getParameters().get("resource-origin"));
	}

	@Test
	public void shouldNotNarrowConformanceResourceSearch() {

    RequestDetails requestDetails = getRequestDetailsAndConfigurePermission(RequestTypeEnum.GET, ResourceType.ValueSet, null, "rs", "Device/123");

		interceptor.narrowSearch(requestDetails);

		assertNull(requestDetails.getParameters().get("resource-origin"), "Conformance resources are readable for every client");
	}

}
