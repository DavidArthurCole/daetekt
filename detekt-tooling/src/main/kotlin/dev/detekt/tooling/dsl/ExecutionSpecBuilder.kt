package dev.detekt.tooling.dsl

import dev.detekt.tooling.api.spec.ExecutionSpec
import java.nio.file.Path
import java.util.concurrent.ExecutorService

@ProcessingModelDsl
class ExecutionSpecBuilder : Builder<ExecutionSpec> {

    var executorService: ExecutorService? = null
    var parallelParsing: Boolean = false
    var parallelAnalysis: Boolean = false
    var analysisSessions: Int = 1
    var profileOutput: Path? = null
    var validateClasspath: Boolean = true
    override fun build(): ExecutionSpec {
        require(analysisSessions >= 1) { "analysisSessions must be at least 1 but was $analysisSessions." }
        return ExecutionModel(
            executorService,
            parallelParsing,
            parallelAnalysis,
            analysisSessions,
            profileOutput,
            validateClasspath,
        )
    }
}

private data class ExecutionModel(
    override val executorService: ExecutorService?,
    override val parallelParsing: Boolean,
    override val parallelAnalysis: Boolean,
    override val analysisSessions: Int,
    override val profileOutput: Path?,
    override val validateClasspath: Boolean,
) : ExecutionSpec
