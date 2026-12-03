package dev.detekt.core.tooling

import dev.detekt.api.Config
import dev.detekt.core.ProcessingSettings
import dev.detekt.core.baseline.DETEKT_BASELINE_CREATION_KEY
import dev.detekt.core.baseline.DETEKT_BASELINE_PATH_KEY
import dev.detekt.core.config.AllRulesConfig
import dev.detekt.core.config.CompositeConfig
import dev.detekt.core.config.DisabledAutoCorrectConfig
import dev.detekt.core.config.YamlConfig
import dev.detekt.core.config.YamlConfig.Companion.load
import dev.detekt.core.config.validation.DeprecatedRule
import dev.detekt.core.config.validation.loadDeprecations
import dev.detekt.core.util.PerformanceMonitor
import dev.detekt.core.util.PerformanceMonitor.Phase
import dev.detekt.core.util.Profiler
import dev.detekt.tooling.api.spec.ProcessingSpec
import dev.detekt.utils.openSafeStream
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.isReadable
import kotlin.io.path.isRegularFile
import kotlin.io.path.reader
import kotlin.io.path.writeText

internal fun <R> ProcessingSpec.withSettings(execute: ProcessingSettings.() -> R): R {
    val profileOutput = executionSpec.profileOutput
    val profiler = if (profileOutput == null) Profiler.disabled else Profiler(true)
    val monitor = PerformanceMonitor(profiler)
    try {
        profiler.describe(this)
        val configuration = monitor.measure(Phase.LoadConfig) {
            workaroundConfiguration(loadConfiguration())
        }
        val settings = monitor.measure(Phase.CreateSettings) {
            ProcessingSettings(this, configuration, monitor).apply {
                baselineSpec.path?.let { register(DETEKT_BASELINE_PATH_KEY, it) }
                register(DETEKT_BASELINE_CREATION_KEY, baselineSpec.shouldCreateDuringAnalysis)
            }
        }
        val result = settings.use { execute(it) }
        if (loggingSpec.debug) {
            for ((phase, duration) in monitor.allFinished()) {
                settings.debug { "Phase $phase took $duration" }
            }
        }
        return result
    } finally {
        if (profileOutput != null) writeProfile(profiler, monitor, profileOutput)
    }
}

private fun ProcessingSpec.writeProfile(profiler: Profiler, monitor: PerformanceMonitor, output: Path) {
    try {
        output.createParentDirectories().writeText(profiler.render(monitor.allFinished(), output))
        loggingSpec.outputChannel.appendLine("Profile written to ${output.toUri()}")
    } catch (error: IOException) {
        loggingSpec.errorChannel.appendLine("The profile could not be written to $output: $error")
    }
}

internal fun ProcessingSpec.loadConfiguration(): Config =
    with(configSpec) {
        return when {
            configPaths.isNotEmpty() -> configPaths.map { path ->
                require(path.exists()) { "Configuration does not exist: $path" }
                require(path.isRegularFile()) { "Configuration must be a file: $path" }
                require(path.isReadable()) { "Configuration must be readable: $path" }

                load(path.reader())
            }

            resources.isNotEmpty() -> resources.map { it.openSafeStream().reader().use(YamlConfig::load) }

            else -> listOf(Config.empty)
        }
            .reduce { composite, config -> CompositeConfig(config, composite) }
    }

private fun ProcessingSpec.workaroundConfiguration(config: Config): Config {
    var declaredConfig: Config = config

    if (rulesSpec.activateAllRules) {
        val deprecatedRules = loadDeprecations().filterIsInstance<DeprecatedRule>().toSet()
        declaredConfig = AllRulesConfig(declaredConfig, deprecatedRules)
    }

    if (!rulesSpec.autoCorrect) {
        declaredConfig = DisabledAutoCorrectConfig(declaredConfig)
    }

    if (configSpec.useDefaultConfig || config === Config.empty) {
        declaredConfig = CompositeConfig(declaredConfig, getDefaultConfiguration())
    }

    return declaredConfig
}
