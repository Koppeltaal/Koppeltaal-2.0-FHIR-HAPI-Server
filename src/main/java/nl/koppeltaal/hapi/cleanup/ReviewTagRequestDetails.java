package nl.koppeltaal.hapi.cleanup;

import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;

/**
 * HAPI reindexes the stored resource during $meta-add. A review tag must survive a reference
 * to an earlier erasure. Nested writes to other resources still check their references.
 */
public final class ReviewTagRequestDetails extends SystemRequestDetails {
	private final String target;

	public ReviewTagRequestDetails(IIdType resourceId) {
		target = resourceId.toUnqualifiedVersionless().getValue();
	}

	public boolean targets(IBaseResource resource) {
		return resource != null && target.equals(resource.getIdElement().toUnqualifiedVersionless().getValue());
	}
}
