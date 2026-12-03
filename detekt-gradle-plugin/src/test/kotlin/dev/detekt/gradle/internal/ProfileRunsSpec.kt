package dev.detekt.gradle.internal

import dev.detekt.gradle.invoke.ProfileRun
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProfileRunsSpec {

    @Test
    fun `no property and false mean no profiling`(@TempDir dir: File) {
        assertThat(ProfileRuns.parse(null, dir, "detektMain")).isNull()
        assertThat(ProfileRuns.parse("false", dir, "detektMain")).isNull()
    }

    @Test
    fun `true keeps the configured session count`() {
        val run = ProfileRun(null, File("profile.md"))

        val arguments = run.applyTo(listOf("--analysis-sessions", "2", "--debug"))

        assertThat(arguments)
            .containsExactly("--profile", File("profile.md").absolutePath, "--analysis-sessions", "2", "--debug")
    }

    @Test
    fun `a session count replaces the configured one`() {
        val run = ProfileRun(4, File("profile.md"))

        val arguments = run.applyTo(listOf("--debug", "--analysis-sessions", "2", "-no-stdlib"))

        assertThat(arguments).containsExactly(
            "--analysis-sessions",
            "4",
            "--profile",
            File("profile.md").absolutePath,
            "--debug",
            "-no-stdlib",
        )
    }

    @Test
    fun `every listed count runs once and the summary has one row per run`(@TempDir dir: File) {
        val runs = checkNotNull(ProfileRuns.parse("1, 4,1", dir, "detektMain"))
        val seen = mutableListOf<Pair<List<String>, Boolean>>()

        runs.execute(listOf("--debug"), ignoreFailures = false) { arguments, ignoreFailures ->
            seen += arguments to ignoreFailures
            val sessions = arguments[arguments.indexOf("--analysis-sessions") + 1]
            File(arguments[arguments.indexOf("--profile") + 1]).writeText(
                """
                    # detekt profile

                    <!-- summary: sessions=$sessions;total s=1.00 -->

                """.trimIndent()
            )
        }

        assertThat(seen.map { it.second }).containsExactly(true, true, false)
        assertThat(seen.map { it.first[1] }).containsExactly("1", "4", "1")
        assertThat(runs.summary.readLines().filter { it.startsWith("| ") }).containsExactly(
            "| run | sessions | total s | profile |",
            "| --- | --- | --- | --- |",
            "| 1 | 1 | 1.00 | detektMain-run1-sessions-1.md |",
            "| 2 | 4 | 1.00 | detektMain-run2-sessions-4.md |",
            "| 3 | 1 | 1.00 | detektMain-run3-sessions-1.md |",
        )
    }

    @Test
    fun `false does not request a profile`() {
        assertThat(ProfileRuns.isRequested(null)).isFalse()
        assertThat(ProfileRuns.isRequested(" false ")).isFalse()
        assertThat(ProfileRuns.isRequested("true")).isTrue()
        assertThat(ProfileRuns.isRequested("4,8")).isTrue()
    }

    @Test
    fun `output of earlier profiles of the same task is removed before the runs`(@TempDir dir: File) {
        val stale = File(dir, "detektMain-run5-sessions-8.jfr").apply { writeText("old") }
        val other = File(dir, "detektTest-run1-sessions-4.md").apply { writeText("other task") }
        val runs = checkNotNull(ProfileRuns.parse("2", dir, "detektMain"))

        runs.execute(emptyList(), ignoreFailures = false) { _, _ -> }

        assertThat(stale).doesNotExist()
        assertThat(other).exists()
    }

    @Test
    fun `a value that is not a session count is rejected`(@TempDir dir: File) {
        assertThatIllegalArgumentException().isThrownBy { ProfileRuns.parse("1,x", dir, "detektMain") }
        assertThatIllegalArgumentException().isThrownBy { ProfileRuns.parse("0", dir, "detektMain") }
    }
}
