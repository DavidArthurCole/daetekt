package dev.detekt.core

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import dev.detekt.api.Config
import dev.detekt.api.Detektion
import dev.detekt.api.Entity
import dev.detekt.api.FileProcessListener
import dev.detekt.api.Finding
import dev.detekt.api.Issue
import dev.detekt.api.Rule
import dev.detekt.test.utils.StringPrintStream
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.UnexpectedError
import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.kotlin.psi.KtFile
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.isDirectory
import kotlin.io.path.writeText

class MultiSessionAnalysisSpec {

    @Test
    fun `several sessions report the same issues in the same order as one session`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "ResolvedCallRule")

        val single = runMultiSessionAnalysis(dir, 1, listOf(::ResolvedCallRule))
        val multi = runMultiSessionAnalysis(dir, SESSIONS, listOf(::ResolvedCallRule))

        assertThat(single.error).isNull()
        assertThat(multi.error).isNull()
        val expected = single.container?.issues.orEmpty()
        assertThat(expected).hasSize(FILE_COUNT)
        assertThat(expected.map(Issue::message)).containsOnly("resolved=fixture.Shared.value")
        assertThat(multi.container?.issues).isEqualTo(expected)
    }

    @Test
    fun `a class directory on the classpath resolves the same on one and several sessions`(@TempDir dir: Path) {
        val classes = jarOf(ProjectProbe::class.java)
        assumeTrue(classes.isDirectory())
        writeMarkerCallFixture(dir, FILE_COUNT, "classDirectoryMarker")
        writeRuleConfig(dir, "ResolvedCallRule")
        val libraries = stdlibClasspath.plusElement(classes)

        val single = runMultiSessionAnalysis(dir, 1, listOf(::ResolvedCallRule), libraries = libraries)
        val multi = runMultiSessionAnalysis(dir, SESSIONS, listOf(::ResolvedCallRule), libraries = libraries)

        assertThat(single.error).isNull()
        assertThat(multi.error).isNull()
        val expected = single.container?.issues.orEmpty()
        assertThat(expected.map(Issue::message))
            .hasSize(FILE_COUNT)
            .containsOnly("resolved=dev.detekt.core.classDirectoryMarker")
        assertThat(multi.container?.issues).isEqualTo(expected)
    }

    @Test
    fun `a class directory given as a friend path resolves the same on one and several sessions`(@TempDir dir: Path) {
        val classes = jarOf(ProjectProbe::class.java)
        assumeTrue(classes.isDirectory())
        writeMarkerCallFixture(dir, FILE_COUNT, "friendPathMarker")
        writeRuleConfig(dir, "ResolvedCallRule")
        val libraries = stdlibClasspath.plusElement(classes)
        val friends = listOf("-Xfriend-paths=$classes")
        val rules: List<(Config) -> Rule> = listOf(::ResolvedCallRule)

        val single = runMultiSessionAnalysis(dir, 1, rules, libraries = libraries, compilerArgs = friends)
        val multi = runMultiSessionAnalysis(dir, SESSIONS, rules, libraries = libraries, compilerArgs = friends)

        assertThat(single.error).isNull()
        assertThat(multi.error).isNull()
        val expected = single.container?.issues.orEmpty()
        assertThat(expected).hasSize(FILE_COUNT)
        assertThat(multi.container?.issues).isEqualTo(expected)
    }

    @Test
    fun `sessions with their own source stubs report the same issues`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "ResolvedCallRule")
        val shared = runMultiSessionAnalysis(dir, SESSIONS, listOf(::ResolvedCallRule))

        System.setProperty(OWN_STUBS_PROPERTY, "true")
        val own = try {
            runMultiSessionAnalysis(dir, SESSIONS, listOf(::ResolvedCallRule))
        } finally {
            System.clearProperty(OWN_STUBS_PROPERTY)
        }

        assertThat(shared.error).isNull()
        assertThat(own.error).isNull()
        assertThat(shared.container?.issues).hasSize(FILE_COUNT)
        assertThat(own.container?.issues).isEqualTo(shared.container?.issues)
    }

    @Test
    fun `every session runs on its own thread at the same time`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "ProjectProbeRule")
        val probe = ProjectProbe(SESSIONS)

        val result = runMultiSessionAnalysis(dir, SESSIONS, probeRule(probe))

        assertThat(result.error).isNull()
        assertThat(probe.overlapped).containsExactly(true)
        assertThat(probe.projects()).hasSize(SESSIONS)
        assertThat(probe.threads()).hasSize(SESSIONS).allSatisfy { assertThat(it).startsWith("detekt-session-") }
        assertThat(probe.seen).hasSize(SESSIONS)
    }

    @Test
    fun `one requested session uses a single session`(@TempDir dir: Path) {
        assertThat(projectsSeen(dir, sessions = 1)).isEqualTo(1)
    }

    @Test
    fun `auto correct uses a single session`(@TempDir dir: Path) {
        assertThat(projectsSeen(dir, correct = true)).isEqualTo(1)
    }

    @Test
    fun `light analysis mode uses a single session`(@TempDir dir: Path) {
        assertThat(projectsSeen(dir, mode = AnalysisMode.Light)).isEqualTo(1)
    }

    @Test
    fun `a single input file uses a single session`(@TempDir dir: Path) {
        assertThat(projectsSeen(dir, fileCount = 0)).isEqualTo(1)
    }

    @Test
    fun `processors see every file once on the files passed to onFinish`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "ResolvedCallRule")

        val single = runMultiSessionAnalysis(dir, 1, listOf(::ResolvedCallRule), listOf(CountingProcessor()))
        val multi = runMultiSessionAnalysis(dir, SESSIONS, listOf(::ResolvedCallRule), listOf(CountingProcessor()))

        assertThat(single.container?.userData)
            .containsEntry(VISITED, FILE_COUNT + 1)
            .containsEntry(ISSUES, FILE_COUNT)
        assertThat(multi.container?.userData).isEqualTo(single.container?.userData)
    }

    @Test
    fun `a failing rule fails the run after every session has stopped`(@TempDir dir: Path) {
        writeSharedCallFixture(dir, FILE_COUNT)
        writeRuleConfig(dir, "FailingRule")
        val active = AtomicInteger()
        val failingRule: (Config) -> Rule = { config -> FailingRule(config, active) }

        val result = runMultiSessionAnalysis(dir, SESSIONS, listOf(failingRule))

        val error = result.error
        assertThat(error).isInstanceOf(UnexpectedError::class.java)
        assertThat((error as UnexpectedError).cause)
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("File00.kt led to an exception")
        assertThat(active.get()).isZero()
    }

    @Test
    fun `compiler errors are counted the same on one and several sessions`(@TempDir dir: Path) {
        val sources = writeSharedCallFixture(dir, FILE_COUNT)
        sources.resolve("Aaa.kt").writeText(unresolvedTypeSource("first", "MissingFirst"))
        sources.resolve("Zzz.kt").writeText(unresolvedTypeSource("last", "MissingLast"))
        writeRuleConfig(dir, "ResolvedCallRule")

        val single = compilerErrorLine(dir, 1)
        val multi = compilerErrorLine(dir, SESSIONS)

        assertThat(single).isNotNull().doesNotContain("There were 1 compiler")
        assertThat(multi).isEqualTo(single)
    }

    @Test
    fun `without classpath validation the issues are the same and compiler errors are not counted`(@TempDir dir: Path) {
        val sources = writeSharedCallFixture(dir, FILE_COUNT)
        sources.resolve("Aaa.kt").writeText(unresolvedTypeSource("first", "MissingFirst"))
        sources.resolve("Zzz.kt").writeText(unresolvedTypeSource("last", "MissingLast"))
        writeRuleConfig(dir, "ResolvedCallRule")
        val rules: List<(Config) -> Rule> = listOf(::ResolvedCallRule)
        val validated = runMultiSessionAnalysis(dir, SESSIONS, rules)

        assertThat(compilerErrorLine(dir, SESSIONS)).isNotNull()
        assertThat(compilerErrorLine(dir, SESSIONS, validate = false)).isNull()
        assertThat(compilerErrorLine(dir, 1, validate = false)).isNull()
        val skipped = runMultiSessionAnalysis(dir, SESSIONS, rules, validate = false)
        val skippedOnOne = runMultiSessionAnalysis(dir, 1, rules, validate = false)

        assertThat(validated.container?.issues).hasSize(FILE_COUNT)
        assertThat(skipped.container?.issues).isEqualTo(validated.container?.issues)
        assertThat(skippedOnOne.container?.issues).isEqualTo(validated.container?.issues)
    }

    private fun compilerErrorLine(dir: Path, sessions: Int, validate: Boolean = true): String? {
        val output = StringPrintStream()
        val result =
            runMultiSessionAnalysis(dir, sessions, listOf(::ResolvedCallRule), output = output, validate = validate)
        assertThat(result.error).isNull()
        return output.toString().lineSequence().firstOrNull { "compiler errors found" in it }
    }

    private fun probeRule(probe: ProjectProbe): List<(Config) -> Rule> =
        listOf { config -> ProjectProbeRule(config, probe) }

    private fun projectsSeen(
        dir: Path,
        sessions: Int = SESSIONS,
        correct: Boolean = false,
        mode: AnalysisMode = AnalysisMode.Full,
        fileCount: Int = FILE_COUNT,
    ): Int {
        writeSharedCallFixture(dir, fileCount)
        writeRuleConfig(dir, "ProjectProbeRule")
        val probe = ProjectProbe(1)
        val result = runMultiSessionAnalysis(dir, sessions, probeRule(probe), mode = mode, correct = correct)
        assertThat(result.error).isNull()
        assertThat(probe.threads()).containsExactly(Thread.currentThread().name)
        return probe.projects().size
    }

    private companion object {
        const val FILE_COUNT = 8
        const val SESSIONS = 3
        const val OWN_STUBS_PROPERTY = "detekt.ownSourceStubs"
        const val VISITED = "visited"
        const val ISSUES = "issues"
        val visitedKey = Key<Int>("multi session visited")
    }

    private class CountingProcessor : FileProcessListener {
        override val id: String = "CountingProcessor"
        private val issueCount = AtomicInteger()

        override fun onProcess(file: KtFile) {
            file.putUserData(visitedKey, 1)
        }

        override fun onProcessComplete(file: KtFile, issues: List<Issue>) {
            issueCount.addAndGet(issues.size)
        }

        override fun onFinish(files: List<KtFile>, result: Detektion): Detektion =
            result
                .plus(VISITED to files.sumOf { it.getUserData(visitedKey) ?: 0 })
                .plus(ISSUES to issueCount.get())
    }
}

internal class ProjectProbe(parties: Int) {
    val seen: MutableSet<Pair<String, Project>> = ConcurrentHashMap.newKeySet()
    val overlapped: MutableSet<Boolean> = ConcurrentHashMap.newKeySet()
    private val latch = CountDownLatch(parties)

    fun visit(file: KtFile) {
        seen.add(Thread.currentThread().name to file.project)
        latch.countDown()
        overlapped.add(latch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    }

    fun projects(): Set<Project> = seen.mapTo(mutableSetOf()) { it.second }

    fun threads(): Set<String> = seen.mapTo(mutableSetOf()) { it.first }

    private companion object {
        const val LATCH_TIMEOUT_SECONDS = 30L
    }
}

internal class ProjectProbeRule(config: Config, private val probe: ProjectProbe) :
    Rule(config, "Records the project of every visited file.") {

    override fun visitKtFile(file: KtFile) {
        probe.visit(file)
    }
}

internal class FailingRule(config: Config, private val active: AtomicInteger) : Rule(config, "Fails on one file.") {
    override fun visitKtFile(file: KtFile) {
        active.incrementAndGet()
        try {
            Thread.sleep(VISIT_MILLIS)
            check(file.name != "File00.kt") { "Deliberately triggered error." }
            report(Finding(Entity.from(file), "visited"))
        } finally {
            active.decrementAndGet()
        }
    }

    private companion object {
        const val VISIT_MILLIS = 20L
    }
}
