package dev.detekt.core.settings

import com.intellij.psi.impl.source.PsiFileImpl
import org.jetbrains.kotlin.psi.KtFile
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

internal class TreeReferences {
    private val trees: Field? = try {
        PsiFileImpl::class.java.getDeclaredField("myTrees").apply { isAccessible = true }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private val strongReferences: Method? = try {
        trees?.type?.getDeclaredMethod("switchToStrongRefs")?.apply { isAccessible = true }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private val bound = AtomicInteger()

    @Volatile
    private var usable = System.getProperty(DISABLED_PROPERTY) != "true"

    fun bind(file: KtFile) {
        val field = trees
        val method = strongReferences
        if (field == null || method == null || !usable) return
        file.calcTreeElement()
        try {
            val current = field.get(file)
            val strong = current?.let { method.invoke(it) }
            if (strong != null && strong !== current) {
                field.set(file, strong)
                bound.incrementAndGet()
            }
        } catch (_: ReflectiveOperationException) {
            usable = false
        }
    }

    fun summary(): String =
        when {
            trees == null || strongReferences == null -> "unavailable, the IntelliJ members were not found"
            System.getProperty(DISABLED_PROPERTY) == "true" -> "off by $DISABLED_PROPERTY"
            !usable -> "stopped after a failure, ${bound.get()} files bound"
            else -> "${bound.get()} files bound"
        }

    private companion object {
        const val DISABLED_PROPERTY = "detekt.spineTreeReferences"
    }
}
