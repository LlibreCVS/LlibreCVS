package by.devlab

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The record of upstream edits (README "Upstream edits"): every file that differs from the last squashed OpenCVS
 * import carries the `LibreCVS upstream-patch` marker (GUI Designer `.form` files excepted) and is named in the table,
 * so that an OpenCVS update knows what each edited file changes and why.
 */
class UpstreamEditsRecordTest {

    @Test
    @DisplayName("unmarked edited file fails the check")
    fun unmarkedEditedFileFailsTheCheck() {
        val problems = recordProblems(
            listOf("a/Marked.java", "a/Plain.java", "a/Panel.form"),
            mapOf("a/Marked.java" to "// $MARKER: why", "a/Plain.java" to "class Plain", "a/Panel.form" to "<form/>")::getValue,
            "| x | `a/Marked.java`, `a/Plain.java`, `a/Panel.java` and `.form` | why |",
        )

        assertEquals(listOf("a/Plain.java: no '$MARKER' marker"), problems)
    }

    @Test
    @DisplayName("edited file missing from the README fails the check")
    fun editedFileMissingFromTheReadmeFailsTheCheck() {
        val problems = recordProblems(
            listOf("a/CvsHandler.java", "a/Listed.java"),
            { "// $MARKER" },
            "| x | `a/CommandCvsHandler.java`, `.../Listed.java` | why |",
        )

        assertEquals(listOf("a/CvsHandler.java: not named in the README \"Upstream edits\" table"), problems)
    }

    @Test
    @DisplayName("complete record passes")
    fun completeRecordPasses() {
        val root = File(System.getProperty("user.dir"))
        assumeTrue(git(root, "rev-parse", "--git-dir") != null, "the sources are not a git checkout")
        val base = git(root, "log", "-1", "--format=%H", "--grep=^Squashed 'upstream/opencvs/'")?.trim().orEmpty()
        if (base.isEmpty()) {
            assumeTrue(git(root, "rev-parse", "--is-shallow-repository")?.trim() != "true", "shallow clone without the OpenCVS import")
            throw AssertionError("no \"Squashed 'upstream/opencvs/'\" commit in the history")
        }
        val files = git(root, "diff", "--name-only", base, "HEAD:upstream/opencvs")!!.lines().filter { it.isNotBlank() }
        val table = upstreamEditsTable(File(root, "README.md").readText())

        val problems = recordProblems(files, { File(root, "upstream/opencvs/$it").readText() }, table)

        assertEquals("", problems.joinToString("\n"), "${problems.size} of ${files.size} edited upstream files")
    }

    companion object {
        const val MARKER = "LibreCVS upstream-patch"

        /** One line per edited file that lacks the marker or is not named in `table`. */
        fun recordProblems(files: List<String>, contentOf: (String) -> String, table: String): List<String> =
            files.flatMap { file ->
                buildList {
                    if (!file.endsWith(".form") && MARKER !in contentOf(file)) add("$file: no '$MARKER' marker")
                    val name = file.substringAfterLast('/')
                    if (!named(name, table) && !(name.endsWith(".form") && named(name.removeSuffix(".form") + ".java", table))) {
                        add("$file: not named in the README \"Upstream edits\" table")
                    }
                }
            }

        private fun named(name: String, table: String): Boolean =
            Regex("(?<![\\w.$])" + Regex.escape(name) + "(?!\\w)").containsMatchIn(table)

        /** The table rows of the README section "Upstream edits". */
        fun upstreamEditsTable(readme: String): String =
            readme.lines()
                .dropWhile { it.trim() != "## Upstream edits" }
                .drop(1)
                .takeWhile { !it.startsWith("## ") }
                .filter { it.startsWith("|") }
                .joinToString("\n")

        private fun git(dir: File, vararg args: String): String? {
            val process = try {
                ProcessBuilder(listOf("git", "-c", "core.quotePath=false") + args).directory(dir).redirectErrorStream(false).start()
            } catch (e: Exception) {
                return null
            }
            val output = process.inputStream.bufferedReader().readText()
            process.errorStream.readAllBytes()
            process.waitFor(60, TimeUnit.SECONDS)
            return if (process.exitValue() == 0) output else null
        }
    }
}
