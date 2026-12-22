package dev.detekt.api

import dev.detekt.api.internal.validateIdentifier

/**
 * A rule set is a collection of rules and must be defined within a rule set provider implementation.
 */
class RuleSet(val id: RuleSetId, val rules: Map<RuleName, (Config) -> Rule>) {
    companion object {
        operator fun invoke(id: RuleSetId, rules: List<(Config) -> Rule>): RuleSet =
            RuleSet(id, rules.associateBy { it(Config.empty).ruleName })
    }
}

class RuleSetId(val value: String) {
    init {
        validateIdentifier(value)
    }

    override fun equals(other: Any?): Boolean = other is RuleSetId && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value
}
