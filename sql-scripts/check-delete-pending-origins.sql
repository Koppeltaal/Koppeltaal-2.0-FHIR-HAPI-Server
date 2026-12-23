-- ==============================================================================
-- Check the resource-origin of delete-pending Tasks
-- ==============================================================================
-- Purpose: An application finds its own delete-pending Tasks through a Task
--          search only when they have the server's own Device as
--          resource-origin (ResourceOriginSearchNarrowingInterceptor). This
--          script shows whether every delete-pending Task has that origin.
--
-- Run it before deploying a version with that narrowing, and when an
-- application reports that a search does not return its delete-pending Tasks.
--
-- Read-only.
--
-- The server's Device is found by the identifier in
-- fhir.server.auditlog.observer.identifier. Pass other values than the defaults
-- with: psql ... -v observer_system=... -v observer_value=...
-- ==============================================================================

\if :{?observer_system}
\else
  \set observer_system koppeltaal-fhir
\endif
\if :{?observer_value}
\else
  \set observer_value koppeltaal-server-001
\endif

\echo '======================================================================'
\echo '  Resource-origin of delete-pending Tasks'
\echo '======================================================================'
\echo ''

\echo '1. Devices with the server identifier'
\echo '   Expected: exactly one row, with an empty res_deleted_at.'
\echo '   With more than one, the server may store its Tasks under one Device'
\echo '   and search with the other.'
\echo '----------------------------------------------------------------------'

SELECT
    'Device/' || d.fhir_id AS server_device,
    d.res_deleted_at
FROM HFJ_SPIDX_TOKEN t
JOIN HFJ_RESOURCE d ON d.res_id = t.res_id
WHERE t.res_type = 'Device'
  AND t.sp_name = 'identifier'
  AND t.sp_system = :'observer_system'
  AND t.sp_value = :'observer_value'
ORDER BY d.fhir_id;

\echo ''
\echo '2. Delete-pending Tasks per resource-origin'
\echo '   Expected: one row, with the Device of query 1 (or no rows when there'
\echo '   are no delete-pending Tasks). Tasks in any other row are not found by'
\echo '   a search of the application that owns them.'
\echo '----------------------------------------------------------------------'

SELECT
    COALESCE(o.target_resource_type || '/' || d.fhir_id, '(no resource-origin)') AS resource_origin,
    COUNT(*) AS delete_pending_tasks
FROM HFJ_SPIDX_TOKEN c
JOIN HFJ_RESOURCE task ON task.res_id = c.res_id AND task.res_deleted_at IS NULL
LEFT JOIN HFJ_RES_LINK o ON o.src_resource_id = c.res_id
    AND o.src_path = 'Task.extension(''http://koppeltaal.nl/fhir/StructureDefinition/resource-origin'')'
LEFT JOIN HFJ_RESOURCE d ON d.res_id = o.target_resource_id
WHERE c.res_type = 'Task'
  AND c.sp_name = 'code'
  AND c.sp_system = 'http://vzvz.nl/fhir/CodeSystem/koppeltaal-task-code'
  AND c.sp_value = 'delete-pending'
GROUP BY 1
ORDER BY 2 DESC;
