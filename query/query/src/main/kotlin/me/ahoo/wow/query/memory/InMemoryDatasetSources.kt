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

package me.ahoo.wow.query.memory

import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccessPlan
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryViolation
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * A governed dataset's sources ([QueryDatasetAccessSource]) as the in-memory storage reads them, the way ClickHouse
 * reads its compiled views (#9819). Each row carries a source's inlined access columns, as such a view does: its
 * record ([QueryDatasetAccessSource.rawAccessColumn], none or empty where the row has no record of the source) and
 * each attribute under [QueryDatasetAccessSource.accessColumnPrefix]. A policy's restriction of a source
 * (`@access.<alias>`) is compared on those attributes, and:
 * - a `PRIMARY`, `INNER` or `LEFT` `RESTRICT` source reads only the rows it admits ([DatasetAccessSql.rowConditionOf]);
 * - a `LEFT` `MASK_COLUMNS` source empties the columns that depend on it in a row whose record does not admit the
 *   caller ([DatasetAccessSql.maskGuardOf]), before the caller's filter, sort and groups read them, so a masked value
 *   is `NULL` to the caller (an array an empty one);
 * - a `REFERENCE_ONLY` source restricts nothing.
 *
 * An attribute is compared on its inlined column: a `NULL` one holds no value, so `EXISTS` reads whether it has one.
 * A comparison with a value of another access type does not hold; a stored value that is no access type is refused.
 * A row that lacks a governed source's record column, or, holding a record, an attribute column a restriction compares,
 * is refused, and no inlined access column is answered.
 */
internal class InMemoryDatasetSources private constructor(
    private val dataset: QueryDataset,
    private val table: String,
    private val sources: List<QueryDatasetAccessSource>,
) {
    private val governed = sources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }

    /** Whether [name] is a column a source inlines: its record or one of its attributes. */
    private fun hidden(name: String): Boolean = sources.any { source ->
        name == source.rawAccessColumn || source.accessColumnPrefix?.let(name::startsWith) == true
    }

    /**
     * The rows [filter] reads out of [rows], each as the caller sees it, and the caller's filter left once the
     * restrictions of the sources are taken out of it.
     */
    fun view(
        rows: List<ObjectNode>,
        admitted: AdmittedQuery<*>,
        filter: FilterExpression,
        filters: InMemoryFilters,
    ): View {
        val plan = DatasetAccessPlan.of(dataset, admitted, filter)
        // Every row holds the record column of every governed source, whatever the grant, before evaluating any row.
        rows.forEach { row -> governed.forEach { row.unmatched(it) } }
        val read = rows.filter { row ->
            plan.rows.all { (source, grant) -> admits(source, grant, row, filters) }
        }.map { row ->
            val masked = plan.masks.filterNot { (source, grant) -> unmasked(source, grant, row, filters) }
                .flatMapTo(linkedSetOf()) { (source, _) -> source.dependentColumns }
            masked.forEach { row.mask(it) }
            row.propertyNames().filter(::hidden).forEach(row::remove)
            row
        }
        return View(read, plan.residual)
    }

    /** A row with no record of [source] (`NULL`); one that lacks the column or holds a non-string is refused. */
    private fun ObjectNode.unmatched(source: QueryDatasetAccessSource): Boolean {
        val raw = checkNotNull(source.rawAccessColumn)
        val node = get(raw) ?: throw DatasetAccessSql.missingAccessColumn(table, source.alias, raw)
        if (node.isNull) return true
        if (!node.isString) {
            throw incompatibleAccessColumn(source.alias, raw, "string", describeKind(node))
        }
        return false
    }

    /** A row with a record of [source]: neither `NULL` nor the empty text a view gives for none. */
    private fun ObjectNode.present(source: QueryDatasetAccessSource): Boolean =
        !unmatched(source) && get(checkNotNull(source.rawAccessColumn)).let { !(it.isString && it.stringValue().isEmpty()) }

    /** Whether a `RESTRICT` [source] reads [row] under [grant], as [DatasetAccessSql.rowConditionOf] says. */
    private fun admits(
        source: QueryDatasetAccessSource,
        grant: SourceGrant,
        row: ObjectNode,
        filters: InMemoryFilters,
    ): Boolean {
        if (source.role == DatasetAccessSourceRole.LEFT && source.allowUnmatched) {
            return when (grant) {
                SourceGrant.Trusted -> true
                SourceGrant.Denied -> row.unmatched(source)
                is SourceGrant.Restricted -> row.unmatched(source) || row.present(source) &&
                    allows(source, grant.predicate, row, filters)
            }
        }
        return when (grant) {
            SourceGrant.Trusted -> source.role != DatasetAccessSourceRole.LEFT || !row.unmatched(source)
            SourceGrant.Denied -> false
            is SourceGrant.Restricted -> row.present(source) && allows(source, grant.predicate, row, filters)
        }
    }

    /** Whether a `MASK_COLUMNS` [source] leaves [row]'s columns as they are, as [DatasetAccessSql.maskGuardOf] says. */
    private fun unmasked(
        source: QueryDatasetAccessSource,
        grant: SourceGrant,
        row: ObjectNode,
        filters: InMemoryFilters,
    ): Boolean = when (grant) {
        SourceGrant.Trusted -> true
        SourceGrant.Denied -> false
        is SourceGrant.Restricted -> row.present(source) && allows(source, grant.predicate, row, filters)
    }

    /** Whether [source]'s attributes in [row] pass [predicate]: each attribute checked and read from its column. */
    private fun allows(
        source: QueryDatasetAccessSource,
        predicate: FilterExpression,
        row: ObjectNode,
        filters: InMemoryFilters,
    ): Boolean {
        val prefix = checkNotNull(source.accessColumnPrefix)
        val record = row.objectNode()
        predicate.comparisons().forEach { comparison ->
            validateOperands(comparison)
            val path = comparison.field.path
            val column = prefix + path
            val value = row.get(column) ?: throw DatasetAccessSql.missingAccessColumn(table, source.alias, column)
            if (!value.isNull) {
                validateAttributeValue(source.alias, column, value)
                record.set(path, value)
            }
        }
        return filters.accessMatches(predicate, record)
    }

    /** The attribute comparisons [this] evaluates, in encounter order. */
    private fun FilterExpression.comparisons(): List<FieldPredicate> = when (this) {
        is AndFilter -> operands.flatMap { it.comparisons() }
        is OrFilter -> operands.flatMap { it.comparisons() }
        is NorFilter -> operands.flatMap { it.comparisons() }
        is FieldPredicate -> listOf(this)
        else -> emptyList()
    }

    /**
     * Validates that every comparison operand belongs to the access-type universe (`String`, integral number,
     * `Boolean`); values outside it are refused, while cross-type comparisons within it evaluate to `false` as
     * `DatasetAccessSourcesSpec` and ClickHouse do.
     */
    internal fun validateOperands(comparison: FieldPredicate) {
        when (comparison) {
            is EqualFilter -> checkAccessOperand(comparison.value)
            is InFilter -> comparison.values.forEach(::checkAccessOperand)
            is ContainsAllFilter -> comparison.values.forEach(::checkAccessOperand)
            else -> Unit
        }
    }

    private fun checkAccessOperand(value: Any?) {
        when (value) {
            is String, is Byte, is Short, is Int, is Long, is Boolean -> Unit
            else -> {
                val typeName = value?.javaClass?.simpleName ?: "null"
                throw QueryViolation.StorageUnsupported("an access restriction operand of type [$typeName]").rejection()
            }
        }
    }

    /** Validates that [value] is a legal attribute scalar or homogeneous array, returning its scalar kind (null if empty array). */
    private fun validateAttributeValue(alias: String, column: String, value: JsonNode): ScalarKind? {
        if (value.isArray) return validateArrayAttribute(alias, column, value)
        return scalarKindOf(value) ?: throw incompatibleAccessColumn(
            alias,
            column,
            "string, integer, boolean, or homogeneous array",
            describeKind(value),
        )
    }

    private fun validateArrayAttribute(alias: String, column: String, value: JsonNode): ScalarKind? {
        var elementKind: ScalarKind? = null
        value.forEach { element ->
            val kind = scalarKindOf(element) ?: throw incompatibleAccessColumn(
                alias,
                column,
                "homogeneous array of string, integer, or boolean",
                "array containing ${describeKind(element)}",
            )
            val current = elementKind
            if (current == null) {
                elementKind = kind
            } else if (current != kind) {
                throw incompatibleAccessColumn(
                    alias,
                    column,
                    "homogeneous ${current.label} array",
                    "mixed array (${current.label} and ${kind.label})",
                )
            }
        }
        return elementKind
    }

    private fun scalarKindOf(node: JsonNode): ScalarKind? = when {
        node.isString -> ScalarKind.STRING
        node.isIntegralNumber -> ScalarKind.INTEGER
        node.isBoolean -> ScalarKind.BOOLEAN
        else -> null
    }

    private fun describeKind(node: JsonNode): String = when {
        node.isIntegralNumber -> "integer"
        node.isNumber -> "decimal"
        else -> node.nodeType.name.lowercase()
    }

    private fun incompatibleAccessColumn(alias: String, column: String, expected: String, actual: String) =
        QueryViolation.StorageUnsupported(
            "$table has access column [$column] for source [$alias] of type $actual, expected $expected",
        ).rejection()

    private enum class ScalarKind(val label: String) {
        STRING("string"),
        INTEGER("integer"),
        BOOLEAN("boolean"),
    }

    /** Empties the column [name], a dataset's columns being at the row's root: an array to an empty one, else `NULL`. */
    private fun ObjectNode.mask(name: String) {
        if (get(name)?.isArray == true) putArray(name) else putNull(name)
    }

    /** The rows a query reads, as its caller sees them, and the filter left for the evaluation. */
    class View(val rows: List<ObjectNode>, val filter: FilterExpression)

    companion object {
        /**
         * The sources of [dataset], whose rows are those of the in-memory [table], as the storage reads them; none for
         * a dataset that declares none. A column a source masks is a column of the row's root.
         */
        fun of(dataset: QueryDataset, table: String): InMemoryDatasetSources? {
            val sources = dataset.scope.accessSources.takeIf { it.isNotEmpty() } ?: return null
            val declared = dataset.declaration.fields.mapKeys { it.key.path }
            maskedColumnsOf(dataset).forEach { column ->
                val field = declared[column]
                require('.' !in column && field != null && !field.holdsFields()) {
                    "Dataset [${dataset.name}] masks [$column], which is no declared column of the in-memory table " +
                        "[$table]'s rows with nothing declared below it."
                }
            }
            return InMemoryDatasetSources(dataset, "the in-memory table $table", sources)
        }

        /** Whether [this] declares fields of its own: properties, a map's values, or those of its elements. */
        private fun QueryFieldDeclaration.holdsFields(): Boolean =
            (properties as? DeclarationValue.Set)?.value?.isNotEmpty() == true ||
                (additionalProperties as? DeclarationValue.Set)?.value != null ||
                (items as? DeclarationValue.Set)?.value?.holdsFields() == true

        /** The columns of [dataset] a `MASK_COLUMNS` source may empty. */
        fun maskedColumnsOf(dataset: QueryDataset): Set<String> = dataset.scope.accessSources
            .filter(DatasetAccessSql::isMaskSource)
            .flatMapTo(linkedSetOf()) { it.dependentColumns }
    }
}
