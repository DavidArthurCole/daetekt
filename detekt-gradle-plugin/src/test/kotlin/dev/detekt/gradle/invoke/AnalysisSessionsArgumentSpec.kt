package dev.detekt.gradle.invoke

import dev.detekt.gradle.plugin.parseAnalysisSessions
import dev.detekt.gradle.plugin.parseValidateClasspath
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test

class AnalysisSessionsArgumentSpec {
    @Test
    fun `passes the session count when it is above one`() {
        assertThat(AnalysisSessionsArgument(4).toArgument()).containsExactly("--analysis-sessions", "4")
    }

    @Test
    fun `passes nothing for a single session`() {
        assertThat(AnalysisSessionsArgument(1).toArgument()).isEmpty()
    }

    @Test
    fun `rejects fewer than one session`() {
        assertThatIllegalArgumentException()
            .isThrownBy { AnalysisSessionsArgument(0).toArgument() }
            .withMessage("analysisSessions must be at least 1 but was 0.")
    }

    @Test
    fun `passes the skip flag only when classpath validation is off`() {
        assertThat(ValidateClasspathArgument(true).toArgument()).isEmpty()
        assertThat(ValidateClasspathArgument(false).toArgument()).containsExactly("--skip-classpath-validation")
    }

    @Test
    fun `the classpath validation property accepts true and false only`() {
        assertThat(parseValidateClasspath(" false ")).isFalse()
        assertThat(parseValidateClasspath("TRUE")).isTrue()
        assertThatIllegalArgumentException().isThrownBy { parseValidateClasspath("off") }
    }

    @Test
    fun `the Gradle property accepts whole numbers from one up`() {
        assertThat(parseAnalysisSessions(" 4 ")).isEqualTo(4)
        assertThatIllegalArgumentException().isThrownBy { parseAnalysisSessions("0") }
        assertThatIllegalArgumentException().isThrownBy { parseAnalysisSessions("four") }
    }
}
