package ch.nokillswit.adrs

import io.ktor.resources.Resource
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/adrs")
class AdrsRoute {
    /** `GET /adrs/export` (0.8.0): a ZIP of Markdown files for the ADRs matching the list's filters; a literal, so it beats `{id}`. */
    @Serializable
    @Resource("export")
    class Export(val parent: AdrsRoute = AdrsRoute())

    /** `GET /adrs/overview` (0.9.0): the decision log; a literal, so it beats `{id}`. */
    @Serializable
    @Resource("overview")
    class Overview(val parent: AdrsRoute = AdrsRoute())

    /** `GET /adrs/my-work`: the caller's personal ADR queues and recent activity. */
    @Serializable
    @Resource("my-work")
    class MyWork(val parent: AdrsRoute = AdrsRoute())

    @Serializable
    @Resource("{id}")
    class Id(val parent: AdrsRoute = AdrsRoute(), val id: UInt) {
        @Serializable
        @Resource("transitions")
        class Transitions(val parent: Id)

        @Serializable
        @Resource("participants")
        class Participants(val parent: Id)

        @Serializable
        @Resource("tags")
        class Tags(val parent: Id)

        @Serializable
        @Resource("supersedes")
        class Supersedes(val parent: Id)

        /** `PUT /adrs/{id}/enforcement` (1.4.0): the scope, its enforcement and the overrides. */
        @Serializable
        @Resource("enforcement")
        class Enforcement(val parent: Id)

        @Serializable
        @Resource("successor")
        class Successor(val parent: Id) {
            /** `POST /adrs/{id}/successor/accept` (1.0.0): the predecessor's Approver accepts its pending successor. */
            @Serializable
            @Resource("accept")
            class Accept(val parent: Successor)
        }

        @Serializable
        @Resource("events")
        class Events(val parent: Id)

        /** `GET /adrs/{id}/export` (0.8.0): the ADR as one Markdown file. */
        @Serializable
        @Resource("export")
        class Export(val parent: Id)

        @Serializable
        @Resource("discussion")
        class Discussion(val parent: Id) {
            @Serializable
            @Resource("{entryId}")
            class Entry(val parent: Discussion, val entryId: UInt) {
                @Serializable
                @Resource("state")
                class State(val parent: Entry)
            }
        }
    }
}
