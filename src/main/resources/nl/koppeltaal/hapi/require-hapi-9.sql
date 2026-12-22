-- Fail before JPA starts on an old database. Apply scripts/MigrateHapi82.java offline.
-- These read-only checks cover required tables and columns across the upgrade.
SELECT res_type_id FROM hfj_resource_type WHERE false;
SELECT last_heartbeat FROM bt2_work_chunk WHERE false;
SELECT date_ordinal FROM hfj_idx_cmb_tok_nu WHERE false;
SELECT extra_chunk_idx FROM bt2_job_attachment WHERE false;
SELECT expansion_error FROM trm_valueset WHERE false;
