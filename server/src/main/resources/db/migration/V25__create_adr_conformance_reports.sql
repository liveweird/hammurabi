-- The weekly conformance report's marker (1.5.0, `.claude/docs/adr-model.md` "Notifications"; V18's expiry reminder marker, same shape): one
-- row per ADR holds the period the report was last made FOR. The report pass stamps it in the same transaction as the notice it makes, and
-- reads only the ADRs whose marker is older than the current period (or absent: an ADR with no marker is due at once), so a report is made
-- once per ADR per period whatever the restarts and replicas. Periods are calendar buckets of `notifications.conformanceReport.intervalSeconds`
-- (a week by default) anchored at a Monday 00:00 UTC; `period_start` and `reported_at` are epoch millis. A report with nothing to say
-- (no non-compliant and no overdue record) is stamped as well, without a notice. `retry_at` (epoch millis, 0 = none) holds an ADR back after
-- an answer that was about ITS rule alone (Toadie holds no such rule, or answered something malformed); a row made for that failure alone
-- has `period_start` 0 and `reported_at` 0 (never reported).
--
-- Delete class (persistence.md): HARD delete. A marker is a fact about a notice already made, not a record: it goes with its ADR (ON DELETE
-- CASCADE; ADRs are only soft-deleted, so a test purge cascades).
CREATE TABLE adr_conformance_reports (
    adr_id       INTEGER PRIMARY KEY REFERENCES adrs(id) ON DELETE CASCADE,
    period_start BIGINT  NOT NULL,
    reported_at  BIGINT  NOT NULL,
    retry_at     BIGINT  NOT NULL DEFAULT 0
);
