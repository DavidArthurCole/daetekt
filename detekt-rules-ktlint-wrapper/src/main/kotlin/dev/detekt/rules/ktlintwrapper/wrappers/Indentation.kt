package dev.detekt.rules.ktlintwrapper.wrappers

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import dev.detekt.api.ActiveByDefault
import dev.detekt.api.AutoCorrectable
import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.config
import dev.detekt.rules.ktlintwrapper.KtlintRule
import io.github.ktlint.core.rule.engine.core.api.editorconfig.EditorConfigProperty
import io.github.ktlint.core.rule.engine.core.api.editorconfig.INDENT_SIZE_PROPERTY
import io.github.ktlint.core.ruleset.standard.rules.IndentationRule
import io.github.ktlint.core.ruleset.standard.rules.IndentationRule.Companion.INDENT_EXPLICIT_CONSTRUCTOR_PROPERTY
import io.github.ktlint.core.ruleset.standard.rules.IndentationRule.Companion.INDENT_WHEN_ARROW_ON_NEW_LINE
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * See [ktlint docs](https://ktlint.github.io/ktlint/<ktlintVersion/>/rules/standard/#indentation) for documentation.
 */
@ActiveByDefault(since = "1.19.0")
internal class Indentation(config: Config) :
    KtlintRule(config, "Reports mis-indented code"),
    AutoCorrectable {

    override val wrapping = IndentationRule()

    @Configuration("indentation size")
    private val indentSize by config(4)

    @Configuration("indent when arrow on new line")
    private val indentWhenArrowOnNewLine by config(false)

    @Configuration("indent an explicit constructor of a class")
    private val indentExplicitConstructorProperty by config(true)

    override fun overrideEditorConfigProperties(): Map<EditorConfigProperty<*>, String> =
        mapOf(
            INDENT_SIZE_PROPERTY to indentSize.toString(),
            INDENT_WHEN_ARROW_ON_NEW_LINE to indentWhenArrowOnNewLine.toString(),
            INDENT_EXPLICIT_CONSTRUCTOR_PROPERTY to indentExplicitConstructorProperty.toString(),
        )

    override fun ignores(element: PsiElement, message: String): Boolean {
        val whiteSpace = (element as? PsiWhiteSpace ?: element.prevSibling as? PsiWhiteSpace)
            ?.takeIf { it.nextSibling is PsiComment && message.startsWith(UNEXPECTED_INDENTATION) }
        val function = (whiteSpace?.prevSibling as? KtNamedFunction)?.takeIf { it.equalsToken != null }
        val functionIndent = (function?.prevSibling as? PsiWhiteSpace)?.indent().orEmpty()
        return function != null && whiteSpace?.indent() == functionIndent
    }

    private fun PsiWhiteSpace.indent(): String = text.substringAfterLast('\n')

    private companion object {
        const val UNEXPECTED_INDENTATION = "Unexpected indentation"
    }
}
