-- Waivers (1.7.0, `.claude/docs/adr-model.md` "Waivers"): a person asks that one asset be exempt from an ADR's rule until a date; the ADR's
-- Approver (or ADMIN) decides. ONE table for the whole life of a request (the final shape of the whole feature lands here: a migration is
-- never edited after it is applied). `state` is REQUESTED, APPROVED, REJECTED, REVOKED or EXPIRED (no CHECK on an enum-valued column, the
-- Kotlin enum is the whitelist, the V5 rule): REQUESTED goes to APPROVED or REJECTED, APPROVED to REVOKED (a person) or EXPIRED (the sweep).
--
-- The asset is `blueprint` + `identifier` (Toadie's identity, validated by the entity grammar of `infra/validation/EntityGrammar.kt`) plus
-- `entity_title`, a label the requester supplied (never trusted, never used to match). `entity_key` is the case-insensitive key the
-- SERVICE computes (`lower(blueprint) || ' ' || lower(identifier)`, a space is in neither grammar), so one asset is one key whatever its
-- spelling; the database never lower-cases it itself. `requested_until` is the day the requester asked for and `until` the LAST exempt day
-- the Approver granted (UTC; both canonical ISO dates in VARCHAR(10), V10's shape: they sort chronologically and the sweep compares text).
-- `decided_by` / `decided_at` / `decision_note` hold the LAST decision (a revoke overwrites an approval; `adr_events` keeps who approved
-- and when). `reason` is one line of at most 2000 characters, `decision_note` at most 2000.
--
-- Soft delete (`marked_as_deleted`): only a request still REQUESTED can be deleted (withdrawn), by its requester or an ADMIN. Like the
-- discussion's delete (V12) it leaves a TOMBSTONE: the row, its ADR, blueprint, identifier, requester and day stay, `reason` is wiped to
-- '' and `entity_title` to NULL (the free text is really gone, not merely hidden) and `deleted_at` stamps the removal;
-- `ck_adr_waivers_tombstone` pins exactly that shape. Every other state is history and stays whole. `adr_id` cascades only for a hard
-- purge of an ADR (ADRs soft-delete today).
--
-- `uq_adr_waivers_requested` lets an asset have ONE pending request per ADR at a time (the service judges it under the ADR row lock first,
-- the typed `waiver-duplicate` 409; the index is the backstop). `idx_adr_waivers_expiry` serves the expiry sweep's scan of approved waivers
-- by their last day. `idx_adr_waivers_approved` serves the reads of one ADR's approved waivers (the set the push to Toadie sends and the
-- in-force checks).
CREATE TABLE adr_waivers (
    id SERIAL PRIMARY KEY,
    adr_id INTEGER NOT NULL REFERENCES adrs(id) ON DELETE CASCADE,
    blueprint VARCHAR(100) NOT NULL,
    identifier VARCHAR(200) NOT NULL,
    entity_key TEXT NOT NULL,
    entity_title VARCHAR(200),
    reason TEXT NOT NULL CHECK (char_length(reason) <= 2000),
    requested_until VARCHAR(10) NOT NULL CHECK (requested_until ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    state VARCHAR(10) NOT NULL,
    requested_by BIGINT NOT NULL REFERENCES users(id),
    requested_at BIGINT NOT NULL,
    decided_by BIGINT REFERENCES users(id),
    decided_at BIGINT,
    decision_note TEXT CHECK (char_length(decision_note) <= 2000),
    until VARCHAR(10) CHECK (until ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    marked_as_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    deleted_at BIGINT,
    CONSTRAINT ck_adr_waivers_decision CHECK ((decided_by IS NULL) = (decided_at IS NULL)),
    CONSTRAINT ck_adr_waivers_reason CHECK (marked_as_deleted OR char_length(reason) >= 1),
    CONSTRAINT ck_adr_waivers_tombstone
        CHECK ((deleted_at IS NOT NULL) = marked_as_deleted
               AND (NOT marked_as_deleted OR (reason = '' AND entity_title IS NULL)))
);

-- The page of one ADR's waivers.
CREATE INDEX idx_adr_waivers_adr ON adr_waivers (adr_id, id);
-- One pending request per asset per ADR (the backstop of the service's check under the ADR row lock).
CREATE UNIQUE INDEX uq_adr_waivers_requested ON adr_waivers (adr_id, entity_key) WHERE state = 'REQUESTED' AND NOT marked_as_deleted;
-- The expiry sweep's candidate scan: approved waivers by their last exempt day.
CREATE INDEX idx_adr_waivers_expiry ON adr_waivers (until) WHERE state = 'APPROVED' AND NOT marked_as_deleted;
-- One ADR's approved waivers (the set pushed to Toadie, the in-force checks), by their last day.
CREATE INDEX idx_adr_waivers_approved ON adr_waivers (adr_id, until) WHERE state = 'APPROVED' AND NOT marked_as_deleted;

-- The per-ADR waiver-set revision of the push to Toadie (`PUT .../rules/{key}/waivers`, a later commit of this release): bumped by one
-- under the ADR row lock by every change of the set of approved waivers, so it is monotonic whoever writes. 0 = the ADR never had one. A constant default is no table
-- rewrite (Postgres 11+), and the inline CHECK keeps it that way.
ALTER TABLE adrs ADD COLUMN waiver_revision BIGINT NOT NULL DEFAULT 0 CHECK (waiver_revision >= 0);
