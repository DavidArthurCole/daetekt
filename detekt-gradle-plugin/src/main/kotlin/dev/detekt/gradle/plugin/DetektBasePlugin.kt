package dev.detekt.gradle.plugin

import dev.detekt.detekt_gradle_plugin.BuildConfig
import dev.detekt.gradle.extensions.DetektExtension
import dev.detekt.gradle.extensions.FailOnSeverity
import dev.detekt.gradle.internal.setCreateBaselineTaskDefaults
import dev.detekt.gradle.internal.setDetektTaskDefaults
import dev.detekt.gradle.plugin.internal.DetektAndroidSourceSets
import dev.detekt.gradle.plugin.internal.registerSourceSetDetektTasks
import dev.detekt.gradle.plugin.internal.setVisibleCompat
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.plugins.ReportingBasePlugin
import org.gradle.api.reporting.ReportingExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetContainer

class DetektBasePlugin : Plugin<Project> {
    private var sourceSetListenerConfigured = false

    override fun apply(project: Project) {
        project.pluginManager.apply(ReportingBasePlugin::class.java)

        val extension = project.extensions.create(DETEKT_EXTENSION, DetektExtension::class.java)

        with(extension) {
            toolVersion.convention(BuildConfig.DETEKT_VERSION)
            ignoreFailures.convention(DEFAULT_IGNORE_FAILURES)
            failOnSeverity.convention(DEFAULT_FAIL_ON_SEVERITY)
            source.setFrom(
                DEFAULT_SRC_DIR_JAVA,
                DEFAULT_TEST_SRC_DIR_JAVA,
                DEFAULT_SRC_DIR_KOTLIN,
                DEFAULT_TEST_SRC_DIR_KOTLIN,
            )
            baseline.convention(project.layout.projectDirectory.file("detekt-baseline.xml"))
            debug.convention(DEFAULT_DEBUG_VALUE)
            parallel.convention(DEFAULT_PARALLEL_VALUE)
            analysisSessions.convention(
                project.providers.gradleProperty(ANALYSIS_SESSIONS_PROPERTY)
                    .map(::parseAnalysisSessions)
                    .orElse(DEFAULT_ANALYSIS_SESSIONS_VALUE)
            )
            validateClasspath.convention(
                project.providers.gradleProperty(VALIDATE_CLASSPATH_PROPERTY)
                    .map(::parseValidateClasspath)
                    .orElse(DEFAULT_VALIDATE_CLASSPATH_VALUE)
            )
            allRules.convention(DEFAULT_ALL_RULES_VALUE)
            buildUponDefaultConfig.convention(DEFAULT_BUILD_UPON_DEFAULT_CONFIG_VALUE)
            disableDefaultRuleSets.convention(DEFAULT_DISABLE_RULESETS_VALUE)
            autoCorrect.convention(DEFAULT_AUTO_CORRECT_VALUE)
            reportsDir.convention(
                project.extensions.getByType(ReportingExtension::class.java).baseDirectory.dir("detekt")
            )
            basePath.convention(project.isolated.rootProject.projectDirectory)
        }

        val defaultConfigFile =
            project.file("${project.isolated.rootProject.projectDirectory.dir(CONFIG_DIR_NAME)}/$CONFIG_FILE")
        if (defaultConfigFile.exists()) {
            extension.config.setFrom(project.files(defaultConfigFile))
        }

        project.registerPluginsConfiguration(extension)
        project.setTaskDefaults(extension)
        project.registerSourceSetTasks(extension)
        project.warnOnSpringDependencyManagementPlugin()
    }

    private fun Project.registerPluginsConfiguration(extension: DetektExtension) {
        project.configurations.register(CONFIGURATION_DETEKT_PLUGINS) { configuration ->
            configuration.setVisibleCompat(false)
            configuration.isTransitive = true
            configuration.description = "The $CONFIGURATION_DETEKT_PLUGINS libraries to be used for this project."
            configuration.isCanBeResolved = true
            configuration.isCanBeConsumed = false

            configuration.fromDependencyCollector(extension.dependencies.plugin)

            configuration.attributes {
                it.attribute(Category.CATEGORY_ATTRIBUTE, project.objects.named(Category::class.java, Category.LIBRARY))
                it.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                it.attribute(
                    Bundling.BUNDLING_ATTRIBUTE,
                    project.objects.named(Bundling::class.java, Bundling.EXTERNAL)
                )
                it.attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    project.objects.named(LibraryElements::class.java, LibraryElements.JAR)
                )
                it.attribute(
                    TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                    project.objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM)
                )
            }
        }
    }

    private fun Project.warnOnSpringDependencyManagementPlugin() {
        pluginManager.withPlugin(SPRING_DEPENDENCY_MANAGEMENT_PLUGIN_ID) {
            logger.warn(SPRING_DEPENDENCY_MANAGEMENT_WARNING)
        }
    }

    private fun Project.setTaskDefaults(extension: DetektExtension) {
        setDetektTaskDefaults(extension)
        setCreateBaselineTaskDefaults(extension)
    }

    private fun Project.registerSourceSetTasks(extension: DetektExtension) {
        project.plugins.withType(KotlinBasePlugin::class.java) {
            if (sourceSetListenerConfigured) return@withType

            val container = project.extensions.findByType(KotlinSourceSetContainer::class.java) ?: return@withType
            val legacyKotlinAndroid = container is KotlinAndroidExtension &&
                project.plugins.any { plugin -> plugin.javaClass.name.contains(LEGACY_KOTLIN_ANDROID_PLUGIN) }
            if (legacyKotlinAndroid) {
                project.plugins.withId("com.android.base") {
                    DetektAndroidSourceSets.registerTasks(project, extension)
                }
            } else {
                container.sourceSets.configureEach { sourceSet ->
                    registerSourceSetDetektTasks(extension, sourceSet.name, sourceSet.kotlin)
                }
            }

            sourceSetListenerConfigured = true
        }
    }

    internal companion object {
        internal const val DETEKT_EXTENSION = "detekt"
        internal const val CONFIG_DIR_NAME = "config/detekt"
        internal const val CONFIG_FILE = "detekt.yml"
        internal const val ANALYSIS_SESSIONS_PROPERTY = "detekt.analysisSessions"
        internal const val VALIDATE_CLASSPATH_PROPERTY = "detekt.validateClasspath"
        private const val LEGACY_KOTLIN_ANDROID_PLUGIN = "KotlinAndroidPluginWrapper"

        private const val DEFAULT_SRC_DIR_JAVA = "src/main/java"
        private const val DEFAULT_TEST_SRC_DIR_JAVA = "src/test/java"
        private const val DEFAULT_SRC_DIR_KOTLIN = "src/main/kotlin"
        private const val DEFAULT_TEST_SRC_DIR_KOTLIN = "src/test/kotlin"
        private const val DEFAULT_DEBUG_VALUE = false
        private const val DEFAULT_IGNORE_FAILURES = false
        private val DEFAULT_FAIL_ON_SEVERITY = FailOnSeverity.Error
        private const val DEFAULT_PARALLEL_VALUE = false
        private const val DEFAULT_ANALYSIS_SESSIONS_VALUE = 1
        private const val DEFAULT_VALIDATE_CLASSPATH_VALUE = true
        private const val DEFAULT_AUTO_CORRECT_VALUE = false
        private const val DEFAULT_DISABLE_RULESETS_VALUE = false
        private const val DEFAULT_ALL_RULES_VALUE = false
        private const val DEFAULT_BUILD_UPON_DEFAULT_CONFIG_VALUE = false
        private const val SPRING_DEPENDENCY_MANAGEMENT_PLUGIN_ID = "io.spring.dependency-management"
        private const val SPRING_DEPENDENCY_MANAGEMENT_WARNING =
            "The '$SPRING_DEPENDENCY_MANAGEMENT_PLUGIN_ID' Gradle plugin is applied in this project " +
                "alongside detekt. It applies global dependency management to all configurations, " +
                "which can override the Kotlin version required by detekt and cause detekt to fail. " +
                "Consider removing '$SPRING_DEPENDENCY_MANAGEMENT_PLUGIN_ID' and using Gradle's " +
                "built-in platform support instead. " +
                "See https://github.com/spring-gradle-plugins/dependency-management-plugin/issues/369 " +
                "and https://detekt.dev/docs/gettingstarted/gradle#dependencies for more information."
    }
}

internal const val CONFIGURATION_DETEKT_PLUGINS = "detektPlugins"

internal fun parseValidateClasspath(value: String): Boolean =
    requireNotNull(value.trim().lowercase().toBooleanStrictOrNull()) {
        "${DetektBasePlugin.VALIDATE_CLASSPATH_PROPERTY} must be 'true' or 'false' but was '$value'."
    }

internal fun parseAnalysisSessions(value: String): Int {
    val count = value.trim().toIntOrNull()
    require(count != null && count >= 1) {
        "${DetektBasePlugin.ANALYSIS_SESSIONS_PROPERTY} must be a whole number of at least 1 but was '$value'."
    }
    return count
}
