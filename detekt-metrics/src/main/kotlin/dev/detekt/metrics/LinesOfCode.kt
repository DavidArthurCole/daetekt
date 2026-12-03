package dev.detekt.metrics

import com.intellij.lang.ASTNode
import com.intellij.openapi.editor.Document
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.impl.source.tree.LeafElement
import com.intellij.psi.impl.source.tree.PsiCommentImpl
import com.intellij.psi.impl.source.tree.PsiWhiteSpaceImpl
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.kdoc.psi.api.KDocElement
import org.jetbrains.kotlin.kdoc.psi.impl.KDocElementImpl
import org.jetbrains.kotlin.kdoc.psi.impl.KDocImpl
import org.jetbrains.kotlin.kdoc.psi.impl.KDocLink
import org.jetbrains.kotlin.kdoc.psi.impl.KDocName
import org.jetbrains.kotlin.kdoc.psi.impl.KDocSection
import org.jetbrains.kotlin.kdoc.psi.impl.KDocTag
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile

fun ASTNode.tokenSequence(skipTreesOf: Set<Class<out PsiElement>>): Sequence<ASTNode> =
    sequence {
        val queue = ArrayDeque<ASTNode>()
        queue.add(this@tokenSequence)
        do {
            val curr = queue.removeFirst()
            if (curr.psi::class.java !in skipTreesOf) {
                // Yields only tokens which can be identified in the source code.
                // Composite elements, e.g. classes or files, are abstractions over many leaf nodes.
                if (curr is LeafElement) {
                    yield(curr)
                }
                queue.addAll(curr.getChildren(null))
            }
        } while (queue.isNotEmpty())
    }

fun KtElement.linesOfCode(inFile: KtFile = this.containingKtFile): Int {
    val document = inFile.viewProvider.document?.takeIf { it.textLength > 0 }
    val lines = HashSet<Int>()
    collectLines(node, document, lines)
    return lines.size
}

private fun collectLines(node: ASTNode, document: Document?, lines: MutableSet<Int>) {
    if (node.psi::class.java in comments) return
    if (node is LeafElement) lines += document?.getLineNumber(node.startOffset)?.plus(1) ?: -1
    var child = node.firstChildNode
    while (child != null) {
        collectLines(child, document, lines)
        child = child.treeNext
    }
}

fun ASTNode.line(inFile: KtFile): Int {
    val document = inFile.viewProvider.document?.takeIf { it.textLength > 0 }
    return if (document == null) -1 else document.getLineNumber(startOffset) + 1
}

private val comments: Set<Class<out PsiElement>> = setOf(
    PsiWhiteSpace::class.java,
    PsiWhiteSpaceImpl::class.java,
    PsiComment::class.java,
    PsiCommentImpl::class.java,
    KDoc::class.java,
    KDocImpl::class.java,
    KDocElementImpl::class.java,
    KDocElement::class.java,
    KDocLink::class.java,
    KDocSection::class.java,
    KDocTag::class.java,
    KDocName::class.java
)
