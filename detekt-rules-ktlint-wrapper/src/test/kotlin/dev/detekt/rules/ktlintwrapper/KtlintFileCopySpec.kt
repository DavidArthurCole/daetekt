package dev.detekt.rules.ktlintwrapper

import dev.detekt.api.Config
import dev.detekt.api.modifiedText
import dev.detekt.rules.ktlintwrapper.wrappers.NoLineBreakBeforeAssignment
import dev.detekt.rules.ktlintwrapper.wrappers.NoSemicolons
import dev.detekt.test.FakeLanguageVersionSettings
import dev.detekt.test.TestConfig
import dev.detekt.test.utils.compileContentForTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KtlintFileCopySpec {

    @Test
    fun `a file is parsed once and the copy is shared across ktlint rules`() {
        val ktFile = compileContentForTest("fun main() = Unit\n", "SharedCopy.kt")

        NoSemicolons(Config.empty).visitFile(ktFile, FakeLanguageVersionSettings())
        val firstCopy = ktFile.ktlintFileCopy

        NoLineBreakBeforeAssignment(Config.empty).visitFile(ktFile, FakeLanguageVersionSettings())
        val secondCopy = ktFile.ktlintFileCopy

        assertThat(firstCopy).isNotNull()
        assertThat(secondCopy).isSameAs(firstCopy)
    }

    @Test
    fun `rules that do not correct walk the analysed file and report the same findings`() {
        val content = "fun main()\n= Unit\n"
        val correcting = compileContentForTest(content, "Correcting.kt")
        val reporting = compileContentForTest(content, "Reporting.kt")
        val off = TestConfig("autoCorrect" to false)

        val expected = NoLineBreakBeforeAssignment(Config.empty)
            .visitFile(correcting, FakeLanguageVersionSettings())
            .map { it.message to it.entity.location.source }
        val actual = NoLineBreakBeforeAssignment(off)
            .visitFile(reporting, FakeLanguageVersionSettings())
            .map { it.message to it.entity.location.source }
        NoSemicolons(off).visitFile(reporting, FakeLanguageVersionSettings())

        assertThat(actual).isEqualTo(expected).hasSize(1)
        assertThat(reporting.ktlintFileCopy).isNull()
        assertThat(reporting.modifiedText).isNull()
        assertThat(reporting.text).isEqualTo(content)
    }

    @Test
    fun `a correcting rule gets a copy after a rule that did not correct`() {
        val content = "fun main()\n= Unit\n"
        val ktFile = compileContentForTest(content, "Mixed.kt")

        NoSemicolons(TestConfig("autoCorrect" to false)).visitFile(ktFile, FakeLanguageVersionSettings())
        val findings = NoLineBreakBeforeAssignment(Config.empty).visitFile(ktFile, FakeLanguageVersionSettings())

        assertThat(findings).hasSize(1)
        assertThat(ktFile.ktlintFileCopy).isNotNull().isNotSameAs(ktFile)
        assertThat(ktFile.text).isEqualTo(content)
    }

    @Test
    fun `the shared copy is rebuilt after modifiedText changes (#9379)`() {
        val ktFile = compileContentForTest("fun main()\n= Unit\n", "RebuiltCopy.kt")
        val ruleInstance1 = NoLineBreakBeforeAssignment(Config.empty)
        val ruleInstance2 = NoLineBreakBeforeAssignment(Config.empty)

        // First pass: the file has a violation and a single finding is expected.
        assertThat(ruleInstance1.visitFile(ktFile, FakeLanguageVersionSettings())).hasSize(1)
        val firstCopy = ktFile.ktlintFileCopy

        // A prior autocorrect cleaned the file; the next visit must rebuild the copy from it.
        ktFile.modifiedText = "fun main() = Unit\n"
        val secondPass = ruleInstance2.visitFile(ktFile, FakeLanguageVersionSettings())

        assertThat(secondPass).isEmpty()
        assertThat(ktFile.ktlintFileCopy).isNotSameAs(firstCopy)
        assertThat(ktFile.ktlintFileCopy?.text).isEqualTo("fun main() = Unit\n")
    }

    @Test
    fun `a violation reappears when modifiedText reverts to the violating text`() {
        val violating = "fun main()\n= Unit\n"
        val ktFile = compileContentForTest(violating, "Reappear.kt")
        val ruleInstance1 = NoLineBreakBeforeAssignment(Config.empty)
        val ruleInstance2 = NoLineBreakBeforeAssignment(Config.empty)
        val ruleInstance3 = NoLineBreakBeforeAssignment(Config.empty)

        assertThat(ruleInstance1.visitFile(ktFile, FakeLanguageVersionSettings())).hasSize(1)

        ktFile.modifiedText = "fun main() = Unit\n"
        assertThat(ruleInstance2.visitFile(ktFile, FakeLanguageVersionSettings())).isEmpty()

        ktFile.modifiedText = violating
        assertThat(ruleInstance3.visitFile(ktFile, FakeLanguageVersionSettings())).hasSize(1)
    }
}
