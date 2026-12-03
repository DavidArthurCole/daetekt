@file:Suppress("ForbiddenMethodCall")

package dev.detekt.cli

import dev.detekt.test.utils.NullPrintStream
import dev.detekt.tooling.api.DetektProvider
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.system.exitProcess

private const val MARKER = "SESSION_BENCHMARK"
private const val MEASURED_RUNS = 3
private const val BYTES_PER_MB = 1024 * 1024
private const val NANOS_PER_MILLI = 1_000_000
private const val MILLIS_PER_SECOND = 1000.0
private val SESSION_COUNTS = listOf(1, 2, 4, 8)

private class Measurement(val wallMillis: Long, val peakHeapMb: Long, val issues: Int)

fun main(args: Array<String>) {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=') }
    if (options["mode"] == "child") {
        runChild(options)
    } else {
        runParent(options)
    }
}

private fun runChild(options: Map<String, String>) {
    val arguments = buildList {
        add("--input")
        add(options.getValue("input"))
        add("--classpath")
        add(options.getValue("classpath"))
        add("--analysis-mode")
        add("full")
        add("--analysis-sessions")
        add(options.getValue("sessions"))
        add("--build-upon-default-config")
        add("--fail-on-severity")
        add("never")
        options["config"]?.takeIf { it.isNotBlank() }?.let {
            add("--config")
            add(it)
        }
    }
    val start = System.nanoTime()
    val spec = parseArguments(arguments.toTypedArray()).createSpec(NullPrintStream(), NullPrintStream())
    val result = DetektProvider.load().get(spec).run()
    val wallMillis = (System.nanoTime() - start) / NANOS_PER_MILLI
    result.error?.let { throw it }
    val peakHeapMb = ManagementFactory.getMemoryPoolMXBeans()
        .filter { it.type == MemoryType.HEAP }
        .sumOf { it.peakUsage.used } / BYTES_PER_MB
    println("$MARKER wallMs=$wallMillis peakHeapMb=$peakHeapMb issues=${result.container?.issues?.size ?: -1}")
    exitProcess(0)
}

private fun runParent(options: Map<String, String>) {
    val maxSessions = options.getValue("maxSessions").toInt()
    val heap = options.getValue("heap")
    val output = Path(options.getValue("output")).absolute()
    val counts = SESSION_COUNTS.filter { it <= maxSessions }
    val classpathFile = Files.createTempFile("session-benchmark", ".args")
    val escapedClasspath = System.getProperty("java.class.path").replace("\\", "\\\\")
    classpathFile.writeText(
        """
            -cp
            "$escapedClasspath"

        """.trimIndent()
    )

    println("Warm-up run on 1 session.")
    val warmUp = launchChild(options, 1, heap, classpathFile)
    checkNotNull(warmUp) { "The warm-up run failed. See the output above." }

    val rows = counts.map { sessions ->
        val runs = (1..MEASURED_RUNS).map { run ->
            println("Sessions: $sessions, run $run of $MEASURED_RUNS.")
            launchChild(options, sessions, heap, classpathFile)
        }
        sessions to runs
    }
    Files.deleteIfExists(classpathFile)

    val table = buildString {
        appendLine("# Session benchmark")
        appendLine()
        appendLine("- Input: `${options.getValue("input")}`")
        appendLine("- Max heap per run: `$heap`")
        appendLine("- Available processors: ${Runtime.getRuntime().availableProcessors()}")
        appendLine("- Each run is a fresh JVM. Wall time covers session setup, analysis and reporting.")
        appendLine("- Peak heap is the sum of the heap pool peaks.")
        appendLine()
        appendLine("| Sessions | Run 1 (s) | Run 2 (s) | Run 3 (s) | Median (s) | Peak heap (MB) | Issues |")
        appendLine("|---|---|---|---|---|---|---|")
        rows.forEach { (sessions, runs) -> appendLine(row(sessions, runs)) }
    }
    output.parent.createDirectories()
    output.writeText(table)
    println(table)
    println("Written to $output")
}

private fun seconds(millis: Long): String = "%.1f".format(Locale.ROOT, millis / MILLIS_PER_SECOND)

private fun row(sessions: Int, runs: List<Measurement?>): String {
    val seconds = runs.map { run -> run?.let { seconds(it.wallMillis) } ?: "failed" }
    val finished = runs.filterNotNull()
    val median = finished.map { it.wallMillis }.sorted().getOrNull(finished.size / 2)
        ?.let(::seconds)
        ?: "-"
    val peak = finished.maxOfOrNull { it.peakHeapMb }?.toString() ?: "-"
    val issues = finished.map { it.issues }.distinct().joinToString("/").ifEmpty { "-" }
    return "| $sessions | ${seconds.joinToString(" | ")} | $median | $peak | $issues |"
}

private fun launchChild(options: Map<String, String>, sessions: Int, heap: String, classpathFile: Path): Measurement? {
    val java = Path(System.getProperty("java.home"), "bin", "java").toString()
    val command = listOf(
        java,
        "-Xmx$heap",
        "@$classpathFile",
        "dev.detekt.cli.SessionBenchmarkKt",
        "mode=child",
        "sessions=$sessions",
        "input=${options.getValue("input")}",
        "classpath=${options.getValue("classpath")}",
        "config=${options["config"].orEmpty()}",
    )
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val lines = process.inputStream.bufferedReader().readLines()
    val exitCode = process.waitFor()
    val marker = lines.lastOrNull { it.startsWith(MARKER) }
    if (exitCode != 0 || marker == null) {
        println("Run failed with exit code $exitCode:")
        lines.takeLast(FAILURE_TAIL_LINES).forEach(::println)
        return null
    }
    val values = marker.split(' ').drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
    return Measurement(
        wallMillis = values.getValue("wallMs").toLong(),
        peakHeapMb = values.getValue("peakHeapMb").toLong(),
        issues = values.getValue("issues").toInt(),
    )
}

private const val FAILURE_TAIL_LINES = 40
