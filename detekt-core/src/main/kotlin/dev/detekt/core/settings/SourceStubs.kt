package dev.detekt.core.settings

import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.stubs.PsiFileStub
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImplementationDetail
import org.jetbrains.kotlin.psi.stubs.impl.KotlinFileStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.deepCopy
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(KtImplementationDetail::class)
internal class SourceStubs(private val sessions: Int) {
    private val stubs = ConcurrentHashMap<String, Lazy<KotlinFileStubImpl?>>()
    private val turn = AtomicInteger()
    private val copies = AtomicInteger()

    @Volatile
    private var failed = false

    private val setStubTree: Method? = try {
        PsiFileImpl::class.java.getDeclaredMethod("setStubTree", PsiFileStub::class.java).apply { isAccessible = true }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun install(files: List<KtFile>) {
        val setter = setStubTree ?: return
        if (files.isEmpty() || System.getProperty(DISABLED_PROPERTY) == "true") return
        val start = (turn.getAndIncrement() % sessions) * files.size / sessions
        for (index in files.indices) {
            if (!install(files[(start + index) % files.size], setter)) return
        }
    }

    fun summary(): String =
        when {
            setStubTree == null -> "unavailable, PsiFileImpl.setStubTree was not found"
            System.getProperty(DISABLED_PROPERTY) == "true" -> "off by $DISABLED_PROPERTY"
            failed -> "stopped after a failed install, ${copies.get()} copies installed"
            else -> "${copies.get()} copies installed"
        }

    fun release() {
        stubs.clear()
    }

    private fun install(file: KtFile, setter: Method): Boolean {
        val shared = stubs.computeIfAbsent(file.virtualFilePath) { lazy { file.stub as? KotlinFileStubImpl } }.value
        if (shared == null || shared.psi === file) return true
        return try {
            setter.invoke(file, shared.deepCopy())
            copies.incrementAndGet()
            true
        } catch (_: ReflectiveOperationException) {
            failed = true
            false
        }
    }

    private companion object {
        const val DISABLED_PROPERTY = "detekt.ownSourceStubs"
    }
}
