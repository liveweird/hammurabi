-- Rows for a database at V9: teams (V6), a password-reset grant (V8) and the ops telemetry (V9).
INSERT INTO teams (id, "name", description, created_at, updated_at, marked_as_deleted, manager_user_id) VALUES
    (1, 'Platform Reliability', 'Dbają o dostępność: SRE ✓', 1780000000000, 1780000001000, FALSE, 10),
    (2, 'Payments', NULL, 1780000000000, 1780000000000, FALSE, NULL),
    -- A soft-deleted team whose manager is a soft-deleted user (the lingering id the V6 comment describes).
    (3, 'Retired team', '', 1780000000000, 1780000002000, TRUE, 11);

INSERT INTO password_reset_tokens (token_hash, user_id, email, credential_revision, expires_at)
VALUES (repeat('a', 64), 10, 'zoe@upgrade.test', 0, 4102444800000);

INSERT INTO ops.telemetry_processes (id, role, instance, started_at, last_seen, build_version, build_commit, processors, heap_max_bytes, container_limit_bytes)
VALUES (1, 'server', 'pod-1', 1780000000000, 1780000900000, '1.9.6', 'abc1234', 4, 536870912, NULL);
INSERT INTO ops.telemetry_samples (resolution, ts, process_id, metric, label, n, avg, max)
VALUES (60, 1780000020000, 1, 'jvm.heap.used', '', 3, 1.5e8, 2.0e8), (3600, 1780000000000, 1, 'http.requests', 'GET /api/v1/adrs', 7, 1.5, 4);
