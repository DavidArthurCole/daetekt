package dev.detekt.api

import java.net.URI
import java.nio.file.Path

/**
 * Represents a problem detected by detekt on the source code
 *
 * An Issue has information about the rule that detected the problem, a severity and an entity with information
 * about the position. Entity references can also be considered for deeper characterization.
 */
class Issue(
    val ruleInstance: RuleInstance,
    val entity: Entity,
    val references: List<Entity>,
    val message: String,
    val severity: Severity,
    val suppressReasons: List<String>,
) {

    val location: Location
        get() = entity.location

    private val components: List<Any>
        get() = listOf(ruleInstance, entity, references, message, severity, suppressReasons)

    override fun equals(other: Any?): Boolean = other is Issue && components == other.components

    override fun hashCode(): Int = components.hashCode()

    override fun toString(): String =
        "Issue(ruleInstance=$ruleInstance, entity=$entity, references=$references, message=$message, " +
            "severity=$severity, suppressReasons=$suppressReasons)"

    class Entity(val signature: String, val location: Location) {
        override fun equals(other: Any?): Boolean =
            other is Entity && signature == other.signature && location == other.location

        override fun hashCode(): Int = signature.hashCode() * 31 + location.hashCode()

        override fun toString(): String = "Entity(signature=$signature, location=$location)"
    }

    class Location(val source: SourceLocation, val endSource: SourceLocation, val text: TextLocation, val path: Path) :
        Comparable<Location> {
        private val components: List<Any>
            get() = listOf(source, endSource, text, path)

        override fun compareTo(other: Location): Int = compareValuesBy(this, other, { it.path }, { it.source })

        override fun equals(other: Any?): Boolean = other is Location && components == other.components

        override fun hashCode(): Int = components.hashCode()

        override fun toString(): String = "Location(source=$source, endSource=$endSource, text=$text, path=$path)"
    }
}

val Issue.suppressed: Boolean
    get() = suppressReasons.isNotEmpty()

class RuleInstance(
    val id: String,
    val ruleSetId: RuleSetId,
    val url: URI?,
    val description: String,
    val severity: Severity,
    val active: Boolean,
) {
    private val components: List<Any?>
        get() = listOf(id, ruleSetId, url, description, severity, active)

    override fun equals(other: Any?): Boolean = other is RuleInstance && components == other.components

    override fun hashCode(): Int = components.hashCode()

    override fun toString(): String =
        "RuleInstance(id=$id, ruleSetId=$ruleSetId, url=$url, description=$description, severity=$severity, " +
            "active=$active)"
}
