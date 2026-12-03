package dev.detekt.core

import dev.detekt.core.util.Profiler
import dev.detekt.test.utils.compileContentForTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.Path

class SessionPartitionSpec {

    private val files = listOf(
        Path("src/E.kt") to 10,
        Path("src/A.kt") to 400,
        Path("src/C.kt") to 10,
        Path("src/B.kt") to 10,
        Path("src/D.kt") to 370,
    )

    @Test
    fun `slices are disjoint and cover every file`() {
        val slices = partitionFiles(files, 3)

        assertThat(slices.flatten()).containsExactlyInAnyOrderElementsOf(files.map { it.first })
        assertThat(slices.sumOf { it.size }).isEqualTo(files.size)
    }

    @Test
    fun `slices are contiguous in path order and balanced by size`() {
        val slices = partitionFiles(files, 2)

        assertThat(slices).containsExactly(
            setOf(Path("src/A.kt")),
            setOf(Path("src/B.kt"), Path("src/C.kt"), Path("src/D.kt"), Path("src/E.kt")),
        )
    }

    @Test
    fun `the same input gives the same slices in any order`() {
        assertThat(partitionFiles(files.reversed(), 3)).isEqualTo(partitionFiles(files, 3))
    }

    @Test
    fun `every requested slice gets a file when there are enough files`() {
        val skewed = listOf(Path("A.kt") to 1, Path("B.kt") to 1, Path("C.kt") to 1000)

        val slices = partitionFiles(skewed, 3)

        assertThat(slices).hasSize(3).allSatisfy { assertThat(it).hasSize(1) }
    }

    @Test
    fun `no slice is empty when there are fewer files than slices`() {
        val slices = partitionFiles(files.take(2), 5)

        assertThat(slices).hasSize(2).allSatisfy { assertThat(it).isNotEmpty() }
    }

    @Test
    fun `empty files are still assigned`() {
        val empty = listOf<Pair<Path, Int>>(Path("A.kt") to 0, Path("B.kt") to 0)

        assertThat(partitionFiles(empty, 2).flatten()).containsExactlyInAnyOrder(Path("A.kt"), Path("B.kt"))
    }

    @Test
    fun `a session with nothing left takes files from another session`() {
        val paths = listOf("A.kt", "B.kt", "C.kt", "D.kt").map { Path("src/$it") }
        val sessionFiles = paths.associateWith { compileContentForTest("val a = 1", it.fileName.toString()) }
        val plan = SessionPlan(listOf(sessionFiles, sessionFiles), listOf(paths, emptyList()))
        val firstCaller = AtomicReference<Thread>()
        val otherSessionWorked = CountDownLatch(1)

        val results = runOnSessions(plan, "test", Profiler.disabled) { file ->
            if (firstCaller.compareAndSet(null, Thread.currentThread())) {
                otherSessionWorked.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } else if (firstCaller.get() !== Thread.currentThread()) {
                otherSessionWorked.countDown()
            }
            file.name
        }

        assertThat(results.byPath.keys).containsExactlyInAnyOrderElementsOf(paths)
        assertThat(results.owners.values).contains(0, 1)
        assertThat(plan.withOwners(results.owners).slices).allSatisfy { assertThat(it).isNotEmpty() }
    }

    @Test
    fun `a plan with owners moves each file to the session that ran it`() {
        val first = Path("src/A.kt")
        val second = Path("src/B.kt")
        val third = Path("src/C.kt")
        val plan = SessionPlan(listOf(emptyMap(), emptyMap()), listOf(listOf(first, second), listOf(third)))

        val moved = plan.withOwners(mapOf(second to 1))

        assertThat(moved.slices).containsExactly(listOf(first), listOf(second, third))
    }

    @Test
    fun `a count below one is rejected`() {
        assertThatIllegalArgumentException().isThrownBy { partitionFiles(files, 0) }
    }

    private companion object {
        const val LATCH_TIMEOUT_SECONDS = 30L
    }
}
