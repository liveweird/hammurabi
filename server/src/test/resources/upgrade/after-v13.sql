-- Rows for a database at V13: ADRs with their participants, history, discussion and tags, in every lifecycle state.
INSERT INTO adrs (id, "number", "name", problem, context, decision, alternatives, consequences, status, expires_on, revision,
                  created_by, created_at, updated_at, status_changed_at, marked_as_deleted) VALUES
    -- 20,000 characters of Polish diacritics in the problem: the Markdown fields' limit.
    (100, 1, 'Żółw jako wzorzec nazewnictwa', repeat('ż', 20000), 'Kontekst', 'We use PostgreSQL ✓', '', '', 'ACTIVE', '2027-06-30', 3,
     10, 1780000000000, 1780000300000, 1780000300000, FALSE),
    (101, 2, 'Use PostgreSQL for the registry', 'Where do we store it?', '', '', '', '', 'IN_REVIEW', NULL, 2,
     12, 1780000010000, 1780000200000, 1780000200000, FALSE),
    (102, 3, 'Adopt the old queue', 'Messaging', 'ctx', 'decided', 'alt', 'cons', 'SUPERSEDED', '2026-01-31', 5,
     10, 1780000020000, 1780000400000, 1780000400000, FALSE),
    (103, 4, 'Cache the directory', 'Slow lookups', '', '', '', '', 'SOLUTION_DRAFT', NULL, 1,
     10, 1780000030000, 1780000030000, 1780000030000, FALSE),
    (104, 5, 'Deleted proposal', 'Never mind', '', '', '', '', 'PROBLEM_RAISED', NULL, 1,
     10, 1780000040000, 1780000050000, 1780000040000, TRUE),
    (105, 6, 'Adopt the new queue', 'Messaging again', '', 'decided', '', '', 'ACTIVE', NULL, 4,
     12, 1780000060000, 1780000500000, 1780000500000, FALSE),
    -- A 120-character name, and an ADR the expiry sweep moved on.
    (106, 7, repeat('N', 120), 'Old rule', '', 'decided', '', '', 'EXPIRED', '2026-02-28', 6,
     10, 1780000070000, 1780000600000, 1780000600000, FALSE),
    -- A withdrawn ADR (V24 must not stamp it even with a scope) and a soft-deleted ACTIVE one (V24 does not look at the flag).
    (107, 8, 'Withdrawn idea', 'Dropped', '', '', '', '', 'WITHDRAWN', NULL, 2,
     10, 1780000080000, 1780000700000, 1780000700000, FALSE),
    (108, 9, 'Deleted active decision', 'Gone', '', 'decided', '', '', 'ACTIVE', NULL, 3,
     10, 1780000090000, 1780000800000, 1780000800000, TRUE);

INSERT INTO adr_participants (adr_id, user_id, role, added_at, added_by) VALUES
    (100, 10, 'DRIVER', 1780000000000, 10), (100, 12, 'APPROVER', 1780000000000, 10),
    (100, 1, 'CONTRIBUTOR', 1780000000000, 10), (100, 11, 'INFORMED', 1780000000000, 10),
    (101, 12, 'DRIVER', 1780000010000, 12), (101, 10, 'APPROVER', 1780000010000, 12),
    (102, 10, 'DRIVER', 1780000020000, 10), (102, 12, 'APPROVER', 1780000020000, 10),
    (103, 10, 'DRIVER', 1780000030000, 10), (104, 10, 'DRIVER', 1780000040000, 10),
    (105, 12, 'DRIVER', 1780000060000, 12), (105, 10, 'APPROVER', 1780000060000, 12),
    (106, 10, 'DRIVER', 1780000070000, 10), (107, 10, 'DRIVER', 1780000080000, 10), (108, 10, 'DRIVER', 1780000090000, 10);

INSERT INTO adr_events (id, adr_id, user_id, created_at, event_type, params) VALUES
    (1, 100, 10, 1780000000000, 'CREATED', '{"key":"ADR-0001","name":"Żółw jako wzorzec nazewnictwa"}'),
    (2, 100, 12, 1780000300000, 'TRANSITIONED', '{"from":"IN_REVIEW","to":"ACTIVE","reason":"Zatwierdzone ✓"}'),
    (3, 101, 12, 1780000010000, 'CREATED', '{"key":"ADR-0002","name":"Use PostgreSQL for the registry"}'),
    (4, 102, 10, 1780000020000, 'CREATED', '{"key":"ADR-0003","name":"Adopt the old queue"}'),
    -- A SYSTEM event (the expiry sweep): no actor.
    (5, 106, NULL, 1780000600000, 'TRANSITIONED', '{"from":"ACTIVE","to":"EXPIRED"}'),
    (6, 104, 10, 1780000050000, 'UPDATED', '{"changed":"name","name.from":"Proposal","name.to":"Deleted proposal"}');

INSERT INTO adr_discussion (id, adr_id, kind, status, body, resolution, author_id, created_at, edited_at, state_changed_by,
                            state_changed_at, marked_as_deleted, deleted_at) VALUES
    (1, 100, 'COMMENT', NULL, 'Wygląda dobrze 👍', '', 10, 1780000100000, NULL, NULL, NULL, FALSE, NULL),
    -- The body at its limit.
    (2, 101, 'QUESTION', 'OPEN', repeat('b', 10000), '', 12, 1780000110000, NULL, NULL, NULL, FALSE, NULL),
    (3, 100, 'ISSUE', 'RESOLVED', 'Brakuje indeksu', 'Fixed in the next revision', 12, 1780000120000, 1780000125000, 10, 1780000130000, FALSE, NULL),
    (4, 100, 'ESCALATION', 'OPEN', 'Needs the board', '', 1, 1780000140000, NULL, NULL, NULL, FALSE, NULL),
    (5, 101, 'QUESTION', 'ANSWERED', 'Which version?', repeat('r', 2000), 10, 1780000150000, NULL, 12, 1780000160000, FALSE, NULL),
    -- A tombstone: the text is gone, the row, its kind, author and creation instant stay.
    (6, 100, 'COMMENT', NULL, '', '', 10, 1780000170000, NULL, NULL, NULL, TRUE, 1780000180000);

INSERT INTO tag_categories ("name", description, revision, created_at, updated_at, marked_as_deleted)
VALUES ('Quality', 'Quality attributes', 2, 1780000000000, 1780000001000, FALSE);
INSERT INTO tags (category_id, "name", marked_as_deleted) VALUES
    ((SELECT id FROM tag_categories WHERE "name" = 'Quality'), 'resilience', FALSE),
    -- A RETIRED tag the ADRs below still carry.
    ((SELECT id FROM tag_categories WHERE "name" = 'Quality'), 'obsolete', TRUE);
INSERT INTO adr_tags (adr_id, tag_id, added_at, added_by) VALUES
    (100, (SELECT id FROM tags WHERE "name" = 'data'), 1780000000000, 10),
    (100, (SELECT id FROM tags WHERE "name" = 'security'), 1780000000000, 10),
    (100, (SELECT id FROM tags WHERE "name" = 'obsolete'), 1780000000000, 10),
    (101, (SELECT id FROM tags WHERE "name" = 'data'), 1780000010000, 12),
    (105, (SELECT id FROM tags WHERE "name" = 'resilience'), 1780000060000, 12);
