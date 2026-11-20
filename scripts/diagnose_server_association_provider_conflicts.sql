-- Read-only, point-in-time diagnostic.  A zero result is not a migration fence.
-- Use a read-only account and a database-side statement timeout.  Do not print IDs.
SELECT 'tool' AS entity_type, EXISTS (
    SELECT 1 FROM clever_tool AS federated
    INNER JOIN clever_local_tool AS local_entity ON federated.id = local_entity.id
) AS has_conflict
UNION ALL
SELECT 'resource', EXISTS (
    SELECT 1 FROM clever_resource AS federated
    INNER JOIN clever_local_resource AS local_entity ON federated.id = local_entity.id
)
UNION ALL
SELECT 'prompt', EXISTS (
    SELECT 1 FROM clever_prompt AS federated
    INNER JOIN clever_local_prompt AS local_entity ON federated.id = local_entity.id
);
