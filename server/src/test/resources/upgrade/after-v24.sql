-- Rows for a database at V24: one pending rule delivery (the outbox).
INSERT INTO toadie_outbox (id, adr_id, kind, generation, enqueued_at, attempts, next_attempt_at, last_error, resync)
VALUES (1, 100, 'RULE', 2, 1780000700000, 3, 1780000800000, 'timeout', FALSE);
