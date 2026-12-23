package nl.koppeltaal.hapi.interceptor;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Interceptor;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.dao.predicate.SearchFilterParser;
import nl.koppeltaal.hapi.dto.CrudOperation;
import nl.koppeltaal.hapi.util.DeleteFlowTaskUtil;
import nl.koppeltaal.hapi.util.PermissionUtil;
import nl.koppeltaal.hapi.util.ResourceOriginUtil;
import ca.uhn.fhir.rest.api.Constants;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.interceptor.auth.SearchNarrowingInterceptor;
import org.apache.commons.lang3.StringUtils;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.Device;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Not extending the {@link SearchNarrowingInterceptor} as it only works with
 * default {@link
 * org.hl7.fhir.CompartmentDefinition} objects.
 * <p>
 * The kt2-delete-flow marker adds to an OWN or GRANTED search: a Task search also returns the caller's own
 * delete-pending Tasks, an AuditEvent search the delete-flow events the server records. Both have the server's
 * own Device as resource-origin, so that origin joins the granted ones.
 * </p>
 * <p>
 * Of the server's Tasks an application reads only its own, which takes an OR across parameters that only
 * {@code _filter} can express. The granted origins stay out of that filter: HAPI joins a table for every term of
 * a filter and can only narrow those joins afterwards, so the rows the database has to combine multiply with
 * every term. In the {@code resource-origin} parameter the origins cost one join, whatever their number.
 * </p>
 */
@Interceptor
public class ResourceOriginSearchNarrowingInterceptor extends BaseAuthorizationInterceptor {

	private final JpaStorageSettings storageSettings;
	private final Supplier<Optional<IIdType>> serverDeviceId;

	public ResourceOriginSearchNarrowingInterceptor(DaoRegistry daoRegistry,
			IFhirResourceDao<Device> deviceDao, JpaStorageSettings storageSettings,
			Supplier<Optional<IIdType>> serverDeviceId) {

		super(daoRegistry, deviceDao);
		this.storageSettings = storageSettings;
		this.serverDeviceId = serverDeviceId;
	}

	/**
	 * Narrows every type level search, both <code>GET [type]?</code> and <code>POST [type]/_search</code>. Other
	 * interactions that return multiple resources (type level history) do not apply search parameters, those are
	 * filtered by the {@link ResourceOriginResponseFilterInterceptor}.
	 */
	@Hook(Pointcut.SERVER_INCOMING_REQUEST_POST_PROCESSED)
	protected void narrowSearch(RequestDetails requestDetails) {

		final String resourceName = requestDetails.getResourceName();

		if (requestDetails.getRestOperationType() != RestOperationTypeEnum.SEARCH_TYPE || StringUtils.isBlank(resourceName))
			return;
		else if ("ImplementationGuide".equals(resourceName) || PermissionUtil.isConformanceResourceType(resourceName))
			return; // readable for every client, resources with a resource-origin are filtered from the response

		List<String> relevantScopes = PermissionUtil.getScopesForRequest(requestDetails, CrudOperation.READ);

		if (relevantScopes.isEmpty())
			return; // no permission, not handled by this interceptor

		Set<String> resourceOrigins = PermissionUtil.getResourceOrigins(relevantScopes);

		if (resourceOrigins.isEmpty())
			return; // ALL permission, query already valid

		final Map<String, String[]> originalParameters = requestDetails.getParameters();
		final HashMap<String, String[]> narrowedSearchParameters = new HashMap<>(originalParameters);

		// If resource-origins are found, this means the permission is either OWN or
		// GRANTED. The delete flow widens this narrowing; the
		// ResourceOriginResponseFilterInterceptor lets the same resources through.
		final Set<String> origins = withDeleteFlowEvents(requestDetails, resourceName, resourceOrigins);
		ownDeletePendingTasks(requestDetails, resourceOrigins).ifPresent(ownDeletePendingTasks -> {
			origins.add(ownDeletePendingTasks.serverOrigin());
			narrowedSearchParameters.put(Constants.PARAM_FILTER, new String[] {withApplicationFilters(
					originalParameters.get(Constants.PARAM_FILTER), ownDeletePendingTasks.onlyTheCallersOwn())});
		});
		narrowedSearchParameters.put("resource-origin", new String[] { String.join(",", origins) });

		requestDetails.setParameters(narrowedSearchParameters);
	}

	/**
	 * The two additions that make a Task search match the caller's own delete-pending Tasks: the origin every
	 * delete-pending Task has, and the filter that lets only the caller's own Tasks of that origin through.
	 */
	private record OwnDeletePendingTasks(String serverOrigin, String onlyTheCallersOwn) {
	}

	/**
	 * Empty when the search stays as it is: without {@code _filter} the delete-pending Tasks of other applications
	 * cannot be kept out, and an application granted the server's origin reads its Tasks like any other.
	 */
	private Optional<OwnDeletePendingTasks> ownDeletePendingTasks(RequestDetails requestDetails,
			Set<String> resourceOrigins) {
		if (!"Task".equals(requestDetails.getResourceName())
				|| requestDetails.getRestOperationType() != RestOperationTypeEnum.SEARCH_TYPE
				|| !storageSettings.isFilterParameterEnabled()
				|| !takesPartInTheDeleteFlow(requestDetails)) {
			return Optional.empty();
		}
		final Optional<String> serverOrigin = serverOrigin().filter(origin -> !resourceOrigins.contains(origin));
		final Optional<String> clientId = ResourceOriginUtil.getRequesterClientId(requestDetails);
		if (serverOrigin.isEmpty() || clientId.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(new OwnDeletePendingTasks(serverOrigin.get(), String.format(
				"resource-origin ne %s or (code eq %s|%s and owner eq Device/%s)", serverOrigin.get(),
				DeleteFlowTaskUtil.TASK_CODE_SYSTEM, DeleteFlowTaskUtil.DELETE_PENDING_CODE, clientId.get())));
	}

	/**
	 * HAPI applies only the first {@code _filter}, so an application's own filters are folded into one
	 * expression with the narrowing. Each must parse on its own first: a filter that closes its group early
	 * would otherwise escape the narrowing.
	 */
	private static String withApplicationFilters(String[] applicationFilters, String narrowing) {
		if (applicationFilters == null || applicationFilters.length == 0) {
			return narrowing;
		}
		for (String applicationFilter : applicationFilters) {
			try {
				SearchFilterParser.parse(applicationFilter);
			} catch (SearchFilterParser.FilterSyntaxException e) {
				throw new InvalidRequestException("Error parsing _filter syntax: " + e.getMessage());
			}
		}
		return Arrays.stream(applicationFilters).map(filter -> "(" + filter + ")").collect(Collectors.joining(" and "))
				+ " and (" + narrowing + ")";
	}

	/** Only the delete-flow events have the server's own Device as resource-origin. */
	private Set<String> withDeleteFlowEvents(RequestDetails requestDetails, String resourceName,
			Set<String> resourceOrigins) {
		final Set<String> origins = new LinkedHashSet<>(resourceOrigins);
		if ("AuditEvent".equals(resourceName) && takesPartInTheDeleteFlow(requestDetails)) {
			serverOrigin().ifPresent(origins::add);
		}
		return origins;
	}

	/** The resource-origin of everything the server writes for the delete flow: its own Device. */
	private Optional<String> serverOrigin() {
		return serverDeviceId.get().map(server -> "Device/" + server.getIdPart());
	}

	/**
	 * The marker grants an application that no longer takes part nothing, so its search must not match more either:
	 * the response filter would remove those entries, but the total would still count them.
	 */
	private boolean takesPartInTheDeleteFlow(RequestDetails requestDetails) {
		return DeleteFlowAccess.isParticipant(ResourceOriginUtil.getDevice(requestDetails, deviceDao).orElse(null));
	}
}
