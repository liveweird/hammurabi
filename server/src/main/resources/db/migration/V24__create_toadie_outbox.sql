-- The delivery outbox of the conformance rules (1.4.0, `.claude/docs/adr-model.md` "Applies to and enforcement", "Delivery").
--
-- `adrs.rule_activated_at` is the "pushed once" marker: the instant an ADR was first ACTIVE with a scope. Only such an ADR is ever sent
-- to Toadie (and every later change of it, a withdrawal or a delete included, is sent too); it never resets. Set by the write that makes
-- an ADR ACTIVE with a scope; the backfill below marks the ADRs that already are (or went on to be) ACTIVE with a scope before this
-- migration, which is the only way an ADR can be ACTIVE with a scope without a marker. WITHDRAWN is deliberately NOT backfilled: it is
-- reachable from IN_REVIEW, so a withdrawn ADR with a scope may never have been ACTIVE. The resync runs the same statement
-- (`toadie/ToadieOutbox.kt`), so an ADR left unmarked after a rollback to an older build heals at the next resync.
-- `adrs.rule_delivered_revision` is the last revision Toadie ACKNOWLEDGED (applied or not): a Toadie 404 on a rule that was delivered is
-- an outage of Toadie, not "never pushed".
ALTER TABLE adrs
    ADD COLUMN rule_activated_at BIGINT,
    ADD COLUMN rule_delivered_revision BIGINT;

UPDATE adrs SET rule_activated_at = status_changed_at
WHERE scope_query IS NOT NULL AND status IN ('ACTIVE', 'EXPIRED', 'SUPERSEDED') AND rule_activated_at IS NULL;

CREATE INDEX idx_adrs_rules ON adrs (id) WHERE rule_activated_at IS NOT NULL;

-- One row per (ADR, kind) owed to Toadie: written in the SAME transaction as the change it announces (`adrs/AdrRules.kt`), leased and
-- settled by the sweep (`toadie/ToadieOutbox.kt`). `kind` is RULE today (WAIVERS arrives with a later phase). `generation` grows with
-- every re-enqueue, so a settle that carries an older generation deletes nothing and the newer change survives. `last_error` is a
-- failure CODE only (never a message, a body or a URL). `resync` is true for a row the periodic resync added and false for a row a real
-- change wrote: the lease serves real changes first, so a resync of a large log never delays one. Hard delete: an operational queue,
-- not history (`persistence.md`).
CREATE TABLE toadie_outbox (
    id              BIGSERIAL PRIMARY KEY,
    adr_id          INTEGER     NOT NULL REFERENCES adrs (id) ON DELETE CASCADE,
    kind            VARCHAR(10) NOT NULL,
    generation      BIGINT      NOT NULL DEFAULT 1,
    enqueued_at     BIGINT      NOT NULL,
    attempts        INTEGER     NOT NULL DEFAULT 0,
    next_attempt_at BIGINT      NOT NULL,
    last_error      VARCHAR(32),
    resync          BOOLEAN     NOT NULL DEFAULT false,
    CONSTRAINT uq_toadie_outbox_adr_kind UNIQUE (adr_id, kind)
);

CREATE INDEX idx_toadie_outbox_due ON toadie_outbox (resync, next_attempt_at);
