package nl.koppeltaal.hapi.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.uhn.fhir.jpa.dao.GZipUtil;
import ca.uhn.fhir.jpa.model.entity.ResourceEncodingEnum;
import ca.uhn.fhir.jpa.model.entity.ResourceHistoryTable;
import ca.uhn.fhir.jpa.test.BaseJpaR4Test;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ResourceGoneException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import nl.koppeltaal.hapi.util.DeleteFlowTaskUtil;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionTemplate;

class ErasureTransactionJpaTest extends BaseJpaR4Test {

	private final SystemRequestDetails request = new SystemRequestDetails();
	private final PatientDeletionScope scope = mock(PatientDeletionScope.class);
	private IIdType patient;
	private IIdType pending;
	private IIdType deleted;
	private ErasureCleanupService service;

	@BeforeEach
	void createCycleWithDeletedBlocker() {
		patient = myPatientDao.create(new Patient(), request).getId().toUnqualifiedVersionless();
		var task = new Task().setIntent(Task.TaskIntent.ORDER).setStatus(Task.TaskStatus.ACCEPTED)
				.setFor(new Reference(patient));
		task.getCode().addCoding().setSystem(DeleteFlowTaskUtil.TASK_CODE_SYSTEM).setCode(DeleteFlowTaskUtil.DELETE_PENDING_CODE);
		pending = myTaskDao.create(task, request).getId().toUnqualifiedVersionless();
		var shared = new Task().setIntent(Task.TaskIntent.ORDER).setStatus(Task.TaskStatus.READY)
				.setFor(new Reference(patient));
		deleted = myTaskDao.create(shared, request).getId().toUnqualifiedVersionless();
		myTaskDao.delete(deleted, request);

		var inventory = mock(DeleteFlowInventory.class);
		when(inventory.patientsWithARunningCycle()).thenReturn(List.of(patient.getIdPart()));
		when(scope.planFor(any())).thenReturn(new PatientDeletionScope.Plan(List.of(pending, patient), List.of(),
				List.of(), List.of(new PatientDeletionScope.Blocker(deleted, "Shared historical task"))));
		var events = mock(AnnouncementFactory.class);
		when(events.buildLifecycleEvent(any(), any(), any(), any(), any())).thenReturn(new AuditEvent().setRecorded(new Date()));
		var eraser = new ResourceEraser(myDeleteExpungeSvc, myIdHelperService, myEntityManager, myMemoryCacheService);
		service = new ErasureCleanupService(myDaoRegistry, new CleanupProperties(), mock(EligibilityService.class),
				events, scope, mock(ParticipatingApps.class), mock(DeleteFlowAggregateLock.class), eraser,
				inventory, myTxManager, myEntityManager, "Test site");
	}

	@Test
	void dryRunReportsLegacyPayloadsWithoutErasingAnything() {
		assertThat(service.run(true, progress -> {}).getCounts()).containsEntry("ERASED", 1);
		new TransactionTemplate(myTxManager).executeWithoutResult(status -> {
			int changed = myEntityManager.createNativeQuery("""
					UPDATE hfj_res_ver SET res_text=X'01' WHERE res_id IN
					(SELECT res_id FROM hfj_resource WHERE res_type='Patient' AND fhir_id=:id)
					""").setParameter("id", patient.getIdPart()).executeUpdate();
			assertThat(changed).isEqualTo(1);
		});

		var report = service.run(true, progress -> {});

		assertThat(report.getErrors()).singleElement().asString().contains("large object");
		assertThat(report.getCounts()).containsEntry("ERASED", 0).containsEntry("RESOURCES", 0);
		assertThat(myPatientDao.read(patient, request)).isNotNull();
	}

	@Test
	void aSoftDeletedBlockerDoesNotRollBackThePatientErasure() {
		var report = service.run(false, progress -> {});

		assertThat(report.getErrors()).isEmpty();
		assertThat(report.getCounts()).containsEntry("ERASED", 1).containsEntry("BLOCKED_RESOURCES", 1);
		assertThatThrownBy(() -> myPatientDao.read(patient, new SystemRequestDetails()))
				.isInstanceOf(ResourceNotFoundException.class).isNotInstanceOf(ResourceGoneException.class);
		assertThatThrownBy(() -> myTaskDao.read(deleted, new SystemRequestDetails()))
				.isInstanceOf(ResourceGoneException.class);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void taggingACompressedTaskPreservesTheOtherPatientsEligibility(boolean blocked) {
		var beneficiary = myPatientDao.create(new Patient(), request).getId().toUnqualifiedVersionless();
		var shared = new Task().setIntent(Task.TaskIntent.ORDER).setStatus(Task.TaskStatus.READY)
				.setFor(new Reference(beneficiary));
		if (blocked) shared.setFocus(new Reference(patient));
		else shared.setOwner(new Reference(patient));
		var id = myTaskDao.create(shared, request).getId().toUnqualifiedVersionless();
		var lastActivity = Date.from(Instant.parse("2024-09-25T10:00:00Z"));
		new TransactionTemplate(myTxManager).executeWithoutResult(status -> {
			backdateInitialVersion(beneficiary, lastActivity);
			var version = backdateInitialVersion(id, lastActivity);
			version.setResource(GZipUtil.compress(version.getResourceTextVc()));
			version.setResourceTextVc(null);
			version.setEncoding(ResourceEncodingEnum.JSONC);
		});
		when(scope.planFor(any())).thenReturn(new PatientDeletionScope.Plan(List.of(pending, patient), List.of(),
				blocked ? List.of() : List.of(new PatientDeletionScope.RetainedTaskOwner(id, patient.getValue())),
				blocked ? List.of(new PatientDeletionScope.Blocker(id, "Shared focus")) : List.of()));
		var properties = new CleanupProperties();
		properties.setTransitionDate(LocalDate.parse("2026-11-05"));
		var eligibility = new EligibilityService(myDaoRegistry, properties,
				Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC));
		assertThat(eligibility.isEligible(beneficiary)).isTrue();

		var report = service.run(false, progress -> {});

		assertThat(report.getErrors()).isEmpty();
		assertThat(report.getCounts()).containsEntry("ERASED", 1);
		var after = myTaskDao.read(id, new SystemRequestDetails());
		assertThat(after.getMeta().getTag(TaskOwnerTagging.SYSTEM, TaskOwnerTagging.CODE)).isNotNull();
		assertThat(after.getMeta().getLastUpdated()).isEqualTo(lastActivity);
		assertThat(after.getMeta().getVersionId()).isEqualTo("1");
		assertThat(eligibility.isEligible(beneficiary)).isTrue();
	}

	private ResourceHistoryTable backdateInitialVersion(IIdType resource, Date lastActivity) {
		var version = myEntityManager.createQuery("""
				select h from ResourceHistoryTable h
				where h.myResourceType=:type and h.myResourceTable.myFhirId=:id
				""", ResourceHistoryTable.class).setParameter("type", resource.getResourceType())
				.setParameter("id", resource.getIdPart()).getSingleResult();
		version.setUpdated(lastActivity);
		version.getResourceTable().setUpdated(lastActivity);
		return version;
	}
}
