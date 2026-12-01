package ch.nokillswit

import ch.nokillswit.adrs.AdrEventDescriptor
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrRole
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.notifications.Audience
import ch.nokillswit.notifications.NotificationType
import ch.nokillswit.notifications.noticeFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The event-to-notice map (`NotificationPlan.kt`): which history event makes which notice for whom, and that nothing malformed throws. */
class NotificationPlanTest {
    private fun plan(type: AdrEventType, vararg params: Pair<String, String>, adr: UInt = 7u) =
        noticeFor(adr, AdrEventDescriptor(type, params.toMap()))

    @Test
    fun `a participant event names its person and the role`() {
        val added = plan(AdrEventType.PARTICIPANT_ADDED, "userId" to "5", "name" to "X", "role" to "INFORMED")!!
        assertEquals(NotificationType.ROLE_ASSIGNED, added.type)
        assertEquals(Audience.Person(5u), added.audience)
        assertEquals("INFORMED", added.detail)
        assertEquals("APPROVER", plan(AdrEventType.PARTICIPANT_CHANGED, "userId" to "5", "from" to "INFORMED", "to" to "APPROVER")!!.detail)
        val removed = plan(AdrEventType.PARTICIPANT_REMOVED, "userId" to "5", "role" to "DRIVER")!!
        assertEquals(NotificationType.ROLE_REMOVED, removed.type)
        assertEquals("DRIVER", removed.detail)
        assertNull(plan(AdrEventType.PARTICIPANT_ADDED, "userId" to "junk", "role" to "DRIVER"), "a malformed id is no notice")
    }

    @Test
    fun `lifecycle events reach every role and carry their detail`() {
        val all = AdrRole.entries.toSet()
        assertEquals(Audience.Roles(7u, all), plan(AdrEventType.TRANSITIONED, "from" to "SOLUTION_DRAFT", "to" to "IN_REVIEW")!!.audience)
        assertEquals("IN_REVIEW", plan(AdrEventType.TRANSITIONED, "to" to "IN_REVIEW")!!.detail)
        // 0.7.0: a move back from review is "sent back"; the same target from the first status is a plain move; a reason never travels.
        val back = plan(AdrEventType.TRANSITIONED, "from" to "IN_REVIEW", "to" to "SOLUTION_DRAFT", "reason" to "free text")!!
        assertEquals("SENT_BACK", back.detail)
        assertEquals(Audience.Roles(7u, all), back.audience, "Informed included")
        assertEquals("SOLUTION_DRAFT", plan(AdrEventType.TRANSITIONED, "from" to "PROBLEM_RAISED", "to" to "SOLUTION_DRAFT")!!.detail)
        assertEquals("WITHDRAWN", plan(AdrEventType.TRANSITIONED, "from" to "ACTIVE", "to" to "WITHDRAWN", "reason" to "x")!!.detail)
        val expired = plan(AdrEventType.EXPIRED, "expiresOn" to "2026-01-01")!!
        assertEquals(NotificationType.ADR_EXPIRED, expired.type)
        assertEquals("2026-01-01", expired.detail)
        val superseded = plan(AdrEventType.SUPERSEDED, "successorId" to "9", "key" to "ADR-0009", "name" to "n")!!
        assertEquals(9u, superseded.otherAdrId)
        assertEquals(Audience.Roles(7u, all), superseded.audience)
        assertNull(plan(AdrEventType.SUPERSEDED, "successorId" to "x"))
    }

    @Test
    fun `the discussion window decides who hears of a post, and the author hears of a settled entry`() {
        val leadsAndContributors = setOf(AdrRole.DRIVER, AdrRole.APPROVER, AdrRole.CONTRIBUTOR)
        val leads = setOf(AdrRole.DRIVER, AdrRole.APPROVER)
        assertEquals(Audience.Roles(7u, leadsAndContributors), plan(AdrEventType.COMMENTED, "entryId" to "1",
            "kind" to "COMMENT")!!.audience)
        assertEquals(Audience.Roles(7u, leadsAndContributors), plan(AdrEventType.QUESTION_ASKED, "entryId" to "1",
            "kind" to "QUESTION")!!.audience)
        assertEquals(Audience.Roles(7u, leads), plan(AdrEventType.ISSUE_RAISED, "entryId" to "1", "kind" to "ISSUE")!!.audience)
        assertEquals(Audience.Roles(7u, leads), plan(AdrEventType.ESCALATED, "entryId" to "1", "kind" to "ESCALATION")!!.audience)
        val answered = plan(AdrEventType.QUESTION_ANSWERED, "entryId" to "4", "kind" to "QUESTION")!!
        assertEquals(NotificationType.DISCUSSION_SETTLED, answered.type)
        assertEquals(Audience.EntryAuthor(4u), answered.audience)
        assertEquals("ESCALATION", plan(AdrEventType.ISSUE_RESOLVED, "entryId" to "4", "kind" to "ESCALATION")!!.detail)
        assertNull(plan(AdrEventType.QUESTION_REOPENED, "entryId" to "4", "kind" to "QUESTION"))
        assertNull(plan(AdrEventType.ISSUE_REOPENED, "entryId" to "4", "kind" to "ISSUE"))
        assertNull(plan(AdrEventType.QUESTION_ANSWERED, "kind" to "QUESTION"), "an entry id is needed")
    }

    @Test
    fun `a successor event is the PREDECESSOR's notice, and the detach's mirror event makes none`() {
        val leads = setOf(AdrRole.DRIVER, AdrRole.APPROVER)
        val linked = plan(AdrEventType.SUCCESSOR_LINKED, "predecessorId" to "3", "key" to "ADR-0003", "name" to "n", adr = 8u)!!
        assertEquals(NotificationType.SUCCESSOR_LINKED, linked.type)
        assertEquals(3u, linked.adrId, "about the predecessor")
        assertEquals(8u, linked.otherAdrId, "the successor is the ADR the event was written on")
        assertEquals(Audience.Roles(3u, leads), linked.audience)
        assertEquals(NotificationType.SUCCESSOR_UNLINKED, plan(AdrEventType.SUCCESSOR_UNLINKED, "predecessorId" to "3", adr = 8u)!!.type)
        assertNull(plan(AdrEventType.SUCCESSOR_UNLINKED, "successorId" to "8", "key" to "k", "name" to "n", adr = 3u))
        assertNull(plan(AdrEventType.SUCCESSOR_ACTIVATED, "predecessorId" to "3", adr = 8u))
    }

    @Test
    fun `an acceptance is the SUCCESSOR's notice for its leads, and the predecessor's mirror event makes none`() {
        val accepted = plan(AdrEventType.SUCCESSOR_ACCEPTED, "predecessorId" to "3", "key" to "ADR-0003", "name" to "n", adr = 8u)!!
        assertEquals(NotificationType.SUCCESSOR_ACCEPTED, accepted.type)
        assertEquals(8u, accepted.adrId, "about the successor, where the recipients take part")
        assertEquals(3u, accepted.otherAdrId, "the predecessor it replaces")
        assertEquals(Audience.Roles(8u, setOf(AdrRole.DRIVER, AdrRole.APPROVER)), accepted.audience)
        assertNull(plan(AdrEventType.SUCCESSOR_ACCEPTED, "successorId" to "8", "key" to "k", "name" to "n", adr = 3u))
        assertNull(plan(AdrEventType.SUCCESSOR_ACCEPTED, "predecessorId" to "junk", adr = 8u), "a malformed id is no notice")
    }

    @Test
    fun `an ended predecessor is the SUCCESSOR's notice for its leads, carrying the predecessor's new status`() {
        val ended = plan(
            AdrEventType.PREDECESSOR_ENDED, "predecessorId" to "3", "key" to "ADR-0003", "name" to "n", "status" to "WITHDRAWN", adr = 8u,
        )!!
        assertEquals(NotificationType.PREDECESSOR_ENDED, ended.type)
        assertEquals(8u, ended.adrId, "about the successor, where the recipients take part")
        assertEquals(3u, ended.otherAdrId, "the predecessor that ended")
        assertEquals("WITHDRAWN", ended.detail)
        assertEquals(Audience.Roles(8u, setOf(AdrRole.DRIVER, AdrRole.APPROVER)), ended.audience)
        assertNull(plan(AdrEventType.PREDECESSOR_ENDED, "predecessorId" to "junk", "status" to "EXPIRED", adr = 8u), "a malformed id")
        assertNull(plan(AdrEventType.PREDECESSOR_ENDED, "status" to "EXPIRED", adr = 8u), "the predecessor is needed")
    }

    @Test
    fun `a changed expiry date is told to every role, only while the ADR is in force, and a removed one carries no detail`() {
        val all = AdrRole.entries.toSet()
        val changed = plan(
            AdrEventType.UPDATED, "changed" to "context,expiresOn", "expiresOn.from" to "2027-01-01", "expiresOn.to" to "2028-01-01",
        )!!
        assertEquals(NotificationType.EXPIRY_CHANGED, changed.type)
        assertEquals(Audience.Roles(7u, all, onlyWhile = AdrStatus.ACTIVE), changed.audience)
        assertEquals("2028-01-01", changed.detail)
        assertEquals(7u, changed.adrId)
        val removed = plan(AdrEventType.UPDATED, "changed" to "expiresOn", "expiresOn.from" to "2027-01-01")!!
        assertNull(removed.detail, "an absent side means the date was removed")
        assertEquals(NotificationType.EXPIRY_CHANGED, removed.type)
        assertEquals("2028-01-01", plan(AdrEventType.UPDATED, "changed" to "expiresOn", "expiresOn.to" to "2028-01-01")!!.detail)
        // A save that touched other fields, or a field whose name merely contains the word, tells nobody.
        assertNull(plan(AdrEventType.UPDATED, "changed" to "name,context", "name.from" to "a", "name.to" to "b"))
        assertNull(plan(AdrEventType.UPDATED, "changed" to "expiresOnSoon"))
        assertNull(plan(AdrEventType.UPDATED))
    }

    @Test
    fun `a waiver request is the leads' notice with no detail - never the asset, the reason or the requester`() {
        val request = plan(AdrEventType.WAIVER_REQUESTED, "waiverId" to "4", "blueprint" to "service", "identifier" to "legacy-billing")!!
        assertEquals(NotificationType.WAIVER_REQUESTED, request.type)
        assertEquals(7u, request.adrId)
        assertEquals(Audience.Roles(7u, setOf(AdrRole.DRIVER, AdrRole.APPROVER)), request.audience)
        assertNull(request.detail)
        assertNull(request.otherAdrId)
        assertEquals(NotificationType.WAIVER_REQUESTED, plan(AdrEventType.WAIVER_REQUESTED)!!.type, "the leads are named by role")
    }

    @Test
    fun `a waiver outcome is the REQUESTER's notice, read from the event, with the state and the day where the event has one`() {
        val shared = arrayOf("waiverId" to "4", "blueprint" to "service", "identifier" to "legacy-billing", "requesterId" to "12")
        val approved = plan(AdrEventType.WAIVER_APPROVED, *shared, "until" to "2027-06-30")!!
        assertEquals(NotificationType.WAIVER_DECIDED, approved.type)
        assertEquals(Audience.Person(12u), approved.audience)
        assertEquals("APPROVED,2027-06-30", approved.detail)
        assertEquals(7u, approved.adrId)
        assertEquals("REJECTED", plan(AdrEventType.WAIVER_REJECTED, *shared)!!.detail)
        assertEquals("REVOKED", plan(AdrEventType.WAIVER_REVOKED, *shared)!!.detail)
        val expired = plan(AdrEventType.WAIVER_EXPIRED, *shared, "until" to "2027-06-30")!!
        assertEquals("EXPIRED,2027-06-30", expired.detail)
        assertEquals(Audience.Person(12u), expired.audience)
        // A rejection and a revocation carry no day, even if a param named one.
        assertEquals("REJECTED", plan(AdrEventType.WAIVER_REJECTED, *shared, "until" to "2027-06-30")!!.detail)
        assertEquals("REVOKED", plan(AdrEventType.WAIVER_REVOKED, *shared, "until" to "2027-06-30")!!.detail)
    }

    @Test
    fun `a waiver extension is the REQUESTER's WAIVER_DECIDED notice, EXTENDED with the new day`() {
        val extended = plan(
            AdrEventType.WAIVER_EXTENDED, "waiverId" to "4", "blueprint" to "service", "identifier" to "legacy-billing",
            "requesterId" to "12", "from" to "2027-06-30", "until" to "2027-09-30",
        )!!
        assertEquals(NotificationType.WAIVER_DECIDED, extended.type)
        assertEquals(Audience.Person(12u), extended.audience)
        assertEquals("EXTENDED,2027-09-30", extended.detail, "the new day, never the one it had")
        assertEquals(7u, extended.adrId)
    }

    @Test
    fun `a waiver outcome with no requester, or a day that is not a day, never throws - no notice, or the state alone`() {
        val outcomes = listOf(
            AdrEventType.WAIVER_APPROVED, AdrEventType.WAIVER_REJECTED, AdrEventType.WAIVER_REVOKED, AdrEventType.WAIVER_EXPIRED,
            AdrEventType.WAIVER_EXTENDED,
        )
        for (type in outcomes) {
            assertNull(plan(type, "until" to "2027-06-30"), "$type needs its requester")
            assertNull(plan(type, "requesterId" to "junk", "until" to "2027-06-30"), "$type: a malformed id")
            assertNull(plan(type, "requesterId" to "-3"), "$type: a negative id")
        }
        for (day in listOf("", "soon", "2027-6-30", "2027-06-30T00:00", "2027-06-30 ", "20270630", "x".repeat(60))) {
            assertEquals("APPROVED", plan(AdrEventType.WAIVER_APPROVED, "requesterId" to "12", "until" to day)!!.detail, "day [$day]")
            assertEquals("EXPIRED", plan(AdrEventType.WAIVER_EXPIRED, "requesterId" to "12", "until" to day)!!.detail, "day [$day]")
            assertEquals("EXTENDED", plan(AdrEventType.WAIVER_EXTENDED, "requesterId" to "12", "until" to day)!!.detail, "day [$day]")
        }
        assertEquals("APPROVED", plan(AdrEventType.WAIVER_APPROVED, "requesterId" to "12")!!.detail, "no day at all")
    }

    @Test
    fun `events that notify nobody are ignored`() {
        for (type in listOf(AdrEventType.CREATED, AdrEventType.UPDATED, AdrEventType.TAGS_CHANGED, AdrEventType.SUCCESSOR_ACTIVATED)) {
            assertNull(plan(type, "userId" to "1", "predecessorId" to "2"), "$type")
        }
    }
}
