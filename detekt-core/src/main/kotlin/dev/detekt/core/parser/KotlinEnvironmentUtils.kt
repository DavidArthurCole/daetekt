package dev.detekt.core.parser

import org.jetbrains.kotlin.cli.common.arguments.ArgumentParseDiagnostic
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.arguments.parseCommandLineArguments
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoots
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.common.setupLanguageVersionSettings
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJavaSourceRoots
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.cli.jvm.configureAdvancedJvmOptions
import org.jetbrains.kotlin.cli.jvm.setupJvmSpecificArguments
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.MessageCollectorAccess
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Creates a compiler configuration for the kotlin compiler with all known sources and classpath jars.
 * Be aware that if any path of [pathsToAnalyze] is a directory it is scanned for java and kotlin files.
 */
@Suppress("LongParameterList")
internal fun createCompilerConfiguration(
    pathsToAnalyze: List<Path>,
    classpath: List<Path>,
    apiVersion: String?,
    languageVersion: String?,
    jvmTarget: String,
    jdkHome: Path?,
    freeCompilerArgs: List<String>,
    printStream: PrintStream,
): CompilerConfiguration {
    val javaFiles = mutableListOf<File>()
    val kotlinFiles = mutableListOf<String>()
    pathsToAnalyze.forEach { path -> collectSources(path, javaFiles, kotlinFiles) }

    val classpathFiles = classpath.map(Path::toFile)

    val jvmCompilerArguments = K2JVMCompilerArguments()

    val args = buildList {
        if (apiVersion != null) {
            add("-api-version")
            add(apiVersion)
        }
        if (languageVersion != null) {
            add("-language-version")
            add(languageVersion)
        }
        add("-jvm-target")
        add(jvmTarget)
        addAll(freeCompilerArgs)
    }

    parseCommandLineArguments(args, jvmCompilerArguments)

    jvmCompilerArguments.diagnostics.firstOrNull { it.isFatal }?.let { error(it.message()) }

    return CompilerConfiguration.create().apply {
        addJavaSourceRoots(javaFiles)
        addKotlinSourceRoots(kotlinFiles)
        addJvmClasspathRoots(classpathFiles)
        @OptIn(MessageCollectorAccess::class)
        put(
            CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY,
            PrintingMessageCollector(printStream, MessageRenderer.PLAIN_FULL_PATHS, false)
        )
        setupLanguageVersionSettings(jvmCompilerArguments)
        setupJvmSpecificArguments(jvmCompilerArguments)
        configureAdvancedJvmOptions(jvmCompilerArguments)

        if (jdkHome != null) {
            put(JVMConfigurationKeys.JDK_HOME, jdkHome.toFile())
        } else {
            put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        }

        configureJdkClasspathRoots()
    }
}

private fun ArgumentParseDiagnostic.message(): String =
    when (this) {
        is ArgumentParseDiagnostic.ArgfileError -> message

        is ArgumentParseDiagnostic.ArgumentWithoutValue -> "No value passed for argument $argument"

        is ArgumentParseDiagnostic.BooleanArgumentWithIncorrectValue ->
            "No value expected for boolean argument ${argument.substringBefore(':')}. Please remove the value: $argument"

        is ArgumentParseDiagnostic.BooleanLanguageFeatureArgumentWithValue ->
            "No value expected for language feature argument $argument"

        is ArgumentParseDiagnostic.StringLanguageFeatureArgumentWithIncorrectValue ->
            "Incorrect value '$value' for $argument. Allowed values: ${allowedValues.joinToString()}"

        is ArgumentParseDiagnostic.InvalidArgument -> "Invalid argument: $argument"

        else -> "Invalid compiler arguments: ${this::class.simpleName}"
    }

private fun collectSources(root: Path, javaFiles: MutableList<File>, kotlinFiles: MutableList<String>) {
    val visitor = object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
            if (attributes.isRegularFile) {
                val name = file.fileName?.toString().orEmpty()
                when (name.substringAfterLast('.', "").lowercase()) {
                    "java" -> javaFiles += file.toFile()
                    "kt", "kts" -> kotlinFiles += file.toFile().absolutePath
                }
            }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, error: IOException): FileVisitResult = FileVisitResult.CONTINUE

        override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult =
            FileVisitResult.CONTINUE
    }
    Files.walkFileTree(root, setOf(FileVisitOption.FOLLOW_LINKS), Int.MAX_VALUE, visitor)
}
