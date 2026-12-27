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

package me.ahoo.wow.query.dataset

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.valueOr

/**
 * Gives a dataset of [QueryDatasetLineage.SOURCE] its source's protection, as [sources] say what its table holds; a
 * dataset of another lineage keeps its declaration.
 *
 * - A column its source masks ([QueryDatasetSource.Masked]) is masked by the stricter of the dataset's declaration and
 *   the source's rule: the source's when the dataset declares nothing, the declaration's when it is as strict or
 *   stricter. A declaration looser than its source, by its level or by what its mask keeps, is refused with an
 *   [IllegalArgumentException] naming the source's path: a dataset has no approver, so it only tightens. A column so
 *   protected is then refused as the dataset's identity or eventTime, as a sensitive one it declares is
 *   ([QueryDataset.identity]).
 * - A column that holds a whole document with protected values in it ([QueryDatasetSource.Opaque]) is refused: a
 *   field masks a column whole, never one path in it.
 * - A dataset whose table's source is unknown is served [unavailable][QueryDataset.unavailable], [UNRESOLVED], and
 *   the node logs why: a missing link fails closed, until its author declares `"lineage": "none"`.
 *
 * A dataset file, of either lineage, is held to what [sources] know of its table ([requireHeld]), a refusal naming
 * what to declare: its tenant column the table's, never tenantless over one; a binding of the table's aggregate by
 * the table's id column; no read of an aggregate read through its access policy but through that binding; no `none`
 * over protected columns. Such an aggregate is one a policy this node holds is of ([governs]: one it hosts, or one
 * the policy names), or one its source says declares access attributes, which has a policy on the node that hosts it.
 * Bound, it is then refused by a node that does not host it ([QueryDatasets]' access check, [hosts]), so only a node
 * that hosts it serves it. So is any other aggregate this node does not host, declaring no attribute, that no policy
 * here names: whether one governs it only the node that hosts it knows. Over a table they do not know, its declaration
 * is its author's. A dataset of [QueryDatasetLineage.DECLARED] is left as it is: whoever built it held it to its source.
 *
 * A custom mask strategy of the source is resolved by [strategies], as a snapshot read resolves it.
 */
internal class DatasetLineages(
    private val sources: QueryDatasetSources,
    private val strategies: MaskStrategyResolver,
    private val governs: (AggregateType) -> Boolean,
    private val hosts: (AggregateType) -> Boolean,
) {
    fun resolve(dataset: QueryDataset): QueryDataset {
        if (dataset.lineage == QueryDatasetLineage.DECLARED) {
            return dataset
        }
        val source = sources.sourceOf(dataset)
        source?.let { requireHeld(dataset, it) }
        if (dataset.lineage == QueryDatasetLineage.NONE) {
            return dataset
        }
        // SOURCE, and a lineage this version does not know: given its source's protection, never served as is.
        source ?: return unresolved(dataset)
        val fields = dataset.declaration.fields.mapValues { (field, declaration) ->
            when (val column = source.columns[field.path.substringBefore('.')]) {
                null -> declaration
                is QueryDatasetSource.Masked -> inherited(dataset, field, declaration, source, column)
                // An opaque column, and a protection this version does not know, cannot be masked: refused, closed.
                else -> throw unreadable(dataset, field, source, column)
            }
        }
        return dataset.withDeclaration(QuerySchemaDeclaration(fields, dataset.declaration.indexes))
    }

    /**
     * Refuses [dataset] where its declaration contradicts what [source] says of its table, naming what to declare: a
     * tenantless scope, or another tenant column, over a table whose rows hold their tenant; a binding of the table's
     * aggregate by another id column, which would read each row by another aggregate's attributes; a table of an
     * aggregate read through its access policy, read without that aggregate's binding, which would read its rows by no
     * policy; a table of an aggregate this node does not host, whose policy, if any, it cannot know;
     * `"lineage": "none"` over a table with protected columns, which would serve them raw.
     */
    private fun requireHeld(dataset: QueryDataset, source: QueryDatasetSource) {
        val name = dataset.name
        val scope = dataset.scope
        source.tenant?.let { tenant ->
            val declared = scope.tenant?.let { "holds its tenant in ${it.path}" } ?: "declares itself tenantless"
            require(scope.tenant?.path == tenant) {
                "Dataset [$name] $declared, but reads ${source.description}, whose rows each hold their tenant in " +
                    "$tenant: declare \"scope\": {\"tenant\": \"$tenant\"}, so each caller reads its own tenant's rows."
            }
        }
        val aggregate = source.aggregate ?: return requireNoneUnprotected(dataset, source)
        scope.access?.takeIf { it.aggregate == aggregate }?.let { binding ->
            require(binding.id.path == source.id) {
                "Dataset [$name] binds $aggregate by ${binding.id.path}, but reads ${source.description}, whose rows " +
                    "hold their $aggregate id in ${source.id}: declare \"id\": \"${source.id}\" in its \"access\"."
            }
        }
        if (source.declaresAccess || governs(aggregate)) {
            val bound = scope.access?.aggregate
            require(bound == aggregate) {
                val declare = "\"scope\": {\"access\": {\"aggregate\": \"$aggregate\", \"id\": \"${source.id}\"}}"
                val way = if (hosts(aggregate)) {
                    "Declare $declare."
                } else {
                    "This node does not host $aggregate and cannot read its policy: serve the dataset from a node " +
                        "that hosts it, declaring $declare."
                }
                "Dataset [$name] reads ${source.description}, whose rows are of $aggregate, which is read through " +
                    "its access policy, but ${if (bound == null) "binds no aggregate" else "is bound to $bound"}: its " +
                    "rows would be read without that policy. $way"
            }
        } else {
            require(hosts(aggregate)) {
                "Dataset [$name] reads ${source.description}, whose rows are of $aggregate, which this node does not " +
                    "host: it cannot know whether an access policy governs $aggregate. Serve the dataset from a node " +
                    "that hosts $aggregate."
            }
        }
        requireNoneUnprotected(dataset, source)
    }

    /** Refuses [dataset] when it declares `"lineage": "none"` over a table [source] says holds protected values. */
    private fun requireNoneUnprotected(dataset: QueryDataset, source: QueryDatasetSource) {
        require(dataset.lineage != QueryDatasetLineage.NONE || source.columns.isEmpty()) {
            "Dataset [${dataset.name}] declares \"lineage\": \"none\", but reads ${source.description}, which holds " +
                "the protected values of ${source.columns.keys}: declare \"lineage\": \"source\", the default, so it " +
                "inherits their protection."
        }
    }

    private fun inherited(
        dataset: QueryDataset,
        field: QueryField<*>,
        declaration: QueryFieldDeclaration,
        source: QueryDatasetSource,
        column: QueryDatasetSource.Masked,
    ): QueryFieldDeclaration {
        // A mask holds a string alone: a write-only value of another type has none, and no read answers it (#7711).
        require(!column.writeOnly || declaration.valueTypes.valueOr(emptySet()) == setOf(QueryValueType.STRING)) {
            "Dataset [${dataset.name}] reads [$field], the column ${column.path} of ${source.description}, which " +
                "holds a write-only value: no read answers it, and one of another type than a string has no mask. " +
                "Leave the field out of the dataset."
        }
        val inherited = MaskRule(column.level, column.mask, strategies)
        val declared = (declaration.maskRule as? DeclarationValue.Set)?.value
            ?: return declaration.copy(maskRule = DeclarationValue.Set(inherited))
        require(!looser(declared, inherited)) {
            "Dataset [${dataset.name}] declares [$field] ${textOf(declared)}, looser than its source " +
                "${column.path} of ${source.description}, ${textOf(inherited)}: a dataset only tightens its source's " +
                "protection. Declare it as strict, or leave it out to inherit it; loosening it is a change to the " +
                "state's @Sensitive."
        }
        return declaration
    }

    private fun unreadable(
        dataset: QueryDataset,
        field: QueryField<*>,
        source: QueryDatasetSource,
        column: QueryDatasetSource.Column,
    ): IllegalArgumentException = IllegalArgumentException(
        if (column is QueryDatasetSource.Opaque) {
            "Dataset [${dataset.name}] reads [$field], a column of ${source.description} that holds the protected " +
                "values ${column.paths}: a field masks a column whole, never one value in it. Read the value from " +
                "its own column, as the state's flat table (_state_flat) holds it."
        } else {
            "Dataset [${dataset.name}] reads [$field], a column of ${source.description} protected as $column, " +
                "which this version cannot mask: it cannot be read."
        },
    )

    private fun unresolved(dataset: QueryDataset): QueryDataset {
        logger.error {
            "Dataset [${dataset.name}] is unavailable: its backend cannot tell what its table holds " +
                "(${dataset.storage}), so it cannot mask the values a state marks sensitive. Read a state's flat " +
                "table (_state_flat) of this node, or declare \"lineage\": \"none\" if the table holds no such value."
        }
        return if (dataset.unavailable == null) dataset.withUnavailable(UNRESOLVED) else dataset
    }

    companion object {
        /** Why a dataset whose table's source is unknown is unavailable, as its queries are answered: fixed words. */
        const val UNRESOLVED: String = "source unknown: it declares \"lineage\": \"none\" if its table holds no " +
            "sensitive value"

        private val logger = KotlinLogging.logger {}

        /** Whether [declared] reveals more than [source]: a lower level, or a mask that keeps more of the value. */
        fun looser(declared: MaskRule, source: MaskRule): Boolean =
            declared.level.isLooserThan(source.level) || keepsMore(declared.mask, source.mask)

        /**
         * Whether [declared] keeps more of a value than [source]: more of either end. A redacted mask reveals nothing
         * (not even length), so it is never looser than any mask and only another redacted mask is as strict as it. A
         * custom strategy keeps what it keeps, so only the same strategy, a full mask, or a redacted mask is known to
         * keep no more.
         */
        private fun keepsMore(declared: QueryMask, source: QueryMask): Boolean = when {
            declared == source || declared == QueryMask.REDACT -> false
            source == QueryMask.REDACT -> true
            declared == QueryMask.FULL -> false
            declared is QueryMask.Keep && source is QueryMask.Keep ->
                declared.prefix > source.prefix || declared.suffix > source.suffix

            else -> true
        }

        private fun textOf(rule: MaskRule): String = when (val mask = rule.mask) {
            QueryMask.FULL -> "${rule.level}, masked whole"
            QueryMask.Redact -> "${rule.level}, redacted"
            is QueryMask.Keep -> "${rule.level}, keeping ${mask.prefix} first and ${mask.suffix} last characters"
            is QueryMask.Strategy -> "${rule.level}, masked by the strategy [${mask.name}]"
        }
    }
}
