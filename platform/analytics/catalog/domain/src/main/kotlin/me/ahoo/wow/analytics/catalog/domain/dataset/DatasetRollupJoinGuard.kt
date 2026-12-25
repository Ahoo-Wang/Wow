/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind

/**
 * Guards joins onto pre-aggregated [DatasetRollup]s against leaving out `groupBy` keys, which turns a rollup join
 * into a 1-to-N fan-out that repeats subject rows and breaks unique row identity (#10787).
 */
internal object DatasetRollupJoinGuard {
    /** Bound join facts passed from [DatasetJoinBinder] to [checkJoinKeys]. */
    internal data class Context(
        val what: String,
        val rollup: BoundRollup?,
        val join: DatasetJoin,
        val definition: DatasetDefinition,
        val rights: List<DatasetExpression.Ref>,
        val badRollupKeyFound: Boolean,
        val joinBound: Boolean,
        val maskedBy: Set<String>,
    )

    /**
     * Checks that a [Context.join] onto a rollup (bound as [Context.rollup], or declared in [Context.definition] when
     * its own source is absent) covers every `groupBy` key unless [DatasetDefinition.identity] is omitted or
     * references every omitted key; when allowed, records a publication approval reason naming any omitted keys.
     */
    fun checkJoinKeys(context: Context, problems: DatasetProblems, approvals: MutableList<DatasetApproval>) {
        if (context.join.on.isEmpty() || context.badRollupKeyFound) return
        val (groupBy, joinedOn) = rollupJoinKeys(context.rollup, context.join, context.definition, context.rights)
            ?: return
        val omitted = omittedKeys(groupBy, joinedOn)
        if (omitted.isEmpty()) return
        val identity = context.definition.identity
        val coveredByIdentity = identity != null &&
            omittedKeys(groupBy, joinedOn + identityRollupKeys(context.definition, context.join.alias)).isEmpty()
        if (identity != null && !coveredByIdentity) {
            val include = when {
                context.join.kind != DatasetJoinKind.LEFT -> "include the omitted keys in $identity"
                context.maskedBy.isEmpty() ->
                    "include the omitted keys in $identity as values that are never null, " +
                        "such as ifNull(toString(${context.join.alias}.${omitted.first()}), '')"
                context.maskedBy == setOf(context.join.alias) ->
                    "join it as INNER and include the omitted keys in $identity"
                else -> null
            }
            val advice = include?.let { ", $it" }.orEmpty()
            problems += "${context.what} leaves out the rollup's groupBy keys $omitted, which repeats the subject's " +
                "rows and breaks unique identity $identity: join on all groupBy keys$advice, " +
                "remove them from groupBy, or drop identity if finer rows are intended."
        } else if (context.joinBound) {
            approvals += DatasetApproval.RollupKeysOmitted(alias = context.join.alias, keys = omitted)
        }
    }

    /**
     * The names of [groupBy] keys that [joinedOn] leaves out, in declaration order. A key whose local
     * [DatasetExpression.Ref] matches a joined key's is already constrained by that join key (using local `ref`, not
     * `expandedRef`, because two distinct unnests of one array expand to the same path).
     */
    private fun omittedKeys(
        groupBy: List<Pair<String, DatasetExpression.Ref>>,
        joinedOn: Set<String>,
    ): List<String> {
        val joinedRefs = groupBy.filter { it.first in joinedOn }.mapTo(HashSet()) { it.second }
        return groupBy.filterNot { it.first in joinedOn || it.second in joinedRefs }.map { it.first }
    }

    private fun rollupJoinKeys(
        rollup: BoundRollup?,
        join: DatasetJoin,
        definition: DatasetDefinition,
        rights: List<DatasetExpression.Ref>,
    ): Pair<List<Pair<String, DatasetExpression.Ref>>, Set<String>>? {
        if (rollup != null) {
            if (rights.size != join.on.size) return null
            return rollup.groupBy.map { it.name to it.ref } to rights.mapTo(HashSet()) { it.column }
        }
        if (definition.identity == null) return null
        val declared = definition.rollups.firstOrNull { it.alias == join.alias } ?: return null
        val groupBy = declared.groupBy.mapNotNull { key -> parseRef(key.from)?.let { key.name to it } }
        if (groupBy.size != declared.groupBy.size) return null
        val groupByNames = groupBy.mapTo(HashSet()) { it.first }
        val joinedOn = join.on.mapNotNull { key ->
            parseRef(key.right)?.takeIf { it.alias == declared.alias && it.path.isEmpty() && it.column in groupByNames }
                ?.column
        }
        return if (joinedOn.size == join.on.size) groupBy to joinedOn.toSet() else null
    }

    private fun identityRollupKeys(definition: DatasetDefinition, rollupAlias: String): Set<String> {
        val col = definition.columns.singleOrNull { it.name == definition.identity } ?: return emptySet()
        val text = col.from.takeIf { col.expression == null } ?: col.expression.takeIf { col.from == null }
        val expression = text?.let(::parseExpression) ?: return emptySet()
        return expression.refs()
            .filter { it.alias == rollupAlias && it.path.isEmpty() }
            .mapTo(HashSet()) { it.column }
    }

    private fun parseRef(text: String): DatasetExpression.Ref? = parseExpression(text) as? DatasetExpression.Ref

    private fun parseExpression(text: String): DatasetExpression? = try {
        DatasetExpression.parse(text)
    } catch (_: DatasetExpressionException) {
        null
    }
}
