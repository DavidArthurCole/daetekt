package dev.detekt.core.settings

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileSystem
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

@Suppress("TooManyFunctions")
internal class ClassDirectoryVirtualFile(
    internal val file: File,
    private val owner: VirtualFileSystem,
    private val parentFile: ClassDirectoryVirtualFile?,
    private val directory: Boolean,
) : VirtualFile() {

    private val systemIndependentPath: String = file.absolutePath.replace('\\', '/')

    private val childFiles: Array<VirtualFile> by lazy { if (directory) listChildren() else EMPTY_ARRAY }

    private val childrenByName: Map<String, VirtualFile> by lazy { childFiles.associateBy { it.name } }

    private val bytes: ByteArray by lazy { file.readBytes() }

    private val fileName: String = file.name

    private val hash: Int = file.hashCode()

    override fun getName(): String = fileName

    override fun getFileSystem(): VirtualFileSystem = owner

    override fun getPath(): String = systemIndependentPath

    override fun isWritable(): Boolean = false

    override fun isDirectory(): Boolean = directory

    override fun isValid(): Boolean = true

    override fun getParent(): VirtualFile? = parentFile

    override fun getChildren(): Array<VirtualFile> = childFiles

    override fun findChild(name: String): VirtualFile? = childrenByName[name]

    override fun getOutputStream(requestor: Any?, newModificationStamp: Long, newTimeStamp: Long): OutputStream =
        throw UnsupportedOperationException("Class directories are read-only: $systemIndependentPath")

    override fun contentsToByteArray(): ByteArray = bytes

    override fun getTimeStamp(): Long = file.lastModified()

    override fun getLength(): Long = if (directory) 0L else bytes.size.toLong()

    override fun refresh(asynchronous: Boolean, recursive: Boolean, postRunnable: Runnable?) = Unit

    override fun getInputStream(): InputStream = VfsUtilCore.inputStreamSkippingBOM(ByteArrayInputStream(bytes), this)

    override fun getModificationStamp(): Long = 0

    override fun isInLocalFileSystem(): Boolean = true

    override fun toNioPath(): Path = file.toPath()

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is ClassDirectoryVirtualFile && file == other.file) ||
            (other is SourceVirtualFile && file == other.file)

    override fun hashCode(): Int = hash

    private fun listChildren(): Array<VirtualFile> {
        val self = this
        val children = ArrayList<ClassDirectoryVirtualFile>()
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                val child = path.toFile()
                val isDirectory = if (attributes.isSymbolicLink) child.isDirectory else attributes.isDirectory
                children += ClassDirectoryVirtualFile(child, owner, self, isDirectory)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, error: IOException): FileVisitResult = FileVisitResult.CONTINUE
        }
        try {
            Files.walkFileTree(file.toPath(), emptySet(), 1, visitor)
        } catch (_: IOException) {
            return EMPTY_ARRAY
        }
        return children.sortedBy { it.name }.toTypedArray<VirtualFile>()
    }
}
