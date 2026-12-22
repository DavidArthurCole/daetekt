@file:OptIn(KaExperimentalApi::class)

package dev.detekt.core

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.FileProcessListener
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider
import dev.detekt.core.tooling.AnalysisFacade
import dev.detekt.core.tooling.Lifecycle
import dev.detekt.test.utils.NullPrintStream
import dev.detekt.test.utils.createEnvironment
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.AnalysisResult
import dev.detekt.tooling.api.spec.ProcessingSpec
import dev.detekt.tooling.api.spec.RulesSpec
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.resolution.function
import org.jetbrains.kotlin.analysis.api.resolution.single
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.resolution.tryResolveCall
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.psi.KtCallExpression
import java.io.File
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal const val MULTI_SESSION_RULE_SET = "multi-session"

internal val stdlibClasspath: List<Path> = listOf(jarOf(Unit::class.java))

internal fun jarOf(type: Class<*>): Path = Path.of(type.protectionDomain.codeSource.location.toURI())

@Suppress("FunctionOnlyReturningConstant")
fun classDirectoryMarker(): Int = 1

@Suppress("FunctionOnlyReturningConstant")
internal fun friendPathMarker(): Int = 2

internal fun unresolvedTypeSource(name: String, type: String): String =
    """
        package fixture

        val $name: $type? = null

    """.trimIndent()

internal fun writeMarkerCallFixture(dir: Path, fileCount: Int, marker: String): Path {
    val sources = dir.resolve("src").createDirectories()
    repeat(fileCount) { index ->
        val name = "Marker%02d".format(Locale.ROOT, index)
        sources.resolve("$name.kt").writeText(
            """
                package fixture

                class $name {
                    fun use(): Int = dev.detekt.core.$marker()
                }
            """.trimIndent()
        )
    }
    return sources
}

internal class ResolvedCallRule(config: Config) :
    Rule(config, "Reports the resolved callee of every call."),
    RequiresAnalysisApi {

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val callee = analyze(expression) {
            expression.tryResolveCall()?.single?.function?.symbol?.callableId?.asSingleFqName()?.asString()
        }
        report(Finding(Entity.from(expression), "resolved=$callee"))
    }
}

internal class MultiSessionRuleSetProvider(private val ruleProviders: List<(Config) -> Rule>) : RuleSetProvider {
    override val ruleSetId = RuleSetId(MULTI_SESSION_RULE_SET)
    override fun instance() = RuleSet(ruleSetId, ruleProviders)
}

internal fun writeSharedCallFixture(dir: Path, fileCount: Int): Path {
    val sources = dir.resolve("src").createDirectories()
    sources.resolve("Shared.kt").writeText(
        """
            package fixture

            object Shared {
                fun value(index: Int): Int = index
            }
        """.trimIndent()
    )
    repeat(fileCount) { index ->
        val name = "File%02d".format(Locale.ROOT, index)
        sources.resolve("$name.kt").writeText(
            """
                package fixture

                class $name {
                    fun use(): Int = Shared.value($index)
                }
            """.trimIndent()
        )
    }
    return sources
}

internal fun classpathJars(vararg prefixes: String): List<Path> {
    val candidates = listOf(
        System.getProperty("detekt.stress.libraries").orEmpty(),
        System.getProperty("java.class.path"),
    )
        .flatMap { it.split(File.pathSeparator) }
        .filter { it.isNotBlank() }
        .map { Path.of(it) } + createEnvironment().jvmClasspathRoots
    val existing = candidates.map { it.toAbsolutePath() }.filter { it.exists() }
    return prefixes.map { prefix ->
        existing.firstOrNull { it.fileName.toString().startsWith(prefix) }
            ?: error("No existing jar starting with '$prefix' on the test classpath: $existing")
    }
}

internal fun writeJavaInteropFixture(dir: Path, fileCount: Int): Path {
    val sources = writeSharedCallFixture(dir, 0)
    val jdkTypes = listOf(
        "java.util.concurrent.ConcurrentHashMap<String, Int>()",
        "java.util.TreeMap<String, Int>()",
        "java.util.LinkedHashMap<String, Int>()",
        "java.util.concurrent.ConcurrentSkipListMap<String, Int>()",
        "java.util.HashMap<String, Int>()",
        "java.util.WeakHashMap<String, Int>()",
    )
    repeat(fileCount) { index ->
        val name = "Interop%02d".format(Locale.ROOT, index)
        sources.resolve("$name.kt").writeText(
            """
                package fixture

                class $name {
                    fun use(): Int {
                        val map = ${jdkTypes[index % jdkTypes.size]}
                        map.put("k$index", Shared.value($index))
                        val text = java.lang.StringBuilder().append($index).reverse().toString()
                        org.assertj.core.api.Assertions.assertThat(map.size)
                        org.junit.jupiter.api.Assertions.assertTrue(text.isNotEmpty())
                        return listOf(text.length, map.size).map { it + 1 }.sum()
                    }
                }
            """.trimIndent()
        )
    }
    return sources
}

internal fun writeRuleConfig(dir: Path, vararg ruleNames: String): Path {
    val rules = ruleNames.joinToString("\n") { "  $it:\n    active: true" }
    return dir.resolve("config.yml").apply { writeText("$MULTI_SESSION_RULE_SET:\n$rules\n") }
}

@Suppress("LongParameterList")
internal fun runMultiSessionAnalysis(
    dir: Path,
    sessions: Int,
    ruleProviders: List<(Config) -> Rule>,
    processors: List<FileProcessListener> = emptyList(),
    mode: AnalysisMode = AnalysisMode.Full,
    correct: Boolean = false,
    output: Appendable = NullPrintStream(),
    libraries: List<Path> = stdlibClasspath,
    compilerArgs: List<String> = emptyList(),
    validate: Boolean = true,
): AnalysisResult {
    val spec = ProcessingSpec {
        project {
            basePath = dir
            inputPaths = listOf(dir.resolve("src"))
            analysisMode = mode
        }
        compiler {
            classpath = libraries
            freeCompilerArgs = compilerArgs
        }
        config {
            shouldValidateBeforeAnalysis = false
            configPaths = listOf(dir.resolve("config.yml"))
        }
        rules {
            autoCorrect = correct
            failurePolicy = RulesSpec.FailurePolicy.NeverFail
        }
        logging {
            outputChannel = output
            errorChannel = NullPrintStream()
        }
        execution {
            analysisSessions = sessions
            validateClasspath = validate
        }
    }
    return AnalysisFacade(spec).runAnalysis { settings ->
        Lifecycle(
            settings.config,
            settings,
            processorsProvider = { processors },
            ruleSetsProvider = { listOf(MultiSessionRuleSetProvider(ruleProviders)) },
        )
    }
}
