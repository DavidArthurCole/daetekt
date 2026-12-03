package dev.detekt.gradle.internal

import dev.detekt.gradle.invoke.ProfileRun
import java.io.File
import java.io.FileFilter

internal class ProfileRuns(private val runs: List<ProfileRun>, val summary: File) {

    var console: List<String> = emptyList()
        private set

    fun execute(arguments: List<String>, ignoreFailures: Boolean, invoke: (List<String>, Boolean) -> Unit) {
        val completed = mutableListOf<ProfileRun>()
        clearEarlierOutput()
        try {
            runs.forEachIndexed { index, run ->
                completed += run
                invoke(run.applyTo(arguments), ignoreFailures || index < runs.lastIndex)
            }
        } finally {
            writeSummary(completed)
        }
    }

    private fun clearEarlierOutput() {
        val runPrefix = summary.name.removeSuffix(SUMMARY_FILE_SUFFIX) + "-run"
        summary.parentFile.listFiles(FileFilter { it.isFile && it.name.startsWith(runPrefix) })
            ?.forEach { it.delete() }
    }

    private fun writeSummary(completed: List<ProfileRun>) {
        val rows = completed.mapNotNull { run ->
            val line = run.output.takeIf { it.exists() }?.useLines { lines ->
                lines.firstOrNull { it.startsWith(SUMMARY_PREFIX) }
            }
            line?.removePrefix(SUMMARY_PREFIX)?.removeSuffix(SUMMARY_SUFFIX)?.split(";")?.map { entry ->
                entry.substringBefore("=") to entry.substringAfter("=")
            }?.let { run to it }
        }
        console = rows.map { (_, values) ->
            values.filter { it.first in CONSOLE_KEYS }.joinToString("  ") { "${it.first}=${it.second}" }
        }
        val headers = rows.firstOrNull()?.second?.map { it.first }.orEmpty()
        val text = buildString {
            appendLine("# detekt profile summary")
            appendLine()
            appendLine("Runs are listed in execution order. All runs share one JVM, so later runs start warmer.")
            appendLine()
            appendLine((listOf("run") + headers + "profile").joinToString(" | ", "| ", " |"))
            appendLine((listOf("run") + headers + "profile").joinToString(" | ", "| ", " |") { "---" })
            rows.forEachIndexed { index, (run, values) ->
                val cells = listOf((index + 1).toString()) + values.map { it.second } + run.output.name
                appendLine(cells.joinToString(" | ", "| ", " |"))
            }
        }
        summary.parentFile.mkdirs()
        summary.writeText(text)
    }

    companion object {
        const val PROFILE_PROPERTY = "detekt.profile"
        private const val SUMMARY_PREFIX = "<!-- summary: "
        private const val SUMMARY_SUFFIX = " -->"
        private const val SUMMARY_FILE_SUFFIX = "-summary.md"
        private val CONSOLE_KEYS = setOf(
            "sessions",
            "total s",
            "CreateSettings s",
            "Parsing s",
            "ValidateClasspath s",
            "Analyzer s",
            "GC s",
            "heap pool peaks MB",
        )

        fun isRequested(value: String?): Boolean = value != null && value.trim() != "false"

        fun parse(value: String?, directory: File, taskName: String): ProfileRuns? {
            val trimmed = value?.trim()
            if (trimmed == null || !isRequested(value)) return null
            val counts: List<Int?> = if (trimmed.isEmpty() || trimmed == "true") {
                listOf(null)
            } else {
                trimmed.split(",").map { part ->
                    val count = part.trim().toIntOrNull()
                    require(count != null && count >= 1) {
                        "$PROFILE_PROPERTY must be 'true' or a comma separated list of session counts but was '$value'."
                    }
                    count
                }
            }
            val runs = counts.mapIndexed { index, count ->
                val label = count?.let { "sessions-$it" } ?: "configured"
                ProfileRun(count, File(directory, "$taskName-run${index + 1}-$label.md"))
            }
            return ProfileRuns(runs, File(directory, "$taskName$SUMMARY_FILE_SUFFIX"))
        }
    }
}
