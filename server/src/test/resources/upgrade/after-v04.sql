-- Rows for a database at V4 (users, revoked tokens; the V3 seed admin, id 1, is already there). Used by `PopulatedUpgradeTest`.
-- Never edited once a migration depends on it: it describes a schema that no longer changes.
INSERT INTO users (id, "name", email, password_hash, "role", password_changed_at, language, marked_as_deleted) VALUES
    (10, 'Zoë Ångström', 'zoe@upgrade.test', '$2y$04$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'USER', 1780000000000, 'pl', FALSE),
    (11, 'Gerard Odszedł', 'gerard@upgrade.test', '$2y$04$bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'USER', 0, 'en', TRUE),
    (12, 'Olivia Żółkiewska', 'olivia@upgrade.test', '$2y$04$ccccccccccccccccccccccccccccccccccccccccccccccccccccc', 'ADMIN', 1780000001000, 'en', FALSE),
    -- Values at their limits: a 50-character name and a 254-character address.
    (13, repeat('Ż', 50), repeat('a', 241) || '@upgrade.test', repeat('x', 255), 'USER', 9223372036854775807, 'pl', FALSE);

INSERT INTO revoked_tokens (jti, expires_at) VALUES
    ('00000000-0000-0000-0000-000000000001', 4102444800000),
    ('00000000-0000-0000-0000-000000000002', 1);
