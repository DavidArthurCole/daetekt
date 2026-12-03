package dev.detekt.tooling.dsl

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import kotlin.io.path.Path

class ExecutionSpecBuilderSpec {
    @Test
    fun `uses one analysis session by default`() {
        assertThat(ExecutionSpecBuilder().build().analysisSessions).isEqualTo(1)
    }

    @Test
    fun `keeps the configured number of analysis sessions`() {
        val spec = ExecutionSpecBuilder().apply { analysisSessions = 4 }.build()

        assertThat(spec.analysisSessions).isEqualTo(4)
    }

    @Test
    fun `writes no profile by default and keeps a configured output`() {
        val output = Path("build/profile.md")

        assertThat(ExecutionSpecBuilder().build().profileOutput).isNull()
        assertThat(ExecutionSpecBuilder().apply { profileOutput = output }.build().profileOutput).isEqualTo(output)
    }

    @Test
    fun `validates the classpath by default and keeps the configured choice`() {
        assertThat(ExecutionSpecBuilder().build().validateClasspath).isTrue()
        assertThat(ExecutionSpecBuilder().apply { validateClasspath = false }.build().validateClasspath).isFalse()
    }

    @Test
    fun `rejects fewer than one analysis session`() {
        assertThatIllegalArgumentException()
            .isThrownBy { ExecutionSpecBuilder().apply { analysisSessions = 0 }.build() }
            .withMessage("analysisSessions must be at least 1 but was 0.")
    }
}
