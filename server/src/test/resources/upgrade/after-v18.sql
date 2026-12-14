-- Rows for a database at V18: successor links (V14, before the V19 backfill reads them), lenses with the OLD filter names (V16, before
-- V20 renames them), notifications and their preferences (V17) and an expiry reminder (V18).
-- 105 superseded 102 and was activated (its SUCCESSOR_ACTIVATED event is the "link in effect"); 103 still only DRAFTS a replacement of 101.
UPDATE adrs SET supersedes_id = 102 WHERE id = 105;
UPDATE adrs SET supersedes_id = 101 WHERE id = 103;
INSERT INTO adr_events (id, adr_id, user_id, created_at, event_type, params) VALUES
    (20, 105, 12, 1780000500000, 'SUCCESSOR_ACTIVATED', '{"key":"ADR-0003","name":"Adopt the old queue"}'),
    (21, 103, 10, 1780000040000, 'SUCCESSOR_LINKED', '{"key":"ADR-0002","name":"Use PostgreSQL for the registry"}');

INSERT INTO lenses (id, "name", visibility, filters, created_by, created_at, updated_at, marked_as_deleted) VALUES
    (1, 'Moje ADR-y', 'PRIVATE', '{"participant":"10","role":"DRIVER","status":["ACTIVE"],"supersedes":"true","supersededBy":"false"}',
     10, 1780000000000, 1780000000000, FALSE),
    (2, 'Domain: data', 'PUBLIC', '{"tag":["data"],"status":["ACTIVE","IN_REVIEW"],"hasOpenIssues":"true"}',
     12, 1780000000000, 1780000001000, FALSE),
    (3, 'Stary', 'PRIVATE', '{"participant":"1","role":"APPROVER"}', 10, 1780000000000, 1780000000000, TRUE);

INSERT INTO notifications (id, recipient_id, notification_type, actor_id, adr_id, other_adr_id, detail, created_at, seen_at, emailed_at) VALUES
    (1, 10, 'ROLE_ASSIGNED', 12, 100, NULL, 'DRIVER', 1780000000000, NULL, NULL),
    (2, 10, 'STATUS_CHANGED', 12, 100, NULL, 'ACTIVE', 1780000300000, 1780000310000, 1780000320000),
    (3, 12, 'ADR_SUPERSEDED', NULL, 102, 105, NULL, 1780000500000, NULL, 1780000505000),
    (4, 12, 'DISCUSSION_POSTED', 10, 101, NULL, 'QUESTION', 1780000110000, NULL, NULL);
INSERT INTO user_notification_preferences (user_id, notification_type, channel)
VALUES (10, 'ROLE_ASSIGNED', 'EMAIL'), (10, 'STATUS_CHANGED', 'IN_APP'), (12, 'ADR_SUPERSEDED', 'EMAIL');
INSERT INTO adr_expiry_reminders (adr_id, expires_on, sent_at) VALUES (100, '2027-06-30', 1780000900000);
