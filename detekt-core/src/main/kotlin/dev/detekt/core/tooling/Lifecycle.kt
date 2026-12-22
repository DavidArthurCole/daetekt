package dev.detekt.core.tooling

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.DetektVisitor
import dev.detekt.api.Detektion
import dev.detekt.api.FileProcessListener
import dev.detekt.api.RuleSetProvider
import dev.detekt.core.Analyzer
import dev.detekt.core.FileProcessorLocator
import dev.detekt.core.ProcessingSettings
import dev.detekt.core.SessionPlan
import dev.detekt.core.absolutePath
import dev.detekt.core.config.validation.checkConfiguration
import dev.detekt.core.extensions.handleReportingExtensions
import dev.detekt.core.getRules
import dev.detekt.core.parser.DetektMessageCollector
import dev.detekt.core.planSessions
import dev.detekt.core.rules.createRuleProviders
import dev.detekt.core.runOnSessions
import dev.detekt.core.util.PerformanceMonitor.Phase
import dev.detekt.core.util.Profiler
import dev.detekt.tooling.api.AnalysisMode
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.diagnostics.KaDiagnosticCheckerKind
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.diagnostics.diagnostics
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocationWithRange
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.diagnostics.PsiDiagnosticUtils.getLineAndColumnRangeInPsiFile
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import java.lang.management.ManagementFactory

internal class Lifecycle(
    val baselineConfig: Config,
    val settings: ProcessingSettings,
    val processorsProvider: () -> List<FileProcessListener> = { FileProcessorLocator(settings).load() },
    val ruleSetsProvider: () -> List<RuleSetProvider> = { settings.createRuleProviders() },
) {

    private val profiler: Profiler = settings.monitor.profiler

    private var heapWarned = false

    private fun <R> measure(phase: Phase, block: () -> R): R = settings.monitor.measure(phase, block)

    fun analyze(): Detektion {
        measure(Phase.ValidateConfig) { checkConfiguration(settings, baselineConfig) }
        val analysisMode = settings.spec.projectSpec.analysisMode
        val (filesToAnalyze, initialPlan) = measure(Phase.Parsing) {
            val files = settings.ktFiles
            profiler.fileCount = files.size
            files to sessionPlan(files, analysisMode)
        }
        val plan = when {
            analysisMode != AnalysisMode.Full -> initialPlan

            settings.spec.executionSpec.validateClasspath ->
                measure(Phase.ValidateClasspath) { validateClasspath(filesToAnalyze, initialPlan) }

            else -> {
                settings.debug { "Classpath validation is off. Compiler errors in the sources are not reported." }
                initialPlan
            }
        }
        val (processors, rules) = measure(Phase.LoadingExtensions) {
            val rules = getRules(
                analysisMode = analysisMode,
                ruleSetProviders = ruleSetsProvider.invoke(),
                config = settings.config,
                log = settings::debug,
            )
            processorsProvider.invoke() to rules
        }

        val analyzer = Analyzer(settings, rules.filter { it.ruleInstance.active }, processors, analysisMode)
        val result = measure(Phase.Analyzer) {
            processors.forEach { profiler.span("processor onStart", it.id) { it.onStart(filesToAnalyze) } }
            val issues = if (plan == null) {
                analyzer.run(filesToAnalyze)
            } else {
                warnOnHeapPressure(plan.sessions.size) { analyzer.runMultiSession(filesToAnalyze, plan) }
            }
            val detektion = Detektion(issues, rules.map { it.ruleInstance })
            processors.fold(detektion) { acc, processor ->
                profiler.span("processor onFinish", processor.id) { processor.onFinish(filesToAnalyze, acc) }
            }
        }

        if (profiler.enabled) {
            analyzer.recordFacts()
            profiler.freezeHeapPeak()
            measureTreeWalk(filesToAnalyze, rules.count { it.ruleInstance.active }, analyzer::bindTree)
        }
        return measure(Phase.Reporting) { handleReportingExtensions(settings, result) }
    }

    private fun measureTreeWalk(files: List<KtFile>, activeRules: Int, bind: (KtFile) -> Unit) {
        val start = System.nanoTime()
        var nodes = 0L
        val platform = object : KtTreeVisitorVoid() {
            override fun visitElement(element: PsiElement) {
                nodes++
                super.visitElement(element)
            }
        }
        val own = DetektVisitor()
        val (platformWalks, ownWalks) = profiler.stage("ProfilerTreeWalk") {
            files.forEach(bind)
            files.forEach { it.accept(platform) }
            timedWalks(files, platform) to timedWalks(files, own)
        }
        profiler.fact("active rules", activeRules.toString())
        profiler.fact("syntax tree nodes in all files", (nodes / PLATFORM_PASSES).toString())
        profiler.fact("bare walk of every file, IntelliJ child traversal", platformWalks.joinToString { "$it ms" })
        profiler.fact("bare walk of every file, detekt child traversal", ownWalks.joinToString { "$it ms" })
        profiler.fact(
            "bare walk per active rule, CPU",
            "${ownWalks.min() * activeRules} ms with the detekt traversal, " +
                "${platformWalks.min() * activeRules} ms with the IntelliJ one. Compare with the Rules total",
        )
        profiler.exclude(System.nanoTime() - start)
    }

    private fun timedWalks(files: List<KtFile>, visitor: KtTreeVisitorVoid): List<Long> =
        List(TREE_WALKS) {
            val walkStart = System.nanoTime()
            files.forEach { file -> file.accept(visitor) }
            (System.nanoTime() - walkStart) / NANOS_PER_MILLI
        }

    private fun sessionPlan(files: List<KtFile>, analysisMode: AnalysisMode): SessionPlan? {
        val requested = settings.spec.executionSpec.analysisSessions
        if (requested <= 1) return null
        val count = if (analysisMode == AnalysisMode.Full && !settings.spec.rulesSpec.autoCorrect) {
            minOf(requested, files.size)
        } else {
            1
        }
        if (count <= 1) {
            settings.debug { "Analysis sessions requested: $requested. Running on a single session." }
            return null
        }
        settings.debug { "Running full analysis on $count sessions." }
        profiler.sessionsUsed = count
        return planSessions(files, settings.openAnalysisSessions(count).map { it.ktFiles })
    }

    private fun validateClasspath(files: List<KtFile>, plan: SessionPlan?): SessionPlan? {
        val collector = DetektMessageCollector(
            minSeverity = CompilerMessageSeverity.ERROR,
            debugPrinter = settings::debug,
            warningPrinter = settings::info,
            isDebugEnabled = settings.spec.loggingSpec.debug
        )

        val nextPlan = if (plan == null) {
            profiler.worker(VALIDATE_PASS, 1) { stats ->
                files.forEach { file ->
                    val messages = profiler.file(VALIDATE_PASS, file.virtualFilePath, file.textLength, 1) {
                        compilerMessages(file)
                    }
                    stats.files++
                    stats.chars += file.textLength
                    messages.forEach { it.reportTo(collector) }
                }
            }
            null
        } else {
            val results = warnOnHeapPressure(plan.sessions.size) {
                runOnSessions(plan, VALIDATE_PASS, profiler, ::compilerMessages)
            }
            files.forEach { file ->
                results.byPath[file.absolutePath()].orEmpty().forEach { it.reportTo(collector) }
            }
            plan.withOwners(results.owners)
        }

        collector.printIssuesCountIfAny()
        return nextPlan
    }

    private fun <R> warnOnHeapPressure(sessions: Int, block: () -> R): R {
        val startNanos = System.nanoTime()
        val startGcMillis = gcMillis()
        val result = block()
        val wallMillis = (System.nanoTime() - startNanos) / NANOS_PER_MILLI
        val gcShare = if (wallMillis > 0) (gcMillis() - startGcMillis) * PERCENT / wallMillis else 0
        if (wallMillis >= MIN_WALL_MILLIS && gcShare >= GC_SHARE_LIMIT && !heapWarned) {
            heapWarned = true
            val heap = Runtime.getRuntime().maxMemory() / BYTES_PER_MEGABYTE
            settings.info(
                "Garbage collection took $gcShare% of a pass on $sessions analysis sessions. " +
                    "The JVM heap of $heap MB is too small for this many sessions. " +
                    "Raise the heap or lower the number of analysis sessions."
            )
        }
        return result
    }

    private fun gcMillis(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0L) }

    private companion object {
        const val VALIDATE_PASS = "validate"
        const val TREE_WALKS = 3
        const val PLATFORM_PASSES = TREE_WALKS + 1
        const val NANOS_PER_MILLI = 1_000_000L
        const val PERCENT = 100L
        const val MIN_WALL_MILLIS = 5_000L
        const val GC_SHARE_LIMIT = 30L
        const val BYTES_PER_MEGABYTE = 1024L * 1024L
    }
}

private class CompilerMessage(
    val severity: CompilerMessageSeverity,
    val message: String,
    val location: CompilerMessageSourceLocation?,
) {
    fun reportTo(collector: DetektMessageCollector) {
        collector.report(severity, message, location)
    }
}

@OptIn(KaExperimentalApi::class)
private fun compilerMessages(file: KtFile): List<CompilerMessage> =
    analyze(file) {
        file.diagnostics().withCheckers(KaDiagnosticCheckerKind.COMMON).map { diagnostic ->
            val lineAndColumnRange =
                getLineAndColumnRangeInPsiFile(diagnostic.psi.containingFile, diagnostic.psi.textRange)

            val location = CompilerMessageLocationWithRange.create(
                diagnostic.psi.containingFile.virtualFile.path,
                lineAndColumnRange.start.line,
                lineAndColumnRange.start.column,
                lineAndColumnRange.end.line,
                lineAndColumnRange.end.column,
                lineAndColumnRange.start.lineContent
            )
            CompilerMessage(diagnostic.severity.toCompilerMessageSeverity(), diagnostic.defaultMessage, location)
        }.toList()
    }

private fun KaSeverity.toCompilerMessageSeverity(): CompilerMessageSeverity =
    when (this) {
        KaSeverity.ERROR -> CompilerMessageSeverity.ERROR
        KaSeverity.WARNING -> CompilerMessageSeverity.WARNING
        KaSeverity.INFO -> CompilerMessageSeverity.INFO
    }
