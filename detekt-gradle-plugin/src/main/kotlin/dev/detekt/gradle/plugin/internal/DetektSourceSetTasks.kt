package dev.detekt.gradle.plugin.internal

import com.android.build.api.dsl.AndroidSourceSet
import com.android.build.api.dsl.CommonExtension
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask
import dev.detekt.gradle.extensions.DetektExtension
import dev.detekt.gradle.internal.addVariantName
import dev.detekt.gradle.internal.existingVariantOrBaseFile
import dev.detekt.gradle.plugin.DetektPlugin
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Project

internal fun Project.registerSourceSetDetektTasks(extension: DetektExtension, name: String, source: Any) {
    val suffix = "${name.replaceFirstChar { it.uppercase() }}SourceSet"
    tasks.register(DetektPlugin.DETEKT_TASK_NAME + suffix, Detekt::class.java) { detektTask ->
        detektTask.setSource(source)
        detektTask.baseline.convention(
            layout.file(
                extension.baseline.flatMap {
                    providers.provider { it.asFile.existingVariantOrBaseFile("${name}SourceSet") }
                }
            )
        )
        if (name == "main") {
            detektTask.explicitApi.convention(mapExplicitArgMode())
        }
        detektTask.description = "Run detekt analysis for $name source set"
    }

    tasks.register(DetektPlugin.BASELINE_TASK_NAME + suffix, DetektCreateBaselineTask::class.java) { baselineTask ->
        baselineTask.setSource(source)
        baselineTask.baseline.convention(
            layout.file(extension.baseline.map { it.asFile.addVariantName("${name}SourceSet") })
        )
        if (name == "main") {
            baselineTask.explicitApi.convention(mapExplicitArgMode())
        }
        baselineTask.description = "Creates detekt baseline for $name source set"
    }
}

internal object DetektAndroidSourceSets {
    fun registerTasks(project: Project, extension: DetektExtension) {
        val android = project.extensions.findByType(CommonExtension::class.java) ?: return

        @Suppress("UNCHECKED_CAST")
        val sourceSets = android.sourceSets as NamedDomainObjectContainer<AndroidSourceSet>
        sourceSets.configureEach { sourceSet ->
            val directories = project.provider { sourceSet.kotlin.directories + sourceSet.java.directories }
            val source = project.objects.fileCollection().from(directories)
            project.registerSourceSetDetektTasks(extension, sourceSet.name, source)
        }
    }
}
