package dev.detekt.core.settings

import dev.detekt.core.util.Profiler
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.spec.ProcessingSpec
import org.jetbrains.kotlin.cli.common.config.kotlinSourceRoots
import org.jetbrains.kotlin.cli.jvm.config.jvmClasspathRoots
import org.jetbrains.kotlin.config.CompilerConfiguration
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

internal class AnalysisSessions(spec: ProcessingSpec, private val profiler: Profiler) {

    val primary: EnvironmentFacade

    private val extras = mutableListOf<Future<EnvironmentFacade>>()

    private val contents = SourceContents()

    private var stubs: SourceStubs? = null

    private val configuration: CompilerConfiguration =
        compilerConfiguration(spec.projectSpec, spec.compilerSpec, spec.loggingSpec)

    init {
        contents.preload(configuration.kotlinSourceRoots.map { File(it.path) })
        configuration.jvmClasspathRoots.forEach(contents::isDirectory)
        val eager = if (spec.projectSpec.analysisMode == AnalysisMode.Full && !spec.rulesSpec.autoCorrect) {
            minOf(spec.executionSpec.analysisSessions, configuration.kotlinSourceRoots.size) - 1
        } else {
            0
        }
        if (eager > 0) stubs = SourceStubs(eager + 1)
        primary = runCatching { EnvironmentFacade(configuration, contents, stubs) { start(eager) } }
            .getOrElse { error ->
                disposeExtras()
                throw error
            }
    }

    fun open(count: Int): List<EnvironmentAware> {
        start(count - 1 - extras.size)
        val outcomes = profiler.unsampled { extras.take(count - 1).map { future -> runCatching { future.get() } } }
        outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { error ->
            throw (error as? ExecutionException)?.cause ?: error
        }
        val sessions = listOf<EnvironmentAware>(primary) + outcomes.map { it.getOrThrow() }
        stubs?.let { shared ->
            profiler.fact("shared source stubs", shared.summary())
            shared.release()
        }
        return sessions
    }

    fun close() {
        disposeExtras()
        primary.close()
    }

    private fun start(missing: Int) {
        if (missing <= 0) return
        val firstNumber = extras.size + 2
        val threadNumber = AtomicInteger()
        val pool = Executors.newFixedThreadPool(missing) { runnable ->
            Thread(runnable, "detekt-session-open-${firstNumber + threadNumber.getAndIncrement()}")
                .apply { isDaemon = true }
        }
        repeat(missing) { index ->
            val copy = configuration.copy()
            val number = firstNumber + index
            extras += pool.submit(
                Callable { profiler.worker("open session", number) { EnvironmentFacade(copy, contents, stubs) } }
            )
        }
        pool.shutdown()
    }

    private fun disposeExtras() {
        extras.forEach { future -> runCatching { future.get() }.getOrNull()?.dispose() }
    }
}
