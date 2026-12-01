-- Extending a waiver in force (1.8.0, `.claude/docs/adr-model.md` "Waivers"): the Approver (or ADMIN) moves an approved waiver's last
-- exempt day (`until`) later in ONE step, on the same row, so the waiver keeps its id and Toadie's set keeps its identity. `decided_by` /
-- `decided_at` / `decision_note` stay the APPROVAL's (who granted the exemption, when, and what they wrote); these three hold the LAST
-- extension (a later one overwrites them; `adr_events` keeps every one as a `WAIVER_EXTENDED` event). `extension_note` is the optional
-- note of that last extension, attributed to `extended_by` and never carried over from an earlier extender: an extension without a note
-- leaves it NULL. `extended_by` and `extended_at` are NULL together (never extended) or set together, and a note needs an extender
-- (`ck_adr_waivers_extension`). The columns are nullable with no default, so this is no table rewrite and an older build, which names
-- its columns, ignores them.
ALTER TABLE adr_waivers
    ADD COLUMN extended_by BIGINT REFERENCES users(id),
    ADD COLUMN extended_at BIGINT,
    ADD COLUMN extension_note TEXT CHECK (char_length(extension_note) <= 2000),
    ADD CONSTRAINT ck_adr_waivers_extension
        CHECK ((extended_by IS NULL) = (extended_at IS NULL) AND (extension_note IS NULL OR extended_by IS NOT NULL));
