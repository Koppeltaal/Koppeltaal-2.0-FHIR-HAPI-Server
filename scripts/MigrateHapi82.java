import ca.uhn.fhir.jpa.migrate.DriverTypeEnum;
import ca.uhn.fhir.jpa.migrate.HapiMigrator;
import ca.uhn.fhir.jpa.migrate.SchemaMigrator;
import ca.uhn.fhir.jpa.migrate.tasks.HapiFhirJpaMigrationTasks;
import ca.uhn.fhir.util.VersionEnum;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.SQLException;
import java.util.Set;

/** PostgreSQL schema migration for existing Koppeltaal HAPI 8.2 installations. */
public class MigrateHapi82 {
	public static void main(String[] args) throws SQLException {
		if (args.length != 2 || !"--apply".equals(args[0]) || args[1].isBlank()) {
			throw new IllegalArgumentException("Usage: MigrateHapi82 --apply <expected-database-name>");
		}
		var db = new PGSimpleDataSource();
		db.setURL(required("SPRING_DATASOURCE_URL"));
		db.setUser(required("SPRING_DATASOURCE_USERNAME"));
		db.setPassword(required("SPRING_DATASOURCE_PASSWORD"));
		checkTarget(db, args[1]);

		var migrator = new HapiMigrator(SchemaMigrator.HAPI_FHIR_MIGRATION_TABLENAME, db, DriverTypeEnum.POSTGRES_9_4);
		migrator.setNoColumnShrink(true);
		migrator.setRunHeavyweightSkippableTasks(false);
		// Limit the upgrade to the known baseline, including databases with incomplete migration history.
		migrator.addTasks(new HapiFhirJpaMigrationTasks(Set.of()).getTaskList(VersionEnum.V8_2_0, VersionEnum.V9_0_0));
		migrator.createMigrationTableIfRequired();
		var result = migrator.migrate();
		System.out.println(result.summary());
		if (!result.failedTasks.isEmpty()) {
			throw new IllegalStateException("HAPI migration failed. Inspect the migration log before restarting.");
		}
	}

	private static void checkTarget(PGSimpleDataSource db, String expectedDatabase) throws SQLException {
		try (var connection = db.getConnection();
				var statement = connection.createStatement();
				var target = statement.executeQuery("""
						SELECT current_database(), current_schema(),
						       to_regclass('public.hfj_resource') IS NOT NULL
						       AND to_regclass('public.hfj_res_ver') IS NOT NULL
						       AND to_regclass('public.bt2_work_chunk') IS NOT NULL
						       AND to_regclass('public.hfj_resource_modified') IS NOT NULL
						""")) {
			if (!target.next() || !expectedDatabase.equals(target.getString(1))
					|| !"public".equals(target.getString(2)) || !target.getBoolean(3)) {
				throw new IllegalStateException("Unexpected database or missing HAPI schema");
			}
		}
	}

	private static String required(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("Missing " + name);
		}
		return value;
	}
}
