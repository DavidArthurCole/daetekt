package dev.detekt.core.util

import dev.detekt.core.MULTI_SESSION_RULE_SET
import dev.detekt.core.MultiSessionRuleSetProvider
import dev.detekt.core.ResolvedCallRule
import dev.detekt.core.stdlibClasspath
import dev.detekt.core.tooling.AnalysisFacade
import dev.detekt.core.tooling.Lifecycle
import dev.detekt.core.writeRuleConfig
import dev.detekt.core.writeSharedCallFixture
import dev.detekt.test.utils.NullPrintStream
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.spec.ProcessingSpec
import dev.detekt.tooling.api.spec.RulesSpec
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

class ProfilerSpec {

    @Test
    fun `a disabled profiler runs the blocks and records nothing`() {
        val profiler = Profiler(false)

        val value = profiler.stage("Stage") { profiler.span("category", "name") { 1 } }
        val worked = profiler.worker("pass", 1) { stats -> stats.files++ }

        assertThat(value).isEqualTo(1)
        assertThat(worked).isZero()
        assertThat(profiler.stageSamples).isEmpty()
        assertThat(profiler.workerSamples).isEmpty()
    }

    @Test
    fun `spans stages workers and files reach the rendered profile`() {
        val profiler = Profiler(true)

        profiler.stage("Analyzer") {
            profiler.worker("analyze", 2) { stats ->
                profiler.file("analyze", "/src/A.kt", 100, 2) { stats.files++ }
                profiler.span("rule", "style:Slow", "A.kt") { Thread.sleep(2) }
                profiler.span("rule", "style:Fast", "A.kt") { }
            }
        }
        val rendered = profiler.render(emptyList())

        assertThat(rendered)
            .startsWith("# detekt profile")
            .contains("<!-- summary: sessions=1;files=0;total s=")
            .contains("## Stages", "| Analyzer |")
            .contains("## Workers", "| analyze | 2 |")
            .contains("## Slowest files in pass analyze", "| /src/A.kt | 2 | 100 |")
            .contains("| style:Slow |", "| style:Fast |")
        assertThat(rendered.indexOf("style:Slow")).isLessThan(rendered.indexOf("style:Fast"))
    }

    @Test
    fun `a run with a profile output writes the profile for every session`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "ResolvedCallRule")
        val profile = dir.resolve("out/profile.md")
        val spec = ProcessingSpec {
            project {
                basePath = dir
                inputPaths = listOf(dir.resolve("src"))
                analysisMode = AnalysisMode.Full
            }
            compiler { classpath = stdlibClasspath }
            config {
                shouldValidateBeforeAnalysis = false
                configPaths = listOf(dir.resolve("config.yml"))
            }
            rules { failurePolicy = RulesSpec.FailurePolicy.NeverFail }
            logging {
                outputChannel = NullPrintStream()
                errorChannel = NullPrintStream()
            }
            execution {
                analysisSessions = SESSIONS
                profileOutput = profile
            }
        }

        val result = AnalysisFacade(spec).runAnalysis { settings ->
            Lifecycle(
                settings.config,
                settings,
                processorsProvider = { emptyList() },
                ruleSetsProvider = { listOf(MultiSessionRuleSetProvider(listOf(::ResolvedCallRule))) },
            )
        }

        assertThat(result.error).isNull()
        assertThat(profile.exists()).isTrue()
        assertThat(profile.readText())
            .contains("sessions=$SESSIONS;files=${FILE_COUNT + 1};")
            .contains("| validate |", "| analyze |")
            .contains("| $MULTI_SESSION_RULE_SET:ResolvedCallRule |")
            .contains("| CloseSettings |", "| OutputReports |")
    }

    private companion object {
        const val FILE_COUNT = 8
        const val SESSIONS = 3
    }
}
