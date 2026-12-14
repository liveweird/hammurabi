package ch.nokillswit.infra.time

/**
 * Milliseconds in a fixed 24-hour day — for retention windows, staleness thresholds and elapsed-day
 * figures, where a constant length is the intent. Calendar-day boundaries (a DST day is 23h or 25h)
 * come from a zone-aware date library (`java.time` with the zone), never from this constant.
 */
const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

/** Milliseconds in an hour - the telemetry rollup's bucket width. */
const val MILLIS_PER_HOUR = 3_600_000L

/** Milliseconds in a minute — for minute-denominated config (intervals, grace periods, relative JQL windows). */
const val MILLIS_PER_MINUTE = 60_000L

/**
 * Milliseconds in a second - for second-denominated config read as a deadline or an interval, and for the epoch seconds
 * a protocol speaks (JWT `auth_time`, `max_age`).
 */
const val MILLIS_PER_SECOND = 1_000L
