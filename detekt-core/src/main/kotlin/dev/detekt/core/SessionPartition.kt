package dev.detekt.core

import dev.detekt.core.util.Profiler
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class SessionPlan(val sessions: List<Map<Path, KtFile>>, val slices: List<List<Path>>) {

    fun withOwners(owners: Map<Path, Int>): SessionPlan {
        val planned = slices.flatMapIndexed { index, slice -> slice.map { it to index } }
        return SessionPlan(
            sessions,
            List(sessions.size) { index ->
                planned.filter { (path, original) -> (owners[path] ?: original) == index }.map { it.first }
            },
        )
    }
}

internal class SessionResults<T : Any>(val byPath: Map<Path, T>, val owners: Map<Path, Int>)

internal fun partitionFiles(files: List<Pair<Path, Int>>, count: Int): List<Set<Path>> {
    require(count >= 1) { "count must be at least 1 but was $count." }
    val sorted = files.sortedBy { it.first }
    val total = sorted.sumOf { it.second.toLong() }
    val slices = mutableListOf<Set<Path>>()
    val current = mutableSetOf<Path>()
    var consumed = 0L
    sorted.forEachIndexed { index, (path, size) ->
        current.add(path)
        consumed += size
        val remainingFiles = sorted.size - index - 1
        val remainingSlices = count - slices.size - 1
        val boundary = total * (slices.size + 1) / count
        if (remainingSlices > 0 && (consumed >= boundary || remainingFiles <= remainingSlices)) {
            slices.add(current.toSet())
            current.clear()
        }
    }
    if (current.isNotEmpty()) slices.add(current.toSet())
    return slices
}

internal fun planSessions(primaryFiles: List<KtFile>, sessionFiles: List<List<KtFile>>): SessionPlan {
    val slices = partitionFiles(primaryFiles.map { it.absolutePath() to it.textLength }, sessionFiles.size)
    return SessionPlan(
        sessions = sessionFiles.map { files -> files.associateBy { it.absolutePath() } },
        slices = List(sessionFiles.size) { index -> slices.getOrNull(index)?.toList().orEmpty() },
    )
}

internal fun <T : Any> runOnSessions(
    plan: SessionPlan,
    pass: String,
    profiler: Profiler,
    work: (KtFile) -> T,
): SessionResults<T> {
    val threadNumber = AtomicInteger()
    val failed = AtomicBoolean(false)
    val queues = plan.slices.map(::SliceQueue)
    val results = ConcurrentHashMap<Path, T>()
    val owners = ConcurrentHashMap<Path, Int>()
    val pool = Executors.newFixedThreadPool(plan.sessions.size) { runnable ->
        Thread(runnable, "detekt-session-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
    }
    try {
        val futures = plan.sessions.mapIndexed { index, files ->
            pool.submit(
                Callable {
                    profiler.worker(pass, index + 1) { stats ->
                        var own = queues[index].takeFirst()
                        var next = own ?: steal(queues)
                        while (next != null && !failed.get()) {
                            val path: Path = next
                            val stolen = own == null
                            val file = files.getValue(path)
                            results[path] = profiler.file(pass, file.virtualFilePath, file.textLength, index + 1) {
                                runCatching { work(file) }.onFailure { failed.set(true) }.getOrThrow()
                            }
                            owners[path] = index
                            stats.files++
                            stats.chars += file.textLength
                            if (stolen) stats.stolen++
                            own = queues[index].takeFirst()
                            next = own ?: steal(queues)
                        }
                    }
                }
            )
        }
        val outcomes = profiler.unsampled { futures.map { future -> runCatching { future.get() } } }
        outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { error ->
            throw (error as? ExecutionException)?.cause ?: error
        }
        return SessionResults(results, owners)
    } finally {
        pool.shutdown()
    }
}

private fun steal(queues: List<SliceQueue>): Path? {
    while (true) {
        val victim = queues.maxByOrNull { it.remaining() }?.takeIf { it.remaining() > 0 } ?: return null
        victim.takeLast()?.let { return it }
    }
}

private class SliceQueue(private val paths: List<Path>) {
    private var head = 0
    private var tail = paths.size

    @Synchronized
    fun takeFirst(): Path? = if (head < tail) paths[head++] else null

    @Synchronized
    fun takeLast(): Path? = if (head < tail) paths[--tail] else null

    @Synchronized
    fun remaining(): Int = tail - head
}
