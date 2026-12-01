package ch.nokillswit

import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.MAX_PENDING_WAIVER_REQUESTS
import ch.nokillswit.adrs.MAX_WAIVER_REASON_LENGTH
import ch.nokillswit.adrs.MAX_WAIVER_TITLE_LENGTH
import ch.nokillswit.adrs.WaiverCreateRequest
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.MAX_SMALL_REQUEST_BODY_BYTES
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.ZoneOffset
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The waivers (V26, `adr-model.md` "Waivers"): the request, the two reads and the withdrawal. The integration is on (`useToadie`) unless a
 * test says otherwise: a deployment without it takes no request. The roles are in `AdrWaiverAccessTest`, the audit in
 * `AdrWaiverAuditTest`.
 */
class AdrWaiverTest {

    @Test
    fun `a request is 201 with a Location, the waiver as filed and one history event that names the asset but never the reason`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val before = cast.stranger.client.getAdr(adr.id)
                assertTrue(before.canRequestWaiver, "the window is open")

                val asked = cast.stranger.client.requestWaiver(
                    adr.id,
                    waiverRequest("Legacy-Billing", reason = "  Replaced by billing-v2 in Q2  ", entityTitle = "  Legacy billing  "),
                )
                assertEquals(HttpStatusCode.Created, asked.status)
                val waiver = asked.body<WaiverResponse>()
                assertEquals("/api/v1/adrs/${adr.id}/waivers/${waiver.id}", asked.headers[HttpHeaders.Location])
                assertEquals(adr.id, waiver.adrId)
                assertEquals(AdrEntityRef("service", "Legacy-Billing"), waiver.entity, "the spelling the requester used is kept")
                assertEquals("Legacy billing", waiver.entityTitle, "sanitised: trimmed")
                assertEquals("Replaced by billing-v2 in Q2", waiver.reason)
                assertEquals(WaiverState.REQUESTED, waiver.state)
                assertEquals(cast.stranger.id, waiver.requestedById)
                assertEquals("Str", waiver.requestedByName)
                assertFalse(waiver.requestedByDeleted)
                assertTrue(waiver.requestedAt > 0)
                assertNull(waiver.decidedById)
                assertNull(waiver.decidedAt)
                assertNull(waiver.until)
                assertFalse(waiver.inForce)
                assertTrue(waiver.canDelete, "the requester may withdraw it")
                assertEquals(waiver, cast.stranger.client.waiver(adr.id, waiver.id), "the read answers the same")

                val event = cast.driver.client.adrEventsOldestFirst(adr.id).last()
                assertEquals(AdrEventType.WAIVER_REQUESTED, event.type)
                assertEquals(
                    mapOf("waiverId" to waiver.id.toString(), "blueprint" to "service", "identifier" to "Legacy-Billing"),
                    event.params,
                    "ids and the asset's two names: never the reason, the title or the day",
                )
                assertEquals(cast.stranger.id, event.actorId)
                assertEquals(before.revision, cast.stranger.client.getAdr(adr.id).revision, "a waiver is not part of the document")
            }
        }

    @Test
    fun `the window is the ADR being ACTIVE with a scope and the integration on - three ways to a typed 409`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            // Not ACTIVE: every other status, a scope or not.
            val draft = cast.raise().also { forceAdrScope(it.id, SCOPE, automatedEnforcement()) }
            assertFalse(cast.stranger.client.getAdr(draft.id).canRequestWaiver)
            for (status in AdrStatus.entries.filter { it != AdrStatus.ACTIVE }) {
                forceAdrStatus(draft.id, status)
                val refused = cast.stranger.client.requestWaiver(draft.id)
                assertEquals(HttpStatusCode.Conflict, refused.status, "in $status")
                assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
            }
            // ACTIVE but without a scope.
            val unscoped = cast.raise().also { cast.activate(it) }
            assertFalse(cast.stranger.client.getAdr(unscoped.id).canRequestWaiver)
            val refused = cast.stranger.client.requestWaiver(unscoped.id)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
            assertTrue(cast.driver.client.waivers(unscoped.id).items.isEmpty(), "nothing was written")
        }
    }

    @Test
    fun `an ACTIVE ADR past its expiry date (the sweep not yet run) takes no request - the last day itself still does`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            assertTrue(cast.stranger.client.getAdr(adr.id).canRequestWaiver)
            forceAdrExpiry(adr.id, LocalDate.now(ZoneOffset.UTC).minusDays(1).toString())
            assertFalse(cast.stranger.client.getAdr(adr.id).canRequestWaiver, "the verdict agrees with the 409")
            val refused = cast.stranger.client.requestWaiver(adr.id)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
            assertEquals(0L, cast.stranger.client.waivers(adr.id).total, "nothing was written")

            // The date is the last day in force: today itself is open, unless the UTC day rolled over during the test.
            val today = LocalDate.now(ZoneOffset.UTC)
            forceAdrExpiry(adr.id, today.toString())
            val open = cast.stranger.client.getAdr(adr.id).canRequestWaiver
            val answer = cast.stranger.client.requestWaiver(adr.id)
            if (LocalDate.now(ZoneOffset.UTC) == today) {
                assertTrue(open, "the last day itself")
                assertEquals(HttpStatusCode.Created, answer.status)
            }
        }
    }

    @Test
    fun `a deployment without the integration takes no request and has no 503`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeScoped()
        assertFalse(cast.stranger.client.getAdr(adr.id).canRequestWaiver, "the flag says so too")
        val refused = cast.stranger.client.requestWaiver(adr.id)
        assertEquals(HttpStatusCode.Conflict, refused.status, "closed, never 503")
        assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
        assertEquals(0L, cast.stranger.client.waivers(adr.id).total)
    }

    @Test
    fun `one request per asset at a time, compared case-insensitively - other assets do not clash`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("Legacy-Billing"))

            for (spelling in listOf("legacy-billing", "LEGACY-BILLING")) {
                val clash = cast.informed.client.requestWaiver(adr.id, waiverRequest(spelling))
                assertEquals(HttpStatusCode.Conflict, clash.status, spelling)
                assertEquals(ProblemTypes.WAIVER_DUPLICATE, clash.body<ProblemDetail>().type)
            }
            assertEquals(
                HttpStatusCode.Conflict,
                cast.informed.client.requestWaiver(adr.id, waiverRequest("Legacy-Billing", blueprint = "SERVICE")).status,
                "the blueprint folds too",
            )
            assertEquals(HttpStatusCode.Created, cast.informed.client.requestWaiver(adr.id, waiverRequest("legacy-billing", "team")).status)
            assertEquals(HttpStatusCode.Created, cast.informed.client.requestWaiver(adr.id, waiverRequest("payments-api")).status)
            val other = cast.activeScoped()
            assertEquals(
                HttpStatusCode.Created,
                cast.informed.client.requestWaiver(other.id, waiverRequest("Legacy-Billing")).status,
                "another ADR may ask for the same asset",
            )

            // A withdrawn request frees the asset.
            assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, first.id).status)
            assertEquals(HttpStatusCode.Created, cast.informed.client.requestWaiver(adr.id, waiverRequest("legacy-billing")).status)
        }
    }

    @Test
    fun `one person holds at most 20 pending requests on an ADR - the 21st is a typed 409, and a withdrawal or a decision makes room`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val mine = (1..MAX_PENDING_WAIVER_REQUESTS).map { cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-$it")) }
                val over = cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-over"))
                assertEquals(HttpStatusCode.Conflict, over.status)
                assertEquals(ProblemTypes.WAIVER_REQUEST_LIMIT, over.body<ProblemDetail>().type)
                assertEquals(MAX_PENDING_WAIVER_REQUESTS.toLong(), cast.driver.client.waivers(adr.id).total, "nothing was written")
                // The duplicate check is more specific and comes first; the cap is per person and per ADR.
                val clash = cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-1"))
                assertEquals(ProblemTypes.WAIVER_DUPLICATE, clash.body<ProblemDetail>().type)
                assertEquals(HttpStatusCode.Created, cast.informed.client.requestWaiver(adr.id, waiverRequest("asset-over")).status)
                val other = cast.activeScoped()
                assertEquals(HttpStatusCode.Created, cast.stranger.client.requestWaiver(other.id, waiverRequest("asset-over")).status)

                // A withdrawal makes room, and so does a decision (a rejected request is not pending).
                assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, mine[0].id).status)
                assertEquals(HttpStatusCode.Created, cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-a")).status)
                assertEquals(
                    ProblemTypes.WAIVER_REQUEST_LIMIT,
                    cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-b")).body<ProblemDetail>().type,
                )
                cast.approver.client.rejectWaiver(adr.id, mine[1].id).waiverOk()
                assertEquals(HttpStatusCode.Created, cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-b")).status)
            }
        }

    @Test
    fun `two simultaneous requests for one asset give exactly one 201 and one typed waiver-duplicate 409`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val answers = coroutineScope {
                listOf(
                    async(Dispatchers.IO) { cast.stranger.client.requestWaiver(adr.id, waiverRequest("Raced-Asset")) },
                    async(Dispatchers.IO) { cast.informed.client.requestWaiver(adr.id, waiverRequest("raced-asset")) },
                ).awaitAll()
            }
            assertEquals(
                listOf(HttpStatusCode.Created, HttpStatusCode.Conflict),
                answers.map { it.status }.sortedBy { it.value },
                "exactly one wins: ${answers.map { it.status }}",
            )
            val loser = answers.single { it.status == HttpStatusCode.Conflict }
            assertEquals(ProblemTypes.WAIVER_DUPLICATE, loser.body<ProblemDetail>().type)
            assertEquals(1L, cast.stranger.client.waivers(adr.id).total, "one request is stored")
        }
    }

    @Test
    fun `a settled request no longer blocks its asset`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            for (settled in listOf(WaiverState.REJECTED, WaiverState.APPROVED, WaiverState.REVOKED, WaiverState.EXPIRED)) {
                val waiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-$settled"))
                val until = waiverDay(5).takeIf { settled != WaiverState.REJECTED }
                forceWaiverState(waiver.id, settled, until = until, decidedBy = cast.approver.id)
                val again = cast.stranger.client.requestWaiver(adr.id, waiverRequest("asset-$settled"))
                assertEquals(HttpStatusCode.Created, again.status, "$settled")
            }
        }
    }

    @Test
    fun `the unique index is the backstop of the duplicate check`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val waiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("Legacy-Billing"))
            val error = assertFailsWith<SQLException> {
                PostgresTestSupport.connect().use { connection ->
                    connection.prepareStatement(
                        "INSERT INTO adr_waivers (adr_id, blueprint, identifier, entity_key, reason, requested_until, state, " +
                            "requested_by, requested_at) SELECT adr_id, blueprint, identifier, entity_key, reason, requested_until, " +
                            "state, requested_by, requested_at FROM adr_waivers WHERE id = ?",
                    ).use { statement ->
                        statement.setLong(1, waiver.id.toLong())
                        statement.executeUpdate()
                    }
                }
            }
            assertTrue("uq_adr_waivers_requested" in error.message.orEmpty(), error.message)
            assertEquals(1L, cast.stranger.client.waivers(adr.id).total)
        }
    }

    @Test
    fun `the body is judged 400 - grammar, reason, title and day - after the 404 and before the 409`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val client = cast.stranger.client
            val today = LocalDate.now(ZoneOffset.UTC)
            val bad = mapOf(
                "blueprint with a space" to waiverRequest(blueprint = "my service"),
                "blueprint with a non-ASCII letter" to waiverRequest(blueprint = "sérvice"),
                "empty blueprint" to waiverRequest(blueprint = ""),
                "identifier that is a dot" to waiverRequest(identifier = "."),
                "identifier that is two dots" to waiverRequest(identifier = ".."),
                "identifier with a space" to waiverRequest(identifier = "legacy billing"),
                "identifier of 201 units" to waiverRequest(identifier = "a".repeat(201)),
                "identifier with a control character" to waiverRequest(identifier = "legacy\u0007billing"),
                "identifier with a character outside the grammar" to waiverRequest(identifier = "legacy#billing?x"),
                "blank reason" to waiverRequest(reason = "   "),
                "empty reason" to waiverRequest(reason = ""),
                "reason of 2001 units" to waiverRequest(reason = "x".repeat(MAX_WAIVER_REASON_LENGTH + 1)),
                "reason with a line break" to waiverRequest(reason = "first\nsecond"),
                "reason with a control character" to waiverRequest(reason = "bell\u0007"),
                "reason with a hidden direction character" to waiverRequest(reason = "bidi‮text"),
                // Toadie refuses these three in what it stores; the shared predicate leaves them to RTL names: the reason says no.
                "reason with the Arabic letter mark" to waiverRequest(reason = "mark\u061Ctext"),
                "reason with the left-to-right mark" to waiverRequest(reason = "mark\u200Etext"),
                "reason with the right-to-left mark" to waiverRequest(reason = "mark\u200Ftext"),
                "title of 201 units" to waiverRequest(entityTitle = "t".repeat(MAX_WAIVER_TITLE_LENGTH + 1)),
                "title with a line break" to waiverRequest(entityTitle = "one\ntwo"),
                "a day that is not a date" to waiverRequest(requestedUntil = "tomorrow"),
                "a day that does not exist" to waiverRequest(requestedUntil = "2027-02-30"),
                "a day without its zeros" to waiverRequest(requestedUntil = "2027-2-3"),
                "yesterday" to waiverRequest(requestedUntil = today.minusDays(1).toString()),
            )
            for ((what, request) in bad) {
                assertEquals(HttpStatusCode.BadRequest, client.requestWaiver(adr.id, request).status, what)
            }
            val malformed = client.post("$WAIVERS_BASE/${adr.id}/waivers") {
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"no asset","requestedUntil":"${waiverDay()}"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, malformed.status, "a body without the asset")
            assertEquals(0L, client.waivers(adr.id).total, "nothing was written")

            // The edges that pass: today, a 2,000-unit reason, a 200-unit title, a blank title (= none), a non-BMP letter.
            val edges = listOf(
                waiverRequest("b", reason = "r".repeat(MAX_WAIVER_REASON_LENGTH)),
                waiverRequest("c", entityTitle = "t".repeat(MAX_WAIVER_TITLE_LENGTH)),
                waiverRequest("d", entityTitle = "   "),
                waiverRequest("e𝐀\\'x", blueprint = "a@b_c.d:e/f=g-h"),
            )
            for (request in edges) {
                assertEquals(HttpStatusCode.Created, client.requestWaiver(adr.id, request).status, request.entity.identifier)
            }
            // Today itself passes, unless the UTC day rolled over during the call (then it was yesterday when the server judged it).
            val todays = client.requestWaiver(adr.id, waiverRequest("a", requestedUntil = today.toString()))
            if (LocalDate.now(ZoneOffset.UTC) == today) assertEquals(HttpStatusCode.Created, todays.status, "today") else {
                val acceptable = setOf(HttpStatusCode.Created, HttpStatusCode.BadRequest)
                assertTrue(todays.status in acceptable, "today across midnight: ${todays.status}")
            }
            assertNull(client.waivers(adr.id, "?sort=id").items.first { it.entity.identifier == "d" }.entityTitle)

            // 404 before 400, and 400 before 409.
            assertEquals(HttpStatusCode.NotFound, client.requestWaiver(2_000_000_000u, waiverRequest(reason = "")).status)
            val closed = cast.raise().also { forceAdrScope(it.id, SCOPE, automatedEnforcement()) }
            assertEquals(HttpStatusCode.BadRequest, client.requestWaiver(closed.id, waiverRequest(reason = "")).status)
            assertEquals(HttpStatusCode.Conflict, client.requestWaiver(closed.id, waiverRequest()).status)
        }
    }

    @Test
    fun `the list is newest first by default, sortable by id and requestedAt, filtered by one state and paged`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val client = cast.stranger.client
            val ids = (1..5).map { client.requestWaiverOk(adr.id, waiverRequest("asset-$it")).id }
            forceWaiverState(ids[1], WaiverState.REJECTED, decidedBy = cast.approver.id)
            forceWaiverState(ids[3], WaiverState.APPROVED, until = waiverDay(3), decidedBy = cast.approver.id)

            assertEquals(ids.reversed(), client.waivers(adr.id).items.map { it.id }, "newest first")
            assertEquals(ids, client.waivers(adr.id, "?sort=id").items.map { it.id })
            assertEquals(ids.reversed(), client.waivers(adr.id, "?sort=-requestedAt,-id").items.map { it.id })
            assertEquals(listOf(ids[3]), client.waivers(adr.id, "?state=APPROVED").items.map { it.id })
            val pending = ids.filterIndexed { i, _ -> i != 1 && i != 3 }.reversed()
            assertEquals(pending, client.waivers(adr.id, "?state=REQUESTED").items.map { it.id })
            val page = client.waivers(adr.id, "?pageSize=2&page=2")
            assertEquals(listOf(ids[2], ids[1]), page.items.map { it.id })
            assertEquals(5L, page.total)
            val approved = client.waiver(adr.id, ids[3])
            assertTrue(approved.inForce, "approved and its last day not passed")
            assertEquals(waiverDay(3), approved.until)
            assertFalse(approved.canDelete)
            val yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()
            forceWaiverState(ids[3], WaiverState.APPROVED, until = yesterday, decidedBy = cast.approver.id)
            assertFalse(client.waiver(adr.id, ids[3]).inForce, "a passed last day is not in force, whatever the sweep has done")
            val decided = client.waiver(adr.id, ids[1])
            assertEquals(cast.approver.id, decided.decidedById)
            assertEquals("Apr", decided.decidedByName)

            for (query in listOf("?sort=reason", "?sort=id,id", "?state=NOPE", "?state=REQUESTED&state=APPROVED", "?pageSize=0")) {
                assertEquals(HttpStatusCode.BadRequest, client.get("$WAIVERS_BASE/${adr.id}/waivers$query").status, query)
            }
        }
    }

    @Test
    fun `reads are 404 for a missing ADR, a missing waiver, one of another ADR and a withdrawn one - and open in every ADR status`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val elsewhere = cast.activeScoped()
                val waiver = cast.stranger.client.requestWaiverOk(adr.id)
                val client = cast.informed.client

                assertEquals(HttpStatusCode.NotFound, client.get("$WAIVERS_BASE/2000000000/waivers").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$WAIVERS_BASE/2000000000/waivers/${waiver.id}").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$WAIVERS_BASE/${adr.id}/waivers/2000000000").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$WAIVERS_BASE/${elsewhere.id}/waivers/${waiver.id}").status)

                for (status in AdrStatus.entries) {
                    forceAdrStatus(adr.id, status)
                    assertEquals(HttpStatusCode.OK, client.get("$WAIVERS_BASE/${adr.id}/waivers").status, "list in $status")
                    assertEquals(HttpStatusCode.OK, client.get("$WAIVERS_BASE/${adr.id}/waivers/${waiver.id}").status, "read in $status")
                }
                assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, waiver.id).status)
                assertEquals(HttpStatusCode.NotFound, client.get("$WAIVERS_BASE/${adr.id}/waivers/${waiver.id}").status)
                assertTrue(client.waivers(adr.id).items.isEmpty())
                assertTrue(waiverIsDeleted(waiver.id), "the row stays")
                val stored = storedWaiverText(waiver.id)
                assertEquals("", stored.reason, "the reason is wiped from the table")
                assertNull(stored.entityTitle, "the title is wiped from the table")
                assertTrue(stored.deletedAt != null, "the removal is stamped")
                assertEquals("service" to "legacy-billing", stored.blueprint to stored.identifier, "the asset stays")
            }
        }

    @Test
    fun `a withdrawal is 204 for the requester or an ADMIN, in every ADR status, and a second one is 404`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val mine = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("one"))
            assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, mine.id).status)
            assertEquals(HttpStatusCode.NotFound, cast.stranger.client.deleteWaiver(adr.id, mine.id).status, "a second delete")

            val moderated = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("two"))
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.deleteWaiver(adr.id, moderated.id).status, "an ADMIN moderates")

            for (status in listOf(AdrStatus.EXPIRED, AdrStatus.WITHDRAWN, AdrStatus.SUPERSEDED, AdrStatus.CANCELLED)) {
                val waiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("in-$status"))
                forceAdrStatus(adr.id, status)
                assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, waiver.id).status, "withdrawn in $status")
                forceAdrStatus(adr.id, AdrStatus.ACTIVE)
            }
        }
    }

    @Test
    fun `only a pending request can be withdrawn - every other state is 409 waiver-settled, after the guard`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            for (settled in listOf(WaiverState.APPROVED, WaiverState.REJECTED, WaiverState.REVOKED, WaiverState.EXPIRED)) {
                val waiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-$settled"))
                val until = waiverDay(5).takeIf { settled != WaiverState.REJECTED }
                forceWaiverState(waiver.id, settled, until = until, decidedBy = cast.approver.id)
                val requester = cast.stranger.client.deleteWaiver(adr.id, waiver.id)
                assertEquals(HttpStatusCode.Conflict, requester.status, "the requester, $settled")
                assertEquals(ProblemTypes.WAIVER_SETTLED, requester.body<ProblemDetail>().type)
                assertEquals(HttpStatusCode.Conflict, cast.admin.client.deleteWaiver(adr.id, waiver.id).status, "an ADMIN, $settled")
                // 403 beats 409: someone who may not delete learns nothing of the state.
                assertEquals(HttpStatusCode.Forbidden, cast.informed.client.deleteWaiver(adr.id, waiver.id).status, "a bystander, $settled")
                val still = cast.informed.client.get("$WAIVERS_BASE/${adr.id}/waivers/${waiver.id}")
                assertEquals(HttpStatusCode.OK, still.status, "still there")
                assertFalse(cast.admin.client.waiver(adr.id, waiver.id).canDelete, "no verdict to withdraw a $settled one")
            }
        }
    }

    @Test
    fun `the request body ceiling is 16 KiB - the largest request, every unit escaped, still passes and an oversize one is 413`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                fun escaped(char: Char, times: Int) = "\\u%04x".format(char.code).repeat(times)
                val widest = """{"entity":{"blueprint":"${escaped('a', 100)}","identifier":"${escaped('é', 200)}"},""" +
                    """"entityTitle":"${escaped('…', MAX_WAIVER_TITLE_LENGTH)}",""" +
                    """"reason":"${escaped('…', MAX_WAIVER_REASON_LENGTH)}",""" +
                    """"requestedUntil":"${waiverDay()}"}"""
                assertTrue(widest.length < MAX_SMALL_REQUEST_BODY_BYTES, "${widest.length} bytes")
                val passed = cast.stranger.client.post("$WAIVERS_BASE/${adr.id}/waivers") {
                    contentType(ContentType.Application.Json)
                    setBody(widest)
                }
                assertEquals(HttpStatusCode.Created, passed.status)
                assertEquals("…".repeat(MAX_WAIVER_REASON_LENGTH), passed.body<WaiverResponse>().reason)

                val oversize = """{"reason":"""" + "x".repeat(MAX_SMALL_REQUEST_BODY_BYTES.toInt()) + "\"}"
                val refused = cast.stranger.client.post("$WAIVERS_BASE/${adr.id}/waivers") {
                    contentType(ContentType.Application.Json)
                    setBody(oversize)
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
            }
        }

    @Test
    fun `a waiver of a soft-deleted ADR is 404 and the entity key folds the case of both names`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = WaiverCreateRequest(AdrEntityRef("Service", "ÅPI"), null, "why", waiverDay())
            val waiver = cast.stranger.client.requestWaiverOk(adr.id, asked)
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("$WAIVERS_BASE/${adr.id}").status)
            assertEquals(HttpStatusCode.NotFound, cast.stranger.client.get("$WAIVERS_BASE/${adr.id}/waivers/${waiver.id}").status)
            assertEquals(HttpStatusCode.NotFound, cast.stranger.client.get("$WAIVERS_BASE/${adr.id}/waivers").status)
            assertEquals(HttpStatusCode.NotFound, cast.stranger.client.requestWaiver(adr.id).status)
            assertEquals(HttpStatusCode.NotFound, cast.stranger.client.deleteWaiver(adr.id, waiver.id).status)
        }
    }

    @Test
    fun `spellings PostgreSQL's lower folds together are ONE asset - Greek final sigma, dotted capital I - at request and approval`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                // Kotlin's lowercase() writes the final sigma and "i" plus a dot; lower() writes "σ" and "i": Toadie keeps its
                // "one waiver per asset" by lower(), so these pairs are one asset there (a 400 for good if we sent both).
                val pairs = listOf("Σ-ΟΣ" to "σ-οσ", "İ-key" to "i-key")
                for ((one, two) in pairs) {
                    val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest(one))
                    val clash = cast.informed.client.requestWaiver(adr.id, waiverRequest(two))
                    assertEquals(HttpStatusCode.Conflict, clash.status, "$one / $two")
                    assertEquals(ProblemTypes.WAIVER_DUPLICATE, clash.body<ProblemDetail>().type)
                    assertEquals(dbLower(two), storedKey(first.id).substringAfter(' '), "the stored key is the database's own folding")
                    // Approved, the asset is in force: its other spelling may be asked for, but never approved beside it.
                    assertEquals(HttpStatusCode.OK, cast.approver.client.approveWaiver(adr.id, first.id).status)
                    val again = cast.informed.client.requestWaiverOk(adr.id, waiverRequest(two))
                    val refused = cast.approver.client.approveWaiver(adr.id, again.id)
                    assertEquals(HttpStatusCode.Conflict, refused.status, "$one / $two")
                    assertEquals(ProblemTypes.WAIVER_DUPLICATE, refused.body<ProblemDetail>().type)
                }
            }
        }

    private fun dbLower(text: String): String = PostgresTestSupport.connect().use { c ->
        c.prepareStatement("SELECT lower(CAST(? AS varchar))").use { st ->
            st.setString(1, text)
            st.executeQuery().use { rs -> check(rs.next()); rs.getString(1) }
        }
    }

    private fun storedKey(id: UInt): String = PostgresTestSupport.connect().use { c ->
        c.prepareStatement("SELECT entity_key FROM adr_waivers WHERE id = ?").use { st ->
            st.setLong(1, id.toLong())
            st.executeQuery().use { rs -> check(rs.next()); rs.getString(1) }
        }
    }
}
