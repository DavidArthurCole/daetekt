package dev.detekt.core

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.FileProcessListener
import dev.detekt.api.Finding
import dev.detekt.api.Issue
import dev.detekt.api.Location
import dev.detekt.api.Rule
import dev.detekt.api.RuleInstance
import dev.detekt.api.Severity
import dev.detekt.api.internal.whichDetekt
import dev.detekt.api.valueOrDefault
import dev.detekt.core.settings.TreeReferences
import dev.detekt.core.suppressors.isSuppressedBy
import dev.detekt.core.util.Profiler
import dev.detekt.core.util.pathFilters
import dev.detekt.core.util.pathRelativeTo
import dev.detekt.suppressors.buildSuppressors
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.utils.PathFilters
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path

internal class Analyzer(
    private val settings: ProcessingSettings,
    private val rules: List<RuleDescriptor>,
    private val processors: List<FileProcessListener>,
    private val analysisMode: AnalysisMode,
) {
    private val profiler: Profiler = settings.monitor.profiler
    private val basePath: Path = settings.spec.projectSpec.basePath
    private val treeReferences = TreeReferences()
    private val filteredRules: List<FilteredRule> = rules.map { descriptor ->
        FilteredRule(descriptor, descriptor.config.parent?.pathFilters(), descriptor.config.pathFilters())
    }

    fun run(ktFiles: Collection<KtFile>): List<Issue> {
        val languageVersionSettings = settings.languageVersionSettings

        return if (settings.spec.executionSpec.parallelAnalysis && analysisMode != AnalysisMode.Full) {
            runAsync(ktFiles, languageVersionSettings)
        } else {
            runSync(ktFiles, languageVersionSettings)
        }
    }

    fun runMultiSession(primaryFiles: Collection<KtFile>, plan: SessionPlan): List<Issue> {
        val languageVersionSettings = settings.languageVersionSettings
        val results = runOnSessions(plan, ANALYZE_PASS, profiler) { file ->
            runCatching { analyze(file, languageVersionSettings) }.getOrElse { throwIllegalStateException(file, it) }
        }
        return profiler.span("analyzer", "processors after sessions") {
            primaryFiles.flatMap { file ->
                processors.forEach { onProcess(it, file) }
                val issues = results.byPath[file.absolutePath()].orEmpty()
                processors.forEach { onProcessComplete(it, file, issues) }
                issues
            }
        }
    }

    fun recordFacts() {
        profiler.fact("stub based elements bound to the syntax tree", treeReferences.summary())
    }

    fun bindTree(file: KtFile) {
        if (analysisMode == AnalysisMode.Full) treeReferences.bind(file)
    }

    private fun runSync(ktFiles: Collection<KtFile>, languageVersionSettings: LanguageVersionSettings): List<Issue> =
        profiler.worker(ANALYZE_PASS, 1) { stats ->
            ktFiles.flatMap { file ->
                processors.forEach { onProcess(it, file) }
                val issues = profiler.file(ANALYZE_PASS, file.virtualFilePath, file.textLength, 1) {
                    runCatching { analyze(file, languageVersionSettings) }.fold(
                        onSuccess = { it },
                        onFailure = { throwIllegalStateException(file, it) }
                    )
                }
                stats.files++
                stats.chars += file.textLength
                processors.forEach { onProcessComplete(it, file, issues) }
                issues
            }
        }

    private fun onProcess(processor: FileProcessListener, file: KtFile) {
        profiler.span("processor onProcess", processor.id, file.name) { processor.onProcess(file) }
    }

    private fun onProcessComplete(processor: FileProcessListener, file: KtFile, issues: List<Issue>) {
        profiler.span("processor onProcessComplete", processor.id, file.name) {
            processor.onProcessComplete(file, issues)
        }
    }

    private fun runAsync(ktFiles: Collection<KtFile>, languageVersionSettings: LanguageVersionSettings): List<Issue> {
        val service = settings.taskPool
        val tasks: TaskList<List<Issue>?> = ktFiles.map { file ->
            service.task {
                processors.forEach { it.onProcess(file) }
                val issues = analyze(file, languageVersionSettings)
                processors.forEach { it.onProcessComplete(file, issues) }
                issues
            }.recover { throwIllegalStateException(file, it) }
        }
        return awaitAll(tasks).filterNotNull().flatten()
    }

    private fun analyze(file: KtFile, languageVersionSettings: LanguageVersionSettings): List<Issue> {
        val fileName = file.name
        bindTree(file)
        val selected = profiler.span("analyzer", "select rules for file", fileName) {
            val relativePath = lazy(LazyThreadSafetyMode.NONE) { file.pathRelativeTo(basePath) }
            filteredRules.asSequence()
                .filter { it.accepts(relativePath) }
                .map { it to it.descriptor.ruleProvider(it.descriptor.config) }
                .filterNot { (filtered, rule) ->
                    val ruleInstance = filtered.descriptor.ruleInstance
                    file.isSuppressedBy(ruleInstance.id, rule.aliases, ruleInstance.ruleSetId)
                }
                .partition { (_, rule) -> rule.autoCorrect }
        }
        val (correctableRules, otherRules) = selected

        return (correctableRules + otherRules).flatMap { (filtered, rule) ->
            val ruleInstance = filtered.descriptor.ruleInstance
            val findings = profiler.span("rule", filtered.spanName, fileName) {
                profiler.activity(filtered.spanName) { rule.visitFile(file, languageVersionSettings) }
            }
            profiler.span("analyzer", "filter and convert findings", fileName) {
                findings
                    .filterNot {
                        it.entity.ktElement.isSuppressedBy(ruleInstance.id, rule.aliases, ruleInstance.ruleSetId)
                    }
                    .filterSuppressedFindings(rule, analysisMode, file)
                    .map { it.toIssue(ruleInstance, ruleInstance.severity, basePath) }
            }
        }
    }

    private class FilteredRule(
        val descriptor: RuleDescriptor,
        private val ruleSetFilters: PathFilters?,
        private val ruleFilters: PathFilters?,
    ) {
        val spanName: String = "${descriptor.ruleInstance.ruleSetId}:${descriptor.ruleInstance.id}"

        fun accepts(relativePath: Lazy<Path>): Boolean =
            ruleSetFilters?.isIgnored(relativePath.value) != true && ruleFilters?.isIgnored(relativePath.value) != true
    }

    private companion object {
        const val ANALYZE_PASS = "analyze"
    }
}

private fun List<Finding>.filterSuppressedFindings(
    rule: Rule,
    analysisMode: AnalysisMode,
    file: KtFile,
): List<Finding> {
    val suppressors = buildSuppressors(rule, analysisMode)
    if (suppressors.isEmpty()) return this
    // Some rules (e.g. the ktlint wrapper) report findings on a copy of the file. That copy is not part of the
    // analysis session, so its elements can't be resolved and only the suppressors of the light mode are safe.
    val lightSuppressors by lazy(LazyThreadSafetyMode.NONE) { buildSuppressors(rule, AnalysisMode.Light) }
    return filter { finding ->
        val applicableSuppressors =
            if (finding.entity.ktElement.containingKtFile == file) suppressors else lightSuppressors
        applicableSuppressors.none { suppressor -> suppressor.shouldSuppress(finding) }
    }
}

private fun throwIllegalStateException(file: KtFile, error: Throwable): Nothing {
    val message = """
        Analyzing ${file.absolutePath()} led to an exception.
        Location: ${error.stackTrace.firstOrNull()?.toString()}
        The original exception type was: ${error.javaClass.name}
        The original exception message was: ${error.localizedMessage}
        Running detekt '${whichDetekt()}' on Java '${whichJava()}' on OS '${whichOS()}'
        If the exception message does not help, please feel free to create an issue on our GitHub page.
    """.trimIndent()
    throw IllegalStateException(message, error)
}

private fun Finding.toIssue(rule: RuleInstance, severity: Severity, basePath: Path): Issue =
    Issue(
        ruleInstance = rule,
        entity = entity.toIssue(basePath),
        references = references.map { it.toIssue(basePath) },
        message = message,
        severity = severity,
        suppressReasons = suppressReasons,
    )

private fun Entity.toIssue(basePath: Path): Issue.Entity = Issue.Entity(signature, location.toIssue(basePath))

private fun Location.toIssue(basePath: Path): Issue.Location =
    Issue.Location(source, endSource, text, basePath.relativize(path))

private val Rule.aliases: Set<String> get() = config.valueOrDefault(Config.ALIASES_KEY, emptyList<String>()).toSet()
