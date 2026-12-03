package dev.detekt.api

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import dev.detekt.test.utils.compileContentForTest
import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.junit.jupiter.api.Test

class DetektVisitorSpec {

    private val lineComment = "/".repeat(2) + " a line comment"
    private val documentation = "/" + "** Documented. *" + "/"
    private val file = compileContentForTest(
        """
            package visited

            import kotlin.collections.List

            $documentation
            class Sample(private val values: List<Int>) {
                $lineComment
                fun total(extra: Int = 0): Int {
                    val doubled = values.map { it * 2 }
                    return doubled.sum() + extra
                }

                companion object {
                    const val LIMIT = 10
                }
            }
        """.trimIndent(),
        "Visited.kt",
    )

    @Test
    fun `a visitor that handles every element sees them in the order of the platform traversal`() {
        val expected = mutableListOf<PsiElement>()
        file.accept(
            object : KtTreeVisitorVoid() {
                override fun visitElement(element: PsiElement) {
                    expected += element
                    super.visitElement(element)
                }
            }
        )
        val actual = mutableListOf<PsiElement>()
        file.accept(
            object : DetektVisitor() {
                override fun visitElement(element: PsiElement) {
                    actual += element
                    super.visitElement(element)
                }
            }
        )

        assertThat(actual).containsExactlyElementsOf(expected)
        assertThat(actual).anyMatch { it is PsiWhiteSpace }.anyMatch { it is PsiComment }
    }

    @Test
    fun `white space and comments reach the visitors that handle them`() {
        val expectedSpaces = mutableListOf<PsiElement>()
        val expectedComments = mutableListOf<PsiElement>()
        file.accept(
            object : KtTreeVisitorVoid() {
                override fun visitWhiteSpace(space: PsiWhiteSpace) {
                    expectedSpaces += space
                }

                override fun visitComment(comment: PsiComment) {
                    expectedComments += comment
                }
            }
        )
        val spaces = mutableListOf<PsiElement>()
        file.accept(
            object : DetektVisitor() {
                override fun visitWhiteSpace(space: PsiWhiteSpace) {
                    spaces += space
                }
            }
        )
        val comments = mutableListOf<PsiElement>()
        file.accept(
            object : DetektVisitor() {
                override fun visitComment(comment: PsiComment) {
                    comments += comment
                }
            }
        )

        assertThat(spaces).isNotEmpty().containsExactlyElementsOf(expectedSpaces)
        assertThat(comments).isNotEmpty().containsExactlyElementsOf(expectedComments)
    }

    @Test
    fun `a visitor without leaf handlers sees the same Kotlin elements`() {
        val expected = mutableListOf<KtElement>()
        file.accept(
            object : KtTreeVisitorVoid() {
                override fun visitKtElement(element: KtElement) {
                    expected += element
                    super.visitKtElement(element)
                }
            }
        )
        val actual = mutableListOf<KtElement>()
        file.accept(
            object : DetektVisitor() {
                override fun visitKtElement(element: KtElement) {
                    actual += element
                    super.visitKtElement(element)
                }
            }
        )

        assertThat(actual).isNotEmpty().containsExactlyElementsOf(expected)
    }
}
