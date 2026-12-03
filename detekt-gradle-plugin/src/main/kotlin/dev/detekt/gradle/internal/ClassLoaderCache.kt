package dev.detekt.gradle.internal

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap

internal fun interface ClassLoaderCache {

    fun getOrCreate(classpath: Set<File>): URLClassLoader
}

internal class DefaultClassLoaderCache : ClassLoaderCache {

    private val loadersByClasspath = ConcurrentHashMap<Set<File>, CachedLoader>()

    override fun getOrCreate(classpath: Set<File>): URLClassLoader {
        val files = HashSet(classpath)
        val fingerprint = files.associateWith(::stateOf)
        val entry = loadersByClasspath.compute(files) { _, cached ->
            if (cached != null && cached.fingerprint == fingerprint) {
                cached
            } else {
                cached?.loader?.close()
                CachedLoader(
                    fingerprint,
                    URLClassLoader(
                        classpath.map { it.toURI().toURL() }.toTypedArray(),
                        null // isolate detekt environment
                    )
                )
            }
        }
        return checkNotNull(entry).loader
    }

    private fun stateOf(file: File): FileState {
        if (!file.isDirectory) return FileState(file.lastModified(), file.length())
        var newest = 0L
        var length = 0L
        file.walkTopDown().forEach { entry ->
            newest = maxOf(newest, entry.lastModified())
            if (entry.isFile) length += entry.length()
        }
        return FileState(newest, length)
    }

    private data class FileState(val lastModified: Long, val length: Long)

    private class CachedLoader(val fingerprint: Map<File, FileState>, val loader: URLClassLoader)
}

internal object GlobalClassLoaderCache : ClassLoaderCache by DefaultClassLoaderCache()
