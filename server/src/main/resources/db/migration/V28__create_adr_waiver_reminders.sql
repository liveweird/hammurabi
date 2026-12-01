-- The waiver expiry reminder's sent marker (1.8.0, `.claude/docs/adr-model.md` "Notifications"; V18's shape, per waiver instead of per ADR):
-- one row per waiver holds the last exempt day (`until`) it was last reminded FOR. The reminder pass stamps it in the same transaction as
-- the notice it makes, and skips a waiver whose marker equals its current `until`, so a reminder is sent once per waiver per day and an
-- EXTENSION (which moves `until` on the same row) re-arms it (the marker then differs), at most once a UTC day. `sent_at` is epoch millis.
--
-- Delete class (persistence.md): HARD delete. A marker is a fact about a notice already made, not a record: it goes with its waiver (ON
-- DELETE CASCADE; a waiver is only soft-deleted while it is still a request, and ADRs soft-delete, so the cascade is for a test purge).
-- Owned by `notifications/` (`WaiverReminders`); nothing else reads or writes it. No index: the candidate scan reads `adr_waivers` and
-- probes the marker by its primary key.
CREATE TABLE adr_waiver_reminders (
    waiver_id INTEGER     PRIMARY KEY REFERENCES adr_waivers(id) ON DELETE CASCADE,
    until     VARCHAR(10) NOT NULL,
    sent_at   BIGINT      NOT NULL
);
