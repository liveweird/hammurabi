-- Rows for a database at V26: the weekly report's marker (V25) and the waivers (V26), before V27 adds the extension columns.
INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at, retry_at) VALUES (100, 1779000000000, 1780000800000, 0);

INSERT INTO adr_waivers (id, adr_id, blueprint, identifier, entity_key, entity_title, reason, requested_until, state, requested_by,
                         requested_at, decided_by, decided_at, decision_note, until, marked_as_deleted, deleted_at) VALUES
    (1, 100, 'component', 'orders', 'component:default/orders', 'Orders ✓', 'Migrating next quarter', '2027-03-31', 'REQUESTED', 10,
     1780000800000, NULL, NULL, NULL, NULL, FALSE, NULL),
    (2, 100, 'component', 'billing', 'component:default/billing', NULL, repeat('r', 2000), '2027-01-31', 'APPROVED', 10,
     1780000800000, 12, 1780000850000, 'Granted', '2027-01-31', FALSE, NULL),
    -- A tombstone: the reason and the title are wiped, the row stays.
    (3, 100, 'component', 'legacy', 'component:default/legacy', NULL, '', '2027-01-31', 'REJECTED', 10,
     1780000800000, 12, 1780000860000, 'No', NULL, TRUE, 1780000870000);
UPDATE adrs SET waiver_revision = 3 WHERE id = 100;
