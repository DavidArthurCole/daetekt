package dev.detekt.core.settings

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileSystem
import com.intellij.openapi.vfs.impl.ZipHandler
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import com.intellij.pom.PomModel
import com.intellij.pom.tree.TreeAspect
import dev.detekt.core.parser.createCompilerConfiguration
import dev.detekt.parser.DetektPomModel
import dev.detekt.tooling.api.spec.CompilerSpec
import dev.detekt.tooling.api.spec.LoggingSpec
import dev.detekt.tooling.api.spec.ProjectSpec
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.project.structure.builder.KtLibraryModuleBuilder
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.cli.common.config.kotlinSourceRoots
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironment
import org.jetbrains.kotlin.cli.jvm.config.jvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.modules.CoreJrtFileSystem
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.config.friendPaths
import org.jetbrains.kotlin.config.jdkHome
import org.jetbrains.kotlin.config.jvmTarget
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtFile
import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.atomic.AtomicBoolean

interface EnvironmentAware {
    val languageVersionSettings: LanguageVersionSettings
    val ktFiles: List<KtFile>
}

internal fun compilerConfiguration(
    projectSpec: ProjectSpec,
    compilerSpec: CompilerSpec,
    loggingSpec: LoggingSpec,
): CompilerConfiguration =
    createCompilerConfiguration(
        projectSpec.inputPaths.toList(),
        compilerSpec.classpath,
        compilerSpec.apiVersion,
        compilerSpec.languageVersion,
        compilerSpec.jvmTarget,
        compilerSpec.jdkHome,
        compilerSpec.freeCompilerArgs,
        if (loggingSpec.debug) loggingSpec.errorChannel.asPrintStream() else NullPrintStream,
    )

internal class EnvironmentFacade(
    private val configuration: CompilerConfiguration,
    contents: SourceContents = SourceContents(),
    stubs: SourceStubs? = null,
    onApplicationReady: () -> Unit = {},
) : AutoCloseable,
    EnvironmentAware {

    private lateinit var sourceModule: KaSourceModule

    private val disposable: Disposable = Disposer.newDisposable()

    private val released = AtomicBoolean()

    override val languageVersionSettings: LanguageVersionSettings
        get() = configuration.languageVersionSettings

    @OptIn(KaExperimentalApi::class)
    override val ktFiles: List<KtFile>
        get() = sourceModule.psiRoots.filterIsInstance<KtFile>()

    init {
        ActiveEnvironments.acquire()
        try {
            buildStandaloneAnalysisAPISession(disposable) {
                onApplicationReady()
                // Required for autocorrect support
                registerProjectService(TreeAspect::class.java)
                registerProjectService(PomModel::class.java, DetektPomModel(project))

                buildKtModuleProvider {
                    val targetPlatform =
                        JvmPlatforms.jvmPlatformByTargetVersion(configuration.jvmTarget ?: JvmTarget.DEFAULT)
                    platform = targetPlatform
                    val localFileSystem: VirtualFileSystem = coreApplicationEnvironment.localFileSystem

                    val jdk = configuration.jdkHome?.let { jdkHome ->
                        buildKtSdkModule {
                            addBinaryRootsFromJdkHome(jdkHome.toPath(), isJre = false)
                            platform = targetPlatform
                            libraryName = "jdk"
                        }
                    }

                    val friends = configuration.friendPaths.takeIf { it.isNotEmpty() }
                        ?.let { paths ->
                            buildKtLibraryModule {
                                platform = targetPlatform
                                addRoots(paths.map(::File), localFileSystem, contents)
                                libraryName = "friendDependencies"
                            }
                        }

                    val dependencies = buildKtLibraryModule {
                        platform = targetPlatform
                        addRoots(configuration.jvmClasspathRoots, localFileSystem, contents)
                        libraryName = "regularDependencies"
                    }

                    val sourceFiles: List<VirtualFile> = configuration.kotlinSourceRoots.map { root ->
                        SourceVirtualFile(File(root.path), localFileSystem, contents)
                    }

                    sourceModule = buildKtSourceModule {
                        addSourceVirtualFiles(sourceFiles)
                        platform = targetPlatform
                        moduleName = "source"

                        jdk?.let { addRegularDependency(it) }
                        friends?.let {
                            // Friend dependencies must also be declared as regular dependencies - https://github.com/JetBrains/kotlin/commit/69cfa0498a76f0c3eec39eb06b5de70a0d06e41a
                            addFriendDependency(it)
                            addRegularDependency(it)
                        }
                        addRegularDependency(dependencies)

                        languageVersionSettings = configuration.languageVersionSettings
                    }
                    stubs?.install(ktFiles)

                    addModule(sourceModule)
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") error: Throwable) {
            dispose()
            throw error
        }
    }

    fun dispose() {
        Disposer.dispose(disposable)
        if (released.compareAndSet(false, true)) ActiveEnvironments.release()
    }

    override fun close() {
        dispose()
    }
}

private object ActiveEnvironments {
    private var active = 0

    @Synchronized
    fun acquire() {
        active++
    }

    @Synchronized
    fun release() {
        active--
        if (active == 0) clearJarCaches()
    }
}

private fun KtLibraryModuleBuilder.addRoots(
    roots: List<File>,
    fileSystem: VirtualFileSystem,
    contents: SourceContents,
) {
    val (directories, archives) = roots.partition(contents::isDirectory)
    addBinaryRoots(archives.map { it.toPath() })
    addBinaryVirtualFiles(directories.map { contents.classDirectory(it, fileSystem) })
}

@OptIn(CoreEnvironmentDeprecation::class)
private fun clearJarCaches() {
    ZipHandler.clearFileAccessorCache()
    val applicationEnvironment = KotlinCoreApplicationEnvironment.instance ?: return
    (applicationEnvironment.jarFileSystem as? CoreJarFileSystem)?.clearHandlersCache()
    (applicationEnvironment.jrtFileSystem as? CoreJrtFileSystem)?.clearRoots()
}

private object NullPrintStream : PrintStream(
    object : OutputStream() {
        override fun write(b: Int) {
            // no-op
        }
    }
)

private fun Appendable.asPrintStream(): PrintStream {
    val appendable = this
    return if (appendable is PrintStream) {
        appendable
    } else {
        PrintStream(
            object : OutputStream() {
                override fun write(b: Int) {
                    appendable.append(b.toChar())
                }
            }
        )
    }
}
