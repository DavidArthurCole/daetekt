package dev.detekt.tooling.api.spec

import java.nio.file.Path
import java.util.concurrent.ExecutorService

interface ExecutionSpec {

    /**
     * [ExecutorService] to be used for parsing and analysis.
     */
    val executorService: ExecutorService?

    /**
     * Uses [executorService] to parse input paths.
     */
    val parallelParsing: Boolean

    /**
     * Uses [executorService] to run rules in parallel.
     */
    val parallelAnalysis: Boolean

    val analysisSessions: Int get() = 1

    val profileOutput: Path? get() = null

    val validateClasspath: Boolean get() = true
}
