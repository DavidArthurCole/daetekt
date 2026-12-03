package dev.detekt.core.settings

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileSystem
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal class SourceContents {
    private val contents = ConcurrentHashMap<File, Content>()
    private val directories = ConcurrentHashMap<File, ClassDirectoryVirtualFile>()
    private val classDirectories = ConcurrentHashMap<File, VirtualFile>()
    private val rootKinds = ConcurrentHashMap<File, Boolean>()

    fun of(file: File): Content =
        contents[file] ?: contents.computeIfAbsent(file) { Content(it.readBytes(), it.lastModified()) }

    fun preload(files: List<File>) {
        val loader = Thread({ files.parallelStream().forEach(::loadQuietly) }, "detekt-source-load")
        loader.isDaemon = true
        loader.start()
    }

    private fun loadQuietly(file: File) {
        try {
            contents.computeIfAbsent(file) { Content(it.readBytes(), it.lastModified()) }
        } catch (_: IOException) {
            return
        }
    }

    fun directory(path: File, fileSystem: VirtualFileSystem): ClassDirectoryVirtualFile {
        directories[path]?.let { return it }
        val parent = path.parentFile?.let { directory(it, fileSystem) }
        val created = ClassDirectoryVirtualFile(path, fileSystem, parent, true)
        return directories.putIfAbsent(path, created) ?: created
    }

    fun classDirectory(root: File, fileSystem: VirtualFileSystem): VirtualFile {
        classDirectories[root]?.let { return it }
        val created = ClassDirectoryVirtualFile(root, fileSystem, null, true)
        return classDirectories.putIfAbsent(root, created) ?: created
    }

    fun isDirectory(root: File): Boolean = rootKinds[root] ?: rootKinds.computeIfAbsent(root) { it.isDirectory }

    class Content(val bytes: ByteArray, val timeStamp: Long)
}

@Suppress("TooManyFunctions")
internal class SourceVirtualFile(
    internal val file: File,
    private val owner: VirtualFileSystem,
    private val contents: SourceContents,
) : VirtualFile() {

    private val systemIndependentPath: String = file.absolutePath.replace('\\', '/')

    private val fileName: String = file.name

    private val hash: Int = file.hashCode()

    private val parentDirectory: VirtualFile? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        file.absoluteFile.parentFile?.let { contents.directory(it, owner) }
    }

    override fun getName(): String = fileName

    override fun getFileSystem(): VirtualFileSystem = owner

    override fun getPath(): String = systemIndependentPath

    override fun isWritable(): Boolean = false

    override fun isDirectory(): Boolean = false

    override fun isValid(): Boolean = true

    override fun getParent(): VirtualFile? = parentDirectory

    override fun getChildren(): Array<VirtualFile> = EMPTY_ARRAY

    override fun getOutputStream(requestor: Any?, newModificationStamp: Long, newTimeStamp: Long): OutputStream =
        throw UnsupportedOperationException("Source files are read-only: $systemIndependentPath")

    override fun contentsToByteArray(): ByteArray = contents.of(file).bytes

    override fun getTimeStamp(): Long = runCatching { contents.of(file).timeStamp }.getOrDefault(0L)

    override fun getLength(): Long = runCatching { contents.of(file).bytes.size.toLong() }.getOrDefault(0L)

    override fun refresh(asynchronous: Boolean, recursive: Boolean, postRunnable: Runnable?) = Unit

    override fun getInputStream(): InputStream =
        VfsUtilCore.inputStreamSkippingBOM(ByteArrayInputStream(contents.of(file).bytes), this)

    override fun getModificationStamp(): Long = 0

    override fun isInLocalFileSystem(): Boolean = true

    override fun toNioPath(): Path = file.toPath()

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is SourceVirtualFile && file == other.file) ||
            (other is ClassDirectoryVirtualFile && file == other.file)

    override fun hashCode(): Int = hash
}
