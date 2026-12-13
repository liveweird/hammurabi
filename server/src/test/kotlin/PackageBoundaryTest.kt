package ch.nokillswit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The one-way package layering (CLAUDE.md "Package layout", checkup D5): everything under `infra/` is the foundation every feature
 * builds on, so it never references a feature package (`teams`, `users`, `auth`, `authz`, `telemetry`). `audit` (the cross-cutting
 * audit trail) and `plugins` (Ktor wiring: `respondProblem`) are not features and stay open to `infra`. The composition root is the one
 * documented exception ([infraCompositionRoot]): the DB/bootstrap wiring MUST construct the feature services it publishes on
 * `Application.attributes`, so exactly those two files may name exactly those packages. `telemetry/` is the top layer (an observer of
 * every lower one): nothing else names it. A plain source scan (no Docker, no classpath tricks): any non-comment line of a file in
 * the lower package that mentions an upper package by its qualified name (an import, a wildcard import or an inline reference) is a
 * violation.
 */
class PackageBoundaryTest {
    private val sourceRoot: File by lazy {
        val root = File(System.getProperty("repo.root") ?: "..", "server/src/main/kotlin")
        assertTrue(root.isDirectory, "${root.absolutePath} not found")
        root
    }

    private val mainSources: List<File> by lazy { sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    /** The file's path under `server/src/main/kotlin` (`infra/db/Database.kt`): exemptions are keyed by it, never by a bare file name. */
    private fun File.relativePath(): String = relativeTo(sourceRoot).invariantSeparatorsPath

    /**
     * Composition-root exceptions to "infra never references a feature": `infra/db/Database.kt` builds and publishes the feature
     * services (`teams`, `users`, `auth`), `infra/db/Bootstrap.kt` seeds the admin through `users` and
     * `infra/db/ToadieConformanceGateway.kt` and `infra/db/ToadieRuleSource.kt` join `adrs` and `toadie`. Keyed by path under
     * `server/src/main/kotlin`, valued by the feature packages that file may import;
     * a listed package the file no longer uses fails the test (a stale exception is dead permission).
     */
    private val infraCompositionRoot: Map<String, Set<String>> = mapOf(
        "infra/db/Database.kt" to setOf("adrs", "auth", "lenses", "notifications", "tags", "teams", "toadie", "users"),
        "infra/db/Bootstrap.kt" to setOf("users"),
        // The adapter between `adrs/`'s `ConformanceGateway` and `toadie/`'s client (neither may name the other); it holds no service.
        "infra/db/ToadieConformanceGateway.kt" to setOf("adrs", "toadie"),
        // The same for the outbox sweep's view of an ADR (`toadie/`'s `RuleSource` over `adrs/`'s `AdrRuleReader`).
        "infra/db/ToadieRuleSource.kt" to setOf("adrs", "toadie"),
    )

    private val featurePackages = listOf(
        "adrs", "lenses", "notifications", "tags", "teams", "toadie", "users", "auth", "authz", "telemetry",
    )

    private fun packageOf(text: String): String? =
        text.lineSequence().firstOrNull { it.startsWith("package ") }?.removePrefix("package ")?.trim()

    /** True when [text] declares the feature's own package or one of its subpackages (`ch.nokillswit.auth.sso` belongs to `auth`). */
    private fun belongsTo(text: String, feature: String): Boolean =
        packageOf(text)?.let { it == "ch.nokillswit.$feature" || it.startsWith("ch.nokillswit.$feature.") } == true

    private fun isComment(line: String): Boolean = line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    /** `line number: line` of every code line in [text] that names one of [forbidden] (`metrics`, `reports`, ...) by qualified package. */
    private fun forbiddenReferences(text: String, forbidden: List<String>): List<String> {
        val pattern = Regex("""\bch\.nokillswit\.(${forbidden.joinToString("|")})\b""")
        return text.lineSequence().withIndex()
            .filter { (_, line) -> !isComment(line) && pattern.containsMatchIn(line) }
            .map { (index, line) -> "${index + 1}: ${line.trim()}" }
            .toList()
    }

    @Test
    fun `no package outside telemetry references telemetry`() {
        // telemetry/ is the top layer (an observer of every lower one): it reaches `plugins` and `infra/db` through attribute
        // keys, so those seams never name it. The scan must see the package, or an empty result proves nothing.
        assertTrue(mainSources.any { packageOf(it.readText()) == "ch.nokillswit.telemetry" }, "no source declares ch.nokillswit.telemetry")
        val violations = mainSources.flatMap { file ->
            val text = file.readText()
            if (packageOf(text) == "ch.nokillswit.telemetry") {
                emptyList()
            } else {
                forbiddenReferences(text, listOf("telemetry")).map { "${file.name} $it" }
            }
        }
        assertEquals(emptyList(), violations)
    }

    private fun infraSources(): List<Pair<File, String>> = mainSources.mapNotNull { file ->
        val text = file.readText()
        if (packageOf(text)?.startsWith("ch.nokillswit.infra") == true) file to text else null
    }

    @Test
    fun `infra never references a feature package outside the composition root`() {
        val infra = infraSources()
        assertTrue(infra.size > 20, "the scan saw only ${infra.size} infra sources")
        val violations = infra.flatMap { (file, text) ->
            val allowed = infraCompositionRoot[file.relativePath()].orEmpty()
            forbiddenReferences(text, featurePackages - allowed).map { "${file.name} $it" }
        }
        assertEquals(emptyList(), violations)
    }

    @Test
    fun `every composition-root exception is still used`() {
        val infra = infraSources().associate { (file, text) -> file.relativePath() to text }
        for ((name, allowed) in infraCompositionRoot) {
            val text = infra[name] ?: error("composition-root file $name is not under infra/")
            for (pkg in allowed) {
                assertTrue(forbiddenReferences(text, listOf(pkg)).isNotEmpty(), "$name no longer references $pkg: drop the exception")
            }
        }
    }

    /** The packages that own a domain and its routes; `authz`, `plugins` and `audit` are the cross-cutting seams they reach. */
    private val domainFeatures = listOf("adrs", "auth", "lenses", "notifications", "tags", "teams", "users")

    /** The domain features each domain feature names in code (an import or an inline qualified reference), by package. */
    private fun domainDependencies(): Map<String, Set<String>> = domainFeatures.associateWith { feature ->
        mainSources.filter { belongsTo(it.readText(), feature) }.flatMap { file ->
            (domainFeatures - feature).filter { forbiddenReferences(file.readText(), listOf(it)).isNotEmpty() }
        }.toSet()
    }

    @Test
    fun `the domain features form no import cycle`() {
        // `users` and `auth` used to import each other (C-DRY-5); layering is users, then auth / teams / tags, then adrs, then
        // lenses / notifications. `authz` and `plugins` are deliberately outside this rule: they sit beside `users` (the role enum,
        // the rate buckets) and are not domains.
        val dependencies = domainDependencies()
        assertTrue(dependencies.getValue("auth").contains("users"), "the scan must see auth naming users, or an empty graph proves nothing")
        val cycles = mutableListOf<String>()
        fun visit(feature: String, path: List<String>) {
            if (feature in path) {
                cycles += (path.dropWhile { it != feature } + feature).joinToString(" -> ")
                return
            }
            dependencies.getValue(feature).forEach { visit(it, path + feature) }
        }
        domainFeatures.forEach { visit(it, emptyList()) }
        assertEquals(emptyList(), cycles.distinct())
    }

    /**
     * The feature-to-feature edges that exist (C-GATE-6), by importing feature. A NEW edge among the [domainFeatures] fails the test
     * below (a new feature package must be added to [domainFeatures] to be covered): it is a design decision (does the dependency belong
     * in `infra/`, behind an interface the importing side owns, as `ConformanceGateway` is?), so adding one is a reviewed change to this
     * list, with its reason in the commit. An edge that no longer exists must be dropped.
     */
    private val allowedDomainEdges: Map<String, Set<String>> = mapOf(
        "adrs" to setOf("users", "tags"),
        "auth" to setOf("users"),
        "lenses" to setOf("adrs", "users"),
        "notifications" to setOf("adrs", "users"),
        "teams" to setOf("users"),
    )

    @Test
    fun `no domain feature takes a new dependency on another`() {
        val actual = domainDependencies()
        val added = actual.flatMap { (feature, targets) -> (targets - allowedDomainEdges[feature].orEmpty()).map { "$feature -> $it" } }
        assertEquals(emptyList(), added, "a new feature-to-feature import: justify it and add it to allowedDomainEdges")
        val gone = allowedDomainEdges.flatMap { (feature, targets) -> (targets - actual.getValue(feature)).map { "$feature -> $it" } }
        assertEquals(emptyList(), gone, "these allowed edges no longer exist: drop them from allowedDomainEdges")
    }

    @Test
    fun `toadie reaches infra and the cross-cutting seams, never a domain feature, and no domain feature reaches toadie`() {
        // toadie/ (1.4.0, the conformance client) is a sibling of infra/outbound: it may import infra/, audit, plugins and authz, but
        // not adrs/ (the ADR side reaches it through an interface it owns, `ConformanceGateway`, wired in the composition root).
        val toadie = mainSources.filter { packageOf(it.readText()) == "ch.nokillswit.toadie" }
        assertTrue(toadie.size >= 5, "the scan saw only ${toadie.size} toadie sources")
        val outward = toadie.flatMap { file ->
            forbiddenReferences(file.readText(), domainFeatures + "telemetry").map { "${file.name} $it" }
        }
        assertEquals(emptyList(), outward)
        val inward = mainSources.filter { file -> domainFeatures.any { belongsTo(file.readText(), it) } }
            .flatMap { file -> forbiddenReferences(file.readText(), listOf("toadie")).map { "${file.name} $it" } }
        assertEquals(emptyList(), inward)
    }

    @Test
    fun `a subpackage of a feature is scanned as that feature`() {
        // auth/sso/ (1.9.0) declares ch.nokillswit.auth.sso: an exact package match would leave it out of every domain rule above.
        val sso = "package ch.nokillswit.auth.sso\n\nimport ch.nokillswit.users.MAX_SSO_SUBJECT_LENGTH"
        assertTrue(belongsTo(sso, "auth") && !belongsTo(sso, "users") && !belongsTo(sso, "authz"))
        assertTrue(belongsTo("package ch.nokillswit.auth", "auth") && !belongsTo("package ch.nokillswit.authz", "auth"))
        assertTrue(mainSources.any { belongsTo(it.readText(), "auth") && packageOf(it.readText()) == "ch.nokillswit.auth.sso" })
        assertTrue(domainDependencies().getValue("auth").contains("users"))
    }

    @Test
    fun `the scan flags imports, wildcard imports and inline references but not comments`() {
        val source = """
            package ch.nokillswit.infra

            import ch.nokillswit.teams.TeamService
            import ch.nokillswit.users.*
            // import ch.nokillswit.teams.InComment
             * ch.nokillswit.users.InKdoc
            val x = ch.nokillswit.teams.Other()
            import ch.nokillswit.teamsx.NotThePackage
        """.trimIndent()
        assertEquals(
            listOf(
                "3: import ch.nokillswit.teams.TeamService",
                "4: import ch.nokillswit.users.*",
                "7: val x = ch.nokillswit.teams.Other()",
            ),
            forbiddenReferences(source, listOf("teams", "users")),
        )
    }
}
