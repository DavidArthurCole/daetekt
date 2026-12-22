@file:OptIn(KaExperimentalApi::class)

package dev.detekt.psi

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.resolution.function
import org.jetbrains.kotlin.analysis.api.resolution.single
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.resolution.tryResolveCall
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression

fun KtCallExpression.isCalling(callableId: CallableId): Boolean = isCalling(listOf(callableId))

fun KtCallExpression.isCalling(callableIds: List<CallableId>) =
    analyze(this) {
        tryResolveCall()?.single?.function?.symbol?.callableId in callableIds
    }

fun KtCallExpression.isCallingWithNonNullCheckArgument(callableId: CallableId): Boolean {
    val argument = valueArguments.firstOrNull()?.getArgumentExpression() as? KtBinaryExpression ?: return false
    return argument.isNonNullCheck() && isCalling(callableId)
}
