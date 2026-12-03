package dev.detekt.core.util

import dev.detekt.api.internal.whichDetekt
import dev.detekt.tooling.api.spec.ProcessingSpec
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordedFrame
import jdk.jfr.consumer.RecordingFile
import java.io.IOException
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.management.ThreadInfo
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder

@Suppress("TooManyFunctions")
internal class Profiler(val enabled: Boolean) {

    internal val origin: Long = System.nanoTime()
    internal val fileSamples = ConcurrentLinkedQueue<FileSample>()
    internal val workerSamples = ConcurrentLinkedQueue<WorkerSample>()
    internal val stageSamples = ConcurrentLinkedQueue<StageSample>()
    internal val sampledThreads: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    internal val activities = ConcurrentHashMap<Long, String>()

    @Volatile
    internal var currentStage: String = "Startup"

    @Volatile
    var sessionsUsed: Int = 1

    @Volatile
    var fileCount: Int = 0

    private val spans = ConcurrentHashMap<String, ConcurrentHashMap<String, SpanStat>>()
    private val facts = ConcurrentLinkedQueue<Pair<String, String>>()
    private val sampler: StackSampler? = if (enabled) StackSampler(this).also { it.start() } else null
    private val start: Snapshot? = if (enabled) snapshot() else null
    private val jfr: JfrProfile? = if (enabled) JfrProfile.start(Thread.currentThread().name) else null
    private var pendingSpec: ProcessingSpec? = null
    private val excludedNanos = LongAdder()

    @Volatile
    private var frozenHeapPeak: Long? = null

    init {
        if (enabled) heapPools().forEach { it.resetPeakUsage() }
    }

    fun freezeHeapPeak() {
        if (enabled && frozenHeapPeak == null) frozenHeapPeak = currentHeapPeak()
    }

    private fun heapPools() = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }

    private fun currentHeapPeak(): Long = heapPools().sumOf { it.peakUsage?.used ?: 0L }

    private fun heapPeak(): Long = frozenHeapPeak ?: currentHeapPeak()

    fun fact(name: String, value: String) {
        if (enabled) facts += name to value
    }

    fun record(category: String, name: String, nanos: Long, label: String? = null) {
        if (!enabled) return
        spans.computeIfAbsent(category) { ConcurrentHashMap() }
            .computeIfAbsent(name) { SpanStat() }
            .add(nanos, label)
    }

    inline fun <R> span(category: String, name: String, label: String? = null, block: () -> R): R {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            record(category, name, System.nanoTime() - start, label)
        }
    }

    inline fun <R> stage(name: String, block: () -> R): R {
        if (!enabled) return block()
        val before = snapshot()
        val previous = currentStage
        val id = Thread.currentThread().id
        val added = sampledThreads.add(id)
        currentStage = name
        try {
            return block()
        } finally {
            currentStage = previous
            if (added) sampledThreads -= id
            stageSamples += StageSample(name, before, snapshot())
        }
    }

    inline fun <R> file(pass: String, path: String, chars: Int, session: Int, block: () -> R): R {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            fileSamples += FileSample(pass, path, chars, session, System.nanoTime() - start)
        }
    }

    inline fun <R> worker(pass: String, session: Int, block: (WorkerStats) -> R): R {
        val stats = WorkerStats()
        if (!enabled) return block(stats)
        val thread = Thread.currentThread()
        val start = System.nanoTime()
        val cpu = threadCpuNanos()
        val allocated = threadAllocatedBytes()
        val added = sampledThreads.add(thread.id)
        try {
            return block(stats)
        } finally {
            if (added) sampledThreads -= thread.id
            workerSamples += WorkerSample(
                pass = pass,
                session = session,
                thread = thread.name,
                startOffsetNanos = start - origin,
                wallNanos = System.nanoTime() - start,
                cpuNanos = threadCpuNanos() - cpu,
                allocatedBytes = threadAllocatedBytes() - allocated,
                stats = stats,
            )
        }
    }

    inline fun <R> activity(name: String, block: () -> R): R {
        if (!enabled) return block()
        val id = Thread.currentThread().id
        val previous = activities.put(id, name)
        try {
            return block()
        } finally {
            if (previous == null) activities.remove(id) else activities[id] = previous
        }
    }

    inline fun <R> unsampled(block: () -> R): R {
        if (!enabled) return block()
        val id = Thread.currentThread().id
        val removed = sampledThreads.remove(id)
        try {
            return block()
        } finally {
            if (removed) sampledThreads += id
        }
    }

    fun describe(spec: ProcessingSpec) {
        if (enabled) pendingSpec = spec
    }

    private fun describeNow(spec: ProcessingSpec) {
        fact("detekt", whichDetekt())
        fact("analysis mode", spec.projectSpec.analysisMode.name)
        fact("input paths", spec.projectSpec.inputPaths.size.toString())
        fact("analysis sessions requested", spec.executionSpec.analysisSessions.toString())
        fact("classpath validation", if (spec.executionSpec.validateClasspath) "on" else "off")
        fact("parallel flag", spec.executionSpec.parallelAnalysis.toString())
        fact("auto correct", spec.rulesSpec.autoCorrect.toString())
        fact("jdk home", spec.compilerSpec.jdkHome?.toString() ?: System.getProperty("java.home").orEmpty())
        fact("plugin jars", spec.extensionsSpec.plugins?.paths?.size?.toString() ?: "0")
        val entries = spec.compilerSpec.classpath.map { it to sizeOf(it) }
        fact("classpath entries", "${entries.size}, ${megabytes(entries.sumOf { it.second })} MB")
        entries.sortedByDescending { it.second }.take(LARGEST_CLASSPATH_ENTRIES).forEach { (path, size) ->
            fact("classpath entry ${path.fileName}", "${megabytes(size)} MB")
        }
    }

    fun stop() {
        sampler?.stop()
    }

    fun exclude(nanos: Long) {
        excludedNanos.add(nanos)
    }

    fun render(phases: List<PerformanceMonitor.Entry>, artifacts: Path? = null): String {
        stop()
        val total = System.nanoTime() - origin - excludedNanos.sum()
        pendingSpec?.let(::describeNow)
        val out = StringBuilder()
        out.appendLine("# detekt profile").appendLine()
        out.summary(phases, total)
        out.table("Environment", listOf("Fact", "Value"), facts.map { listOf(it.first, it.second) } + jvmFacts())
        out.table(
            "Phases",
            listOf("Phase", "Wall s"),
            phases.map { listOf(it.phase.name, seconds(it.duration.inWholeNanoseconds)) } +
                listOf(listOf("Whole run", seconds(total))),
        )
        out.table(
            "Stages",
            listOf(
                "Stage", "Start s", "Wall s", "Process CPU s", "Busy cores",
                "GC ms", "GC share", "GC runs", "Heap after MB",
            ),
            stageSamples.sortedBy { it.before.nanos }.map(::stageRow),
        )
        out.table(
            "Workers",
            listOf(
                "Pass", "Session", "Thread", "Start s", "Wall s", "CPU s", "CPU share",
                "Allocated MB", "Files", "Chars", "Stolen files",
            ),
            workerSamples.sortedBy { it.startOffsetNanos }.map(::workerRow),
        )
        fileSamples.groupBy { it.pass }.forEach { (pass, samples) -> out.files(pass, samples) }
        out.spanTable("Rules", "rule", RULE_ROWS, withShare = true)
        spans.keys.filter { it != "rule" }.sorted().forEach { category ->
            out.spanTable("Spans: $category", category, Int.MAX_VALUE, withShare = false)
        }
        sampler?.render(out)
        sampler?.renderSubsystems(out)
        if (artifacts != null) {
            try {
                sampler?.writeStacks(sibling(artifacts, ".stacks.txt"))
            } catch (error: IOException) {
                out.appendLine("Stack dump failed: $error").appendLine()
            }
        }
        jfr?.finish(out, artifacts?.let { sibling(it, ".jfr") }, stageSamples.toList())
        return out.toString()
    }

    internal fun snapshot(): Snapshot {
        val collectors = ManagementFactory.getGarbageCollectorMXBeans()
        return Snapshot(
            nanos = System.nanoTime(),
            cpuNanos = (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
                ?.processCpuTime
                ?: 0L,
            gcCount = collectors.sumOf { it.collectionCount.coerceAtLeast(0L) },
            gcMillis = collectors.sumOf { it.collectionTime.coerceAtLeast(0L) },
            heapUsed = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used,
        )
    }

    internal fun threadCpuNanos(): Long {
        val threads = ManagementFactory.getThreadMXBean()
        return if (threads.isCurrentThreadCpuTimeSupported) threads.currentThreadCpuTime else 0L
    }

    internal fun threadAllocatedBytes(): Long {
        val threads = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return 0L
        return if (threads.isThreadAllocatedMemorySupported) {
            threads.getThreadAllocatedBytes(Thread.currentThread().id)
        } else {
            0L
        }
    }

    private fun StringBuilder.summary(phases: List<PerformanceMonitor.Entry>, total: Long) {
        val end = snapshot()
        val begin = start ?: end
        val values = listOf(
            "sessions" to sessionsUsed.toString(),
            "files" to fileCount.toString(),
            "total s" to seconds(total),
        ) + phases.map { "${it.phase.name} s" to seconds(it.duration.inWholeNanoseconds) } + listOf(
            "process CPU s" to seconds(end.cpuNanos - begin.cpuNanos),
            "GC s" to seconds(((end.gcMillis - begin.gcMillis) * NANOS_PER_MILLI).toLong()),
            "GC runs" to (end.gcCount - begin.gcCount).toString(),
            "heap pool peaks MB" to megabytes(heapPeak()),
            "max heap MB" to megabytes(Runtime.getRuntime().maxMemory()),
        )
        appendLine(values.joinToString(";", "<!-- summary: ", " -->") { "${it.first}=${it.second}" })
        appendLine()
        table("Summary", values.map { it.first }, listOf(values.map { it.second }))
    }

    private fun jvmFacts(): List<List<String>> {
        val runtime = Runtime.getRuntime()
        return listOf(
            listOf("java", Runtime.version().toString()),
            listOf("processors", runtime.availableProcessors().toString()),
            listOf("max heap", "${megabytes(runtime.maxMemory())} MB"),
            listOf("committed heap at end", "${megabytes(runtime.totalMemory())} MB"),
            listOf("sum of heap pool peaks up to the end of the analysis", "${megabytes(heapPeak())} MB"),
            listOf("jvm uptime at end", "${ManagementFactory.getRuntimeMXBean().uptime / MILLIS_PER_SECOND} s"),
            listOf("collectors", ManagementFactory.getGarbageCollectorMXBeans().joinToString { it.name }),
            listOf("jvm arguments", ManagementFactory.getRuntimeMXBean().inputArguments.joinToString(" ")),
        )
    }

    private fun stageRow(sample: StageSample): List<String> {
        val wall = sample.after.nanos - sample.before.nanos
        val cpu = sample.after.cpuNanos - sample.before.cpuNanos
        val gcMillis = sample.after.gcMillis - sample.before.gcMillis
        return listOf(
            sample.name,
            seconds(sample.before.nanos - origin),
            seconds(wall),
            seconds(cpu),
            ratio(cpu.toDouble(), wall.toDouble()),
            gcMillis.toString(),
            percent(gcMillis * NANOS_PER_MILLI, wall.toDouble()),
            (sample.after.gcCount - sample.before.gcCount).toString(),
            megabytes(sample.after.heapUsed),
        )
    }

    private fun workerRow(sample: WorkerSample): List<String> =
        listOf(
            sample.pass,
            sample.session.toString(),
            sample.thread,
            seconds(sample.startOffsetNanos),
            seconds(sample.wallNanos),
            seconds(sample.cpuNanos),
            percent(sample.cpuNanos.toDouble(), sample.wallNanos.toDouble()),
            megabytes(sample.allocatedBytes),
            sample.stats.files.toString(),
            sample.stats.chars.toString(),
            sample.stats.stolen.toString(),
        )

    private fun StringBuilder.files(pass: String, samples: List<FileSample>) {
        val sorted = samples.sortedBy { it.nanos }
        fun quantile(fraction: Double) = millis(sorted[((sorted.size - 1) * fraction).toInt()].nanos)
        table(
            "Files in pass $pass",
            listOf("Files", "Summed s", "Median ms", "p90 ms", "p99 ms", "Max ms"),
            listOf(
                listOf(
                    sorted.size.toString(),
                    seconds(sorted.sumOf { it.nanos }),
                    quantile(MEDIAN),
                    quantile(P90),
                    quantile(P99),
                    millis(sorted.last().nanos),
                )
            ),
        )
        table(
            "Slowest files in pass $pass",
            listOf("File", "Session", "Chars", "ms", "ms per 1000 chars"),
            sorted.asReversed().take(FILE_ROWS).map { sample ->
                listOf(
                    sample.path,
                    sample.session.toString(),
                    sample.chars.toString(),
                    millis(sample.nanos),
                    ratio(sample.nanos / NANOS_PER_MILLI, sample.chars / CHARS_UNIT),
                )
            },
        )
    }

    private fun StringBuilder.spanTable(title: String, category: String, limit: Int, withShare: Boolean) {
        val stats = spans[category]?.entries?.sortedByDescending { it.value.nanos.sum() }.orEmpty()
        val total = stats.sumOf { it.value.nanos.sum() }
        val shown = stats.take(limit)
        val rows = shown.map { (name, stat) ->
            val (maxNanos, maxLabel) = stat.max()
            listOfNotNull(
                name,
                millis(stat.nanos.sum()),
                percent(stat.nanos.sum().toDouble(), total.toDouble()).takeIf { withShare },
                stat.count.sum().toString(),
                millis(maxNanos),
                maxLabel.orEmpty(),
            )
        }
        val rest = stats.drop(limit)
        val restRow = listOfNotNull(
            "${rest.size} more",
            millis(rest.sumOf { it.value.nanos.sum() }),
            percent(rest.sumOf { it.value.nanos.sum() }.toDouble(), total.toDouble()).takeIf { withShare },
            rest.sumOf { it.value.count.sum() }.toString(),
            "",
            "",
        ).takeIf { rest.isNotEmpty() }
        table(
            "$title, summed over all threads: ${seconds(total)} s",
            listOfNotNull("Name", "Total ms", SHARE.takeIf { withShare }, "Calls", "Max ms", "Max at"),
            rows + listOfNotNull(restRow),
        )
    }

    internal class Snapshot(
        val nanos: Long,
        val cpuNanos: Long,
        val gcCount: Long,
        val gcMillis: Long,
        val heapUsed: Long,
        val instant: Instant = Instant.now(),
    )

    internal class StageSample(val name: String, val before: Snapshot, val after: Snapshot)

    internal class FileSample(val pass: String, val path: String, val chars: Int, val session: Int, val nanos: Long)

    internal class WorkerStats {
        var files: Int = 0
        var chars: Long = 0
        var stolen: Int = 0
    }

    @Suppress("LongParameterList")
    internal class WorkerSample(
        val pass: String,
        val session: Int,
        val thread: String,
        val startOffsetNanos: Long,
        val wallNanos: Long,
        val cpuNanos: Long,
        val allocatedBytes: Long,
        val stats: WorkerStats,
    )

    private class SpanStat {
        val nanos = LongAdder()
        val count = LongAdder()
        private val longest = AtomicReference<Pair<Long, String?>>(0L to null)

        fun add(elapsed: Long, label: String?) {
            nanos.add(elapsed)
            count.increment()
            if (elapsed > longest.get().first) {
                longest.accumulateAndGet(elapsed to label) { old, new -> if (new.first > old.first) new else old }
            }
        }

        fun max(): Pair<Long, String?> = longest.get()
    }

    internal companion object {
        const val LARGEST_CLASSPATH_ENTRIES = 15
        const val RULE_ROWS = 80
        const val FILE_ROWS = 40
        const val MEDIAN = 0.5
        const val P90 = 0.9
        const val P99 = 0.99
        const val CHARS_UNIT = 1000.0

        val disabled = Profiler(false)
    }
}

@Suppress("TooManyFunctions")
private class StackSampler(private val profiler: Profiler) {
    private val states = HashMap<String, HashMap<String, Int>>()
    private val selfFrames = HashMap<String, HashMap<String, Int>>()
    private val selfStacks = HashMap<String, HashMap<String, Int>>()
    private val boundaries = HashMap<String, HashMap<String, Int>>()
    private val fullStacks = HashMap<String, HashMap<String, Int>>()
    private val subsystems = HashMap<String, HashMap<String, Int>>()
    private val activitySubsystems = HashMap<String, HashMap<String, Int>>()
    private val inclusiveFrames = HashMap<String, HashMap<String, Int>>()
    private val waits = HashMap<String, HashMap<String, Int>>()

    @Volatile
    private var running = true

    private val thread = Thread(::loop, SAMPLER_THREAD).apply { isDaemon = true }

    fun start() {
        thread.start()
    }

    fun stop() {
        if (!running) return
        running = false
        thread.interrupt()
        thread.join(JOIN_MILLIS)
    }

    private fun loop() {
        val threads = ManagementFactory.getThreadMXBean()
        while (running) {
            try {
                Thread.sleep(INTERVAL_MILLIS)
            } catch (_: InterruptedException) {
                return
            }
            val ids = profiler.sampledThreads.toLongArray()
            if (ids.isNotEmpty()) {
                val stage = profiler.currentStage
                threads.getThreadInfo(ids, false, false, STACK_DEPTH).filterNotNull().forEach { sample(it, stage) }
            }
        }
    }

    private fun sample(info: ThreadInfo, stage: String) {
        val stack = info.stackTrace ?: return
        count(states, stage, info.threadState.name)
        if (stack.isEmpty()) return
        if (info.threadState == Thread.State.RUNNABLE) {
            sampleRunning(info, stack, stage)
        } else {
            val lock = info.lockName?.substringBefore('@') ?: "no lock"
            val owner = info.lockOwnerName ?: "no owner"
            val top = stack.take(WAIT_FRAMES).joinToString(" < ", transform = ::frame)
            count(waits, stage, "${info.threadState} on $lock held by $owner at $top")
        }
    }

    private fun sampleRunning(info: ThreadInfo, stack: Array<StackTraceElement>, stage: String) {
        count(selfFrames, stage, frame(stack[0]))
        count(selfStacks, stage, stack.take(SELF_STACK_FRAMES).joinToString(" < ", transform = ::frame))
        count(boundaries, stage, boundary(stack))
        val subsystem = subsystem(stack)
        count(subsystems, stage, subsystem)
        profiler.activities[info.threadId]?.let { activity ->
            count(activitySubsystems, activity, subsystem)
            if (stack.any { element -> RESOLUTION_PREFIXES.any { element.className.startsWith(it) } }) {
                count(activitySubsystems, activity, RESOLVING)
            }
        }
        count(fullStacks, stage, stack.reversed().joinToString(";", transform = ::frame))
        stack.mapTo(HashSet(), ::frame).forEach { count(inclusiveFrames, stage, it) }
    }

    fun render(out: StringBuilder) {
        states.keys.sorted().forEach { stage ->
            val samples = states.getValue(stage).values.sum()
            if (samples < MIN_SAMPLES) return@forEach
            out.table(
                "Samples in stage $stage: $samples at $INTERVAL_MILLIS ms, sampled threads only",
                listOf("Thread state", SAMPLES, SHARE),
                rows(states[stage], samples, Int.MAX_VALUE),
            )
            out.table(
                "Stage $stage: not running, by lock and stack",
                listOf("Wait", SAMPLES, SHARE),
                rows(waits[stage], samples, WAIT_ROWS),
            )
            out.table(
                "Stage $stage: running, top frame",
                listOf("Frame", SAMPLES, SHARE),
                rows(selfFrames[stage], samples, SELF_ROWS),
            )
            out.table(
                "Stage $stage: running, top frame with callers",
                listOf("Stack", SAMPLES, SHARE),
                rows(selfStacks[stage], samples, SELF_STACK_ROWS),
            )
            out.table(
                "Stage $stage: running, innermost detekt frame and the call it makes",
                listOf("detekt frame -> callee", SAMPLES, SHARE),
                rows(boundaries[stage], samples, BOUNDARY_ROWS),
            )
            out.table(
                "Stage $stage: running, frame anywhere on the stack",
                listOf("Frame", SAMPLES, SHARE),
                rows(inclusiveFrames[stage], samples, INCLUSIVE_ROWS),
            )
        }
    }

    fun writeStacks(file: Path) {
        file.toFile().bufferedWriter().use { writer ->
            for ((stage, stacks) in fullStacks) {
                for ((stack, samples) in stacks.entries.sortedByDescending { it.value }) {
                    writer.append(stage).append(';').append(stack).append(' ').append(samples.toString()).append('\n')
                }
            }
        }
    }

    fun renderSubsystems(out: StringBuilder) {
        subsystems.keys.sorted().forEach { stage ->
            val counts = subsystems.getValue(stage)
            val samples = counts.values.sum()
            if (samples < MIN_SAMPLES) return@forEach
            out.table(
                "Stage $stage: running samples by innermost subsystem",
                listOf("Subsystem", SAMPLES, SHARE),
                rows(counts, samples, Int.MAX_VALUE),
            )
        }
        fun samplesOf(counts: Map<String, Int>): Int = counts.entries.filter { it.key != RESOLVING }.sumOf { it.value }
        val total = activitySubsystems.values.sumOf(::samplesOf)
        if (total < MIN_SAMPLES) return
        val columns = activitySubsystems.values
            .flatMap { it.entries }
            .filter { it.key != RESOLVING }
            .groupBy({ it.key }, { it.value })
            .entries
            .sortedByDescending { it.value.sum() }
            .take(SUBSYSTEM_COLUMNS)
            .map { it.key }
        out.table(
            "Rules by sampled time, the share with a compiler frame anywhere on the stack, and the innermost subsystem",
            listOf("Rule", SAMPLES, "Share of rule time", "Inside compiler or analysis API") + columns,
            activitySubsystems.entries
                .sortedByDescending { samplesOf(it.value) }
                .take(ACTIVITY_ROWS)
                .map { (name, counts) ->
                    val samples = samplesOf(counts)
                    listOf(
                        name,
                        samples.toString(),
                        percent(samples.toDouble(), total.toDouble()),
                        percent((counts[RESOLVING] ?: 0).toDouble(), samples.toDouble()),
                    ) + columns.map { percent((counts[it] ?: 0).toDouble(), samples.toDouble()) }
                },
        )
    }

    private fun subsystem(stack: Array<StackTraceElement>): String {
        for (element in stack) {
            val name = element.className
            for ((prefix, label) in SUBSYSTEMS) {
                if (name.startsWith(prefix)) return label
            }
        }
        return "other"
    }

    private fun boundary(stack: Array<StackTraceElement>): String {
        val inner = stack.indexOfFirst { it.className.startsWith("dev.detekt.") }
        return when {
            inner < 0 -> "no detekt frame -> ${frame(stack[0])}"
            inner == 0 -> "${frame(stack[0])} (own code)"
            else -> "${frame(stack[inner])} -> ${frame(stack[inner - 1])}"
        }
    }

    private fun rows(counts: Map<String, Int>?, samples: Int, limit: Int): List<List<String>> =
        counts.orEmpty().entries.sortedByDescending { it.value }.take(limit).map { (key, value) ->
            listOf(key, value.toString(), percent(value.toDouble(), samples.toDouble()))
        }

    private fun count(target: HashMap<String, HashMap<String, Int>>, stage: String, key: String) {
        target.getOrPut(stage) { HashMap() }.merge(key, 1) { old, added -> old + added }
    }

    private fun frame(element: StackTraceElement): String =
        "${element.className.substringAfterLast('.')}.${element.methodName}"

    companion object {
        const val RESOLVING = "any compiler frame"
        val RESOLUTION_PREFIXES = listOf("org.jetbrains.kotlin.analysis.", "org.jetbrains.kotlin.fir.")
        const val INTERVAL_MILLIS = 25L
        const val JOIN_MILLIS = 2000L
        const val STACK_DEPTH = 4096
        const val WAIT_FRAMES = 8
        const val MIN_SAMPLES = 20
        const val WAIT_ROWS = 20
        const val SELF_ROWS = 30
        const val SELF_STACK_FRAMES = 7
        const val SELF_STACK_ROWS = 40
        const val BOUNDARY_ROWS = 80
        const val SUBSYSTEM_COLUMNS = 8
        const val ACTIVITY_ROWS = 80
        val SUBSYSTEMS = listOf(
            "org.jetbrains.kotlin.fir.analysis" to "compiler checkers",
            "org.jetbrains.kotlin.fir.resolve.calls" to "call resolution",
            "org.jetbrains.kotlin.fir.resolve.inference" to "type inference",
            "org.jetbrains.kotlin.resolve.calls.inference" to "type inference",
            "org.jetbrains.kotlin.fir.resolve" to "body and type resolution",
            "org.jetbrains.kotlin.fir.deserialization" to LIBRARY_CLASS_LOADING,
            "org.jetbrains.kotlin.fir.java" to LIBRARY_CLASS_LOADING,
            "org.jetbrains.kotlin.load" to LIBRARY_CLASS_LOADING,
            "org.jetbrains.kotlin.metadata" to LIBRARY_CLASS_LOADING,
            "org.jetbrains.kotlin.serialization" to LIBRARY_CLASS_LOADING,
            "org.jetbrains.kotlin.fir.scopes" to "scopes",
            "org.jetbrains.kotlin.fir.builder" to "raw FIR build",
            "org.jetbrains.kotlin.analysis.low.level.api.fir" to "lazy resolve and session caches",
            "org.jetbrains.kotlin.analysis.api" to "analysis API surface",
            "org.jetbrains.kotlin.fir" to "FIR other",
            "org.jetbrains.kotlin.parsing" to "parsing",
            "org.jetbrains.kotlin.lexer" to "parsing",
            "com.intellij.lang" to "parsing",
            "com.intellij.psi.stubs" to "stubs",
            "org.jetbrains.kotlin.psi.stubs" to "stubs",
            "com.intellij.openapi.vfs" to FILE_AND_JAR_IO,
            "java.util.zip" to FILE_AND_JAR_IO,
            "java.io" to FILE_AND_JAR_IO,
            "java.nio" to FILE_AND_JAR_IO,
            "sun.nio" to FILE_AND_JAR_IO,
            "io.github.ktlint" to "ktlint rule code",
            "com.pinterest.ktlint" to "ktlint rule code",
            "dev.detekt.rules.ktlintwrapper" to "ktlint wrapper",
            "com.intellij.psi" to "syntax tree navigation",
            "com.intellij.extapi.psi" to "syntax tree navigation",
            "org.jetbrains.kotlin.psi" to "syntax tree navigation",
            "dev.detekt.rules" to "detekt rule code",
            "dev.detekt" to "detekt core",
        )
        const val INCLUSIVE_ROWS = 60
    }
}

private const val SAMPLER_THREAD = "detekt-profiler"
private const val RESOLVE_PHASE_EVENT = "org.jetbrains.kotlin.LLPhase"
private const val RESOLVE_PHASES_PROPERTY = "detekt.profile.resolvePhases"
private const val NANOS_PER_MILLI = 1_000_000.0
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val BYTES_PER_MEGABYTE = 1024.0 * 1024.0
private const val PERCENT = 100.0
private const val MILLIS_PER_SECOND = 1000L
private const val SHARE = "Share"
private const val SAMPLES = "Samples"
private const val LIBRARY_CLASS_LOADING = "library class loading"
private const val FILE_AND_JAR_IO = "file and jar IO"

private fun seconds(nanos: Long): String = "%.2f".format(Locale.ROOT, nanos / NANOS_PER_SECOND)

private fun millis(nanos: Long): String = "%.1f".format(Locale.ROOT, nanos / NANOS_PER_MILLI)

private fun megabytes(bytes: Long): String = "%.0f".format(Locale.ROOT, bytes / BYTES_PER_MEGABYTE)

private fun ratio(numerator: Double, denominator: Double): String =
    if (denominator > 0) "%.2f".format(Locale.ROOT, numerator / denominator) else ""

private fun percent(part: Double, whole: Double): String =
    if (whole > 0) "%.1f%%".format(Locale.ROOT, part * PERCENT / whole) else ""

private fun sibling(profile: Path, suffix: String): Path =
    profile.resolveSibling(profile.fileName.toString().removeSuffix(".md") + suffix)

private class JfrProfile private constructor(private val recording: Recording, private val owner: String) {

    @Suppress("CanBeNonNullable")
    fun finish(out: StringBuilder, file: Path?, stages: List<Profiler.StageSample>) {
        try {
            recording.stop()
            if (file != null) {
                recording.dump(file)
                JfrReport(owner, stages).render(file, out)
            }
        } catch (error: IOException) {
            out.appendLine("JFR output failed: $error").appendLine()
        } catch (@Suppress("TooGenericExceptionCaught") error: RuntimeException) {
            out.appendLine("JFR report failed: $error").appendLine()
        } finally {
            recording.close()
        }
    }

    companion object {
        private const val SAMPLE_MILLIS = 10L
        private const val WAIT_MILLIS = 1L

        fun start(owner: String): JfrProfile? =
            try {
                val recording = Recording()
                recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(SAMPLE_MILLIS))
                recording.enable("jdk.NativeMethodSample").withPeriod(Duration.ofMillis(SAMPLE_MILLIS))
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "1000/s")
                recording.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(WAIT_MILLIS))
                recording.enable("jdk.ThreadPark").withThreshold(Duration.ofMillis(WAIT_MILLIS))
                recording.enable("jdk.GarbageCollection")
                recording.enable("jdk.GCHeapSummary")
                recording.enable("jdk.Compilation").withThreshold(Duration.ZERO).withoutStackTrace()
                recording.enable("jdk.ClassLoad").withThreshold(Duration.ZERO).withoutStackTrace()
                if (System.getProperty(RESOLVE_PHASES_PROPERTY) == "true") {
                    recording.enable(RESOLVE_PHASE_EVENT)
                } else {
                    recording.disable(RESOLVE_PHASE_EVENT)
                }
                recording.start()
                JfrProfile(recording, owner)
            } catch (_: LinkageError) {
                null
            } catch (_: RuntimeException) {
                null
            }
    }
}

@Suppress("TooManyFunctions")
private class JfrReport(private val owner: String, stages: List<Profiler.StageSample>) {
    private val intervals = stages.map { Triple(it.name, it.before.instant, it.after.instant) }
    private val cpuPackages = HashMap<String, HashMap<String, Long>>()
    private val cpuSites = HashMap<String, HashMap<String, Long>>()
    private val nativeSites = HashMap<String, HashMap<String, Long>>()
    private val allocatedClasses = HashMap<String, HashMap<String, Long>>()
    private val allocationSites = HashMap<String, HashMap<String, Long>>()
    private val waits = HashMap<String, HashMap<String, Long>>()
    private val collections = HashMap<String, HashMap<String, Long>>()
    private val runtimeWork = HashMap<String, HashMap<String, Long>>()
    private val cpuSubsystems = HashMap<String, HashMap<String, Long>>()
    private val liveHeap = HashMap<String, LongArray>()
    private val resolvePhases = HashMap<String, LongArray>()
    private val resolvedBy = HashMap<String, Long>()
    private var truncated = 0L
    private var sampled = 0L

    fun render(file: Path, out: StringBuilder) {
        RecordingFile(file).use { recording ->
            while (recording.hasMoreEvents()) accept(recording.readEvent())
        }
        out.appendLine("## JFR").appendLine()
        out.appendLine("Recording: ${file.fileName}. CPU samples: $sampled, with truncated stacks: $truncated.")
        out.appendLine()
        out.ranked("JFR: GC pause by collector", "ms", collections["all"], Int.MAX_VALUE, NANOS_PER_MILLI)
        out.table(
            "JFR: JIT compilation and class loading by stage, whole JVM",
            listOf("Stage", "Methods compiled", "Compiler thread ms", "Classes loaded", "Class load ms"),
            runtimeWork.keys.sorted().map { stage ->
                val work = runtimeWork.getValue(stage)
                listOf(
                    stage,
                    (work["jdk.Compilation count"] ?: 0L).toString(),
                    wholeMillis(work["jdk.Compilation nanos"]),
                    (work["jdk.ClassLoad count"] ?: 0L).toString(),
                    wholeMillis(work["jdk.ClassLoad nanos"]),
                )
            },
        )
        out.table(
            "JFR: heap in use right after a collection, by stage. An upper bound on live data: " +
                "a young collection keeps old garbage, including that of earlier runs in the same JVM",
            listOf("Stage", "Collections", "Min MB", "Max MB"),
            liveHeap.keys.sorted().map { stage ->
                val (count, min, max) = liveHeap.getValue(stage)
                listOf(
                    stage,
                    count.toString(),
                    "%.0f".format(Locale.ROOT, min / BYTES_PER_MEGABYTE),
                    "%.0f".format(Locale.ROOT, max / BYTES_PER_MEGABYTE),
                )
            },
        )
        out.table(
            "JFR: Kotlin lazy resolve by stage and phase, on by -D$RESOLVE_PHASES_PROPERTY=true. Times include " +
                "nested phases. Repeated: another session had already resolved that declaration to that phase",
            listOf("Stage and phase", "Events", "ms", "Repeated events", "Repeated ms", "Repeated share"),
            resolvePhases.entries.sortedByDescending { it.value[1] }.map { (name, totals) ->
                listOf(
                    name,
                    totals[0].toString(),
                    wholeMillis(totals[1]),
                    totals[2].toString(),
                    wholeMillis(totals[RESOLVE_COLUMNS - 1]),
                    percent(totals[RESOLVE_COLUMNS - 1].toDouble(), totals[1].toDouble()),
                )
            },
        )
        cpuPackages.keys.sorted().forEach { stage -> renderStage(stage, out) }
    }

    private fun renderStage(stage: String, out: StringBuilder) {
        if (cpuPackages.getValue(stage).values.sum() < MIN_SAMPLES) return
        val title = "JFR $stage:"
        val megabyte = BYTES_PER_MEGABYTE
        out.ranked("$title CPU samples by innermost subsystem", SAMPLES, cpuSubsystems[stage], Int.MAX_VALUE, 1.0)
        out.ranked("$title CPU samples by top frame package", SAMPLES, cpuPackages[stage], PACKAGE_ROWS, 1.0)
        out.ranked("$title CPU samples by top frames", SAMPLES, cpuSites[stage], SITE_ROWS, 1.0)
        out.ranked("$title samples in native code by top frames", SAMPLES, nativeSites[stage], NATIVE_ROWS, 1.0)
        out.ranked("$title allocation by class", "MB", allocatedClasses[stage], CLASS_ROWS, megabyte)
        out.ranked("$title allocation by top frames", "MB", allocationSites[stage], SITE_ROWS, megabyte)
        out.ranked("$title time blocked or parked", "ms", waits[stage], WAIT_ROWS, NANOS_PER_MILLI)
    }

    private fun acceptResolvePhase(event: RecordedEvent) {
        val phase = event.getByte("phase").toInt()
        val name = RESOLVE_PHASES.getOrElse(phase) { "phase $phase" }
        val nanos = event.duration.toNanos()
        val thread = event.thread?.javaThreadId ?: -1L
        val first = resolvedBy.putIfAbsent("$phase ${event.getString("path")}", thread)
        val totals = resolvePhases.getOrPut("${stageAt(event.startTime)}: $name") { LongArray(RESOLVE_COLUMNS) }
        totals[0]++
        totals[1] += nanos
        if (first != null && first != thread) {
            totals[2]++
            totals[RESOLVE_COLUMNS - 1] += nanos
        }
    }

    private fun accept(event: RecordedEvent) {
        val type = event.eventType.name
        when (type) {
            "jdk.GarbageCollection" -> {
                val pauses = event.getDuration("sumOfPauses").toNanos()
                add(collections, "all", event.getString("name").orEmpty(), pauses)
            }

            "jdk.GCHeapSummary" -> acceptHeapSummary(event)

            RESOLVE_PHASE_EVENT -> acceptResolvePhase(event)

            "jdk.Compilation", "jdk.ClassLoad" -> {
                val stage = stageAt(event.startTime)
                add(runtimeWork, stage, "$type count", 1)
                add(runtimeWork, stage, "$type nanos", event.duration.toNanos())
            }

            else -> acceptThreadEvent(event, type)
        }
    }

    private fun acceptHeapSummary(event: RecordedEvent) {
        if (event.getString("when") != "After GC") return
        val used = event.getLong("heapUsed")
        val entry = liveHeap.getOrPut(stageAt(event.startTime)) { longArrayOf(0L, Long.MAX_VALUE, 0L) }
        entry[0]++
        entry[1] = minOf(entry[1], used)
        entry[2] = maxOf(entry[2], used)
    }

    private fun isOwnThread(name: String): Boolean =
        name != SAMPLER_THREAD && (name == owner || name.startsWith("detekt-"))

    private fun classNameOf(event: RecordedEvent, field: String): String = event.getClass(field)?.name ?: "unknown"

    private fun acceptThreadEvent(event: RecordedEvent, type: String) {
        val thread = if (event.hasField("sampledThread")) event.getThread("sampledThread") else event.thread
        val name = thread?.javaName ?: return
        if (!isOwnThread(name)) return
        val trace = event.stackTrace
        val frames = trace?.frames.orEmpty()
        val stage = stageAt(event.startTime)
        when (type) {
            "jdk.ExecutionSample" -> {
                sampled++
                if (trace?.isTruncated == true) truncated++
                add(cpuPackages, stage, packageOf(frames.firstOrNull()), 1)
                add(cpuSites, stage, site(frames), 1)
                add(cpuSubsystems, stage, subsystemOf(frames), 1)
            }

            "jdk.NativeMethodSample" -> add(nativeSites, stage, site(frames), 1)

            "jdk.ObjectAllocationSample" -> {
                val weight = event.getLong("weight")
                add(allocatedClasses, stage, classNameOf(event, "objectClass"), weight)
                add(allocationSites, stage, site(frames), weight)
            }

            "jdk.JavaMonitorEnter" -> {
                val monitor = classNameOf(event, "monitorClass")
                add(waits, stage, "monitor $monitor at ${site(frames)}", event.duration.toNanos())
            }

            "jdk.ThreadPark" -> {
                val parked = classNameOf(event, "parkedClass")
                add(waits, stage, "park $parked at ${site(frames)}", event.duration.toNanos())
            }
        }
    }

    private fun subsystemOf(frames: List<RecordedFrame>): String {
        for (frame in frames) {
            val name = frame.method.type.name
            for ((prefix, label) in StackSampler.SUBSYSTEMS) {
                if (name.startsWith(prefix)) return label
            }
        }
        return "other"
    }

    private fun wholeMillis(nanos: Long?): String = "%.0f".format(Locale.ROOT, (nanos ?: 0L) / NANOS_PER_MILLI)

    private fun stageAt(time: Instant): String =
        intervals.firstOrNull { (_, from, to) -> !time.isBefore(from) && !time.isAfter(to) }?.first ?: "outside stages"

    private fun site(frames: List<RecordedFrame>): String =
        if (frames.isEmpty()) "no stack" else frames.take(SITE_FRAMES).joinToString(" < ", transform = ::frameName)

    private fun frameName(frame: RecordedFrame): String =
        "${frame.method.type.name.substringAfterLast('.')}.${frame.method.name}"

    private fun packageOf(frame: RecordedFrame?): String {
        val type = frame?.method?.type?.name ?: return "no stack"
        return type.substringBeforeLast('.', "").split('.').take(PACKAGE_SEGMENTS).joinToString(".")
    }

    private fun add(target: HashMap<String, HashMap<String, Long>>, stage: String, key: String, amount: Long) {
        target.getOrPut(stage) { HashMap() }.merge(key, amount) { old, added -> old + added }
    }

    private fun StringBuilder.ranked(
        title: String,
        unit: String,
        counts: Map<String, Long>?,
        limit: Int,
        scale: Double,
    ) {
        val entries = counts.orEmpty().entries.sortedByDescending { it.value }
        val total = entries.sumOf { it.value }.toDouble()
        table(
            title,
            listOf("Name", unit, SHARE),
            entries.take(limit).map { (key, value) ->
                listOf(key, "%.1f".format(Locale.ROOT, value / scale), percent(value.toDouble(), total))
            },
        )
    }

    private companion object {
        const val MIN_SAMPLES = 50L
        const val PACKAGE_ROWS = 30
        const val SITE_ROWS = 50
        const val NATIVE_ROWS = 25
        const val CLASS_ROWS = 25
        const val WAIT_ROWS = 20
        const val SITE_FRAMES = 6
        const val PACKAGE_SEGMENTS = 4
        const val RESOLVE_COLUMNS = 4
        val RESOLVE_PHASES = listOf(
            "RAW_FIR",
            "IMPORTS",
            "COMPILER_REQUIRED_ANNOTATIONS",
            "COMPANION_GENERATION",
            "SUPER_TYPES",
            "SEALED_CLASS_INHERITORS",
            "TYPES",
            "STATUS",
            "EXPECT_ACTUAL_MATCHING",
            "CONTRACTS",
            "IMPLICIT_TYPES_BODY_RESOLVE",
            "CONSTANT_EVALUATION",
            "ANNOTATION_ARGUMENTS",
            "BODY_RESOLVE",
        )
    }
}

private fun sizeOf(path: Path): Long =
    runCatching {
        val file = path.toFile()
        if (file.isDirectory) file.walkTopDown().filter { it.isFile }.sumOf { it.length() } else file.length()
    }.getOrDefault(0L)

private fun StringBuilder.table(title: String, headers: List<String>, rows: List<List<String>>) {
    if (rows.isEmpty()) return
    appendLine("## $title").appendLine()
    appendLine(headers.joinToString(" | ", "| ", " |"))
    appendLine(headers.joinToString(" | ", "| ", " |") { "---" })
    rows.forEach { row -> appendLine(row.joinToString(" | ", "| ", " |") { it.replace("|", "/") }) }
    appendLine()
}
