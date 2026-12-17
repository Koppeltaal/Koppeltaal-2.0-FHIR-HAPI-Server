package nl.koppeltaal.hapi.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.uhn.fhir.jpa.test.BaseJpaR4Test;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ResourceGoneException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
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
import org.springframework.transaction.support.TransactionTemplate;

class ErasureTransactionJpaTest extends BaseJpaR4Test {

	private final SystemRequestDetails request = new SystemRequestDetails();
	private IIdType patient;
	private IIdType deleted;
	private ErasureCleanupService service;

	@BeforeEach
	void createCycleWithDeletedBlocker() {
		patient = myPatientDao.create(new Patient(), request).getId().toUnqualifiedVersionless();
		var task = new Task().setIntent(Task.TaskIntent.ORDER).setStatus(Task.TaskStatus.ACCEPTED)
				.setFor(new Reference(patient));
		task.getCode().addCoding().setSystem(DeleteFlowTaskUtil.TASK_CODE_SYSTEM).setCode(DeleteFlowTaskUtil.DELETE_PENDING_CODE);
		var pending = myTaskDao.create(task, request).getId().toUnqualifiedVersionless();
		var shared = new Task().setIntent(Task.TaskIntent.ORDER).setStatus(Task.TaskStatus.READY)
				.setFor(new Reference(patient));
		deleted = myTaskDao.create(shared, request).getId().toUnqualifiedVersionless();
		myTaskDao.delete(deleted, request);

		var inventory = mock(DeleteFlowInventory.class);
		when(inventory.patientsWithARunningCycle()).thenReturn(List.of(patient.getIdPart()));
		var scope = mock(PatientDeletionScope.class);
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
}
