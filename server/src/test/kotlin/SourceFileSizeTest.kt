package ch.nokillswit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Size guard for every Kotlin file under `server/src/main/kotlin` and every non-test `.ts`/`.tsx` file under `web/src` (the generated
 * `api/schema.ts`, the changelog data and the `test/` helpers excepted): no file may exceed [MAX_LINES] lines, so a split into a thin
 * facade plus one collaborator per concern does not regrow. Lines are
 * counted exactly like `wc -l` (the number of `\n` characters), so `wc -l <file>` is the number to put in [OVERSIZED].
 *
 * Detekt has no file-length rule (`LargeClass` measures one class, and `TooManyFunctions` is off on purpose — see
 * `config/detekt/detekt.yml`), hence this test.
 *
 * The web half reads files that are not inputs of the Gradle `test` task: after a web-only edit a local `./gradlew :server:test` can be
 * UP-TO-DATE and skip this check. Deliberately not an input (it would rerun the whole suite on every web edit); `scripts/gates.sh` and CI
 * run `cleanTest`, so nothing ships unchecked.
 *
 * Policy: a NEW file stays at or under [MAX_LINES]. Today's oversized files are grandfathered in [OVERSIZED] with their
 * CURRENT size as the ceiling, and the ratchet is exact: a listed file that grew fails, a listed file that SHRANK fails
 * too ("lower the ceiling to N"), and one at or under [MAX_LINES] must be deleted from the list — so every ceiling always
 * equals the file's present size and can only go down. Raising a ceiling (or listing a new file) is a deliberate,
 * reviewed exception that the PR must justify; the default answer is to split the file by concern first.
 */
class SourceFileSizeTest {
    private fun locate(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: error("none of ${candidates.toList()} found from ${File(".").absolutePath}")

    private fun lines(file: File) = file.readBytes().count { b -> b == NEWLINE }

    private fun serverSizes(): Map<String, Int> {
        val root = locate("src/main/kotlin", "server/src/main/kotlin")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to lines(it) }
    }

    /** The SPA's own sources, keyed `web/src/<path>` (a server key never starts with `web/`); tests, fixtures and the schema are out. */
    private fun webSizes(): Map<String, Int> {
        val root = File(System.getProperty("repo.root") ?: "..", "web/src")
        assertTrue(root.isDirectory, "${root.absolutePath} not found")
        return root.walkTopDown().filter { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            file.isFile && file.extension in setOf("ts", "tsx") && ".test." !in file.name &&
                !path.startsWith("test/") && path !in DATA_FILES
        }.associate { "web/src/${it.relativeTo(root).invariantSeparatorsPath}" to lines(it) }
    }

    private fun sizes(): Map<String, Int> = serverSizes() + webSizes()

    @Test
    fun `no main source file exceeds the size threshold outside the grandfathered list`() {
        val server = serverSizes()
        val web = webSizes()
        assertTrue(server.size > MIN_FILES, "expected the server sources, found ${server.size} files")
        assertTrue(web.size > MIN_WEB_FILES, "expected the web sources, found ${web.size} files")
        val sizes = server + web
        val tooBig = sizes.filter { (file, lines) -> lines > (OVERSIZED[file] ?: MAX_LINES) }
            .map { (file, lines) -> "$file has $lines lines (limit ${OVERSIZED[file] ?: MAX_LINES})" }
        assertTrue(tooBig.isEmpty(), "split these by concern instead of growing them: $tooBig")
    }

    @Test
    fun `every grandfathered ceiling equals its file's current size`() {
        val sizes = sizes()
        val stale = OVERSIZED.keys.filter { (sizes[it] ?: 0) <= MAX_LINES }
        assertTrue(stale.isEmpty(), "delete these entries from OVERSIZED (missing or now <= $MAX_LINES lines): $stale")
        val loose = OVERSIZED.filter { (file, ceiling) -> sizes.getValue(file) < ceiling }
            .map { (file, ceiling) -> "$file: lower the ceiling from $ceiling to ${sizes.getValue(file)}" }
        assertTrue(loose.isEmpty(), "the ratchet must tighten: $loose")
    }

    private companion object {
        const val MAX_LINES = 400
        const val MIN_FILES = 60
        const val MIN_WEB_FILES = 100

        /**
         * Data, not code: `npm run gen:api` output follows the spec, and the changelog is an append-only list that every release
         * grows by one entry. Neither size is a design decision.
         */
        val DATA_FILES = setOf("api/schema.ts", "changelog/entries.ts")
        const val NEWLINE = '\n'.code.toByte()

        /**
         * Path (under `server/src/main/kotlin`, or `web/src/...`) -> its line count when the guard was added (a ceiling, never a
         * target).
         */
        val OVERSIZED = emptyMap<String, Int>()
    }
}
