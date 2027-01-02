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

package me.ahoo.wow.mongo.query

import com.mongodb.MongoException
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.mongoRead
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryStorageFamily
import me.ahoo.wow.query.schema.QueryStorageFamilyRules
import me.ahoo.wow.query.schema.QueryStorageType
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.query.schema.storageFamilies
import me.ahoo.wow.spi.StorageUnavailableException
import org.bson.Document
import kotlin.time.Duration

/**
 * The storage adapter of one aggregate type's snapshot collection: it lists the collection's indexes and compiles
 * MongoDB's storage capabilities for [LogicalQuerySchema] ([facts]). A collection that does not exist yet, before the
 * aggregate type's first snapshot, yields provisional facts of the collection it will be created as, so the Catalog
 * asks again on the next load.
 */
internal class MongoQuerySchemaAdapter internal constructor(
    private val database: MongoDatabase,
    private val collection: String,
    private val dispatcher: CoroutineDispatcher,
    private val operationTimeout: Duration = MongoTimeouts.OPERATION,
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
        val (info, indexes) = withTimeoutOrNull(operationTimeout) {
            dispatcher.mongoRead {
                try {
                    val info = database.listCollections().filter(Filters.eq("name", collection)).first()
                    val indexes = if (info == null) {
                        emptyList()
                    } else {
                        database.getCollection(
                            collection
                        ).listIndexes().into(ArrayList())
                    }
                    info to indexes
                } catch (error: MongoException) {
                    throw QuerySchemaUnavailableException(
                        "Failed to read the MongoDB snapshot collection $collection.",
                        MongoFailures.translate(error),
                    )
                }
            }
        } ?: throw QuerySchemaUnavailableException(
            "Timed out reading the MongoDB snapshot collection $collection after $operationTimeout.",
            StorageUnavailableException(
                "Timed out reading the MongoDB snapshot collection $collection after $operationTimeout.",
            ),
        )
        return facts(logicalSchema, indexes, provisional = info == null)
    }

    companion object {
        /**
         * MongoDB cannot sort by two arrays on independent paths ("cannot sort with keys that are parallel arrays").
         * RANK runs natively with `$setWindowFields`; TOTAL and RUNNING use the core's exact `GroupWindows`
         * accumulator (preserving full double precision and exact cancellation without overflow or 15-digit decimal
         * truncation), and PREVIOUS uses the core's shifted second read. HAVING, top-N, percentiles, distinct counts,
         * FIRST / LAST and root groups run in the pipeline. The core fills a dense date histogram, walking the
         * histogram's own buckets: `$densify` has no time zone, so it could only count local indexes, which merge the
         * hour a fall-back repeats.
         */
        val SUPPORT: StorageSupport = StorageSupport.of(
            aggregation = AggregationSupport.of(
                denseFill = SupportMode.RESIDUAL,
                windows = mapOf(
                    WindowFunction.TOTAL to SupportMode.RESIDUAL,
                    WindowFunction.RUNNING to SupportMode.RESIDUAL,
                    WindowFunction.RANK to SupportMode.NATIVE,
                    WindowFunction.PREVIOUS to SupportMode.RESIDUAL,
                ),
            ),
            parallelArraySort = SupportMode.NONE,
            omitsComputedOverflow = true,
        )

        /**
         * MongoDB reads each declared value type on its own ([QueryStorageFamilyRules.strictValueTypes] off). A date
         * string is no operand ([QueryStorageFamilyRules.dateOperands] off): the snapshot document stores it as text
         * ([me.ahoo.wow.mongo.ExactBson]), and ISO-8601 text does not order as the instants it names (its fraction
         * and offset vary), so a [Temporal.Date] value only exists, as on PostgreSQL. An epoch is a number and
         * supports everything.
         */
        val RULES: QueryStorageFamilyRules = QueryStorageFamilyRules(dateOperands = false, strictValueTypes = false)

        /**
         * The logical paths a sort reads in an index's order: the leading key of each index the model declares, whether
         * or not the collection holds it yet, and the field each of the collection's own indexes leads with
         * ([MongoQueryDocuments.indexLeads]).
         */
        private fun sortLeads(
            logicalSchema: LogicalQuerySchema,
            documents: MongoQueryDocuments,
        ): Set<QueryPathTemplate> {
            val declared = logicalSchema.indexes.map { index ->
                QueryPathTemplate.of(index.keys.first().split('.').map(QueryPathSegment::Property))
            }
            val own = documents.indexLeads.map { field ->
                documents.logical(QueryPathTemplate.of(QueryPathSegment.Property(field)))
            }
            return (declared + own).toSet()
        }

        /**
         * What MongoDB and the collection's indexes prove about [logicalSchema]: per path, the capabilities its
         * declared types can execute under [RULES] (the Catalog applies the storage-independent rules), and model-wide
         * text search where a text index covers the collection. Every logical path binds to its document path
         * ([MongoQueryDocuments.physical] of [documents], a snapshot's by default); a record names it by its logical
         * path. A sort's binding says whether an index backs it: its field leads, after the tenant, an index the model
         * declares ([LogicalQuerySchema.indexes]) or one of the collection's own ([MongoQueryDocuments.indexLeads]).
         */
        internal fun facts(
            logicalSchema: LogicalQuerySchema,
            indexes: List<Document>,
            provisional: Boolean = false,
            documents: MongoQueryDocuments = MongoSnapshotDocuments,
        ): QueryStorageFacts {
            val leads = sortLeads(logicalSchema, documents)
            val bindings = logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.mapValues { (path, value) ->
                val physical = documents.physical(path)
                val types = if (value.mayHoldDecimal()) DECIMAL_STORAGE_TYPES else null
                val capabilityBindings = capabilitiesOf(value).associateWith { capability ->
                    val sorts = capability == QueryCapability.SORT || capability == QueryCapability.CURSOR_SORT
                    QueryFieldBindingTemplate(
                        physical,
                        storageTypes = types,
                        indexed = if (sorts) path in leads else null,
                    )
                }
                QueryValueBindings(
                    bindings = capabilityBindings,
                    projectionPath = physical,
                    responsePath = path,
                    rounding = roundingFor(value, capabilityBindings),
                )
            }
            return QueryStorageFacts(
                bindings = bindings,
                capabilities = if (indexes.hasTextIndex()) {
                    setOf(QueryCapability.FULL_TEXT_TERMS, QueryCapability.FULL_TEXT_PHRASE)
                } else {
                    emptySet()
                },
                // `$percentile` runs with method "approximate"; distinct counts are exact set sizes.
                approximateMetrics = setOf("PERCENTILE"),
                storage = SUPPORT,
                provisional = provisional,
            )
        }

        private fun capabilitiesOf(value: QueryValueSchema): Set<QueryCapability> {
            val capabilities = linkedSetOf(QueryCapability.PRESENCE)
            if (value.alternativesOrSelf().any { it.kind == QueryValueKind.ARRAY }) {
                capabilities += QueryCapability.ELEMENT_SCOPE
            }
            val scalars = value.operationValues().filter { it.kind != QueryValueKind.NULL }
            if (scalars.isEmpty() || scalars.any { it.kind != QueryValueKind.SCALAR }) return capabilities
            // A date string is stored as text: it only exists (see RULES).
            if (scalars.any { it.semanticType == Temporal.Date }) return capabilities
            VALUE_CAPABILITIES.forEach { capability ->
                if (grants(capability, scalars.map { it.storageFamilies(capability, RULES) })) {
                    capabilities += capability
                }
            }
            return capabilities
        }

        private fun grants(capability: QueryCapability, families: List<List<Set<QueryStorageFamily>>>): Boolean =
            families.all { sets -> sets.isNotEmpty() && sets.all(Set<*>::isNotEmpty) } &&
                (capability != QueryCapability.CURSOR_SORT || families.withinOneCursorFamily())

        /** Whether every value a cursor reads falls within one BSON kind: numbers, strings, booleans, or dates. */
        private fun List<List<Set<QueryStorageFamily>>>.withinOneCursorFamily(): Boolean =
            CURSOR_FAMILIES.any { family -> all { sets -> sets.all(family::containsAll) } }

        private fun roundingFor(
            value: QueryValueSchema,
            bindings: Map<QueryCapability, QueryFieldBindingTemplate>,
        ): Map<AggregationFunction, NumericArithmetic> =
            if (QueryCapability.AGGREGATE_NUMERIC in bindings && value.usesDecimal128Arithmetic()) {
                DECIMAL128_ROUNDING
            } else {
                emptyMap()
            }

        private fun List<Document>.hasTextIndex(): Boolean = any { index ->
            index["hidden"] != true && !index.containsKey("partialFilterExpression") &&
                (index["key"] as? Document)?.values?.any { it == "text" } == true
        }

        /**
         * MongoDB `$sum` and `$avg` over BSON `Decimal128` (decimals and unbounded integers) accumulate in 34-digit
         * IEEE-754 decimal128, rounding sums/averages that exceed 34 significant digits.
         */
        private fun QueryValueSchema.usesDecimal128Arithmetic(): Boolean =
            operationValues().any { scalar ->
                scalar.kind == QueryValueKind.SCALAR &&
                    (QueryValueType.DECIMAL in scalar.valueTypes || scalar.bigInteger)
            }

        private fun QueryValueSchema.mayHoldDecimal(): Boolean =
            operationValues().any { scalar ->
                scalar.kind == QueryValueKind.SCALAR &&
                    (scalar.valueTypes.isEmpty() || QueryValueType.DECIMAL in scalar.valueTypes)
            }

        internal val DECIMAL_STORAGE_TYPE: QueryStorageType = QueryStorageType("decimal")
        private val DECIMAL_STORAGE_TYPES: Set<QueryStorageType> = setOf(DECIMAL_STORAGE_TYPE)

        private val DECIMAL128_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DECIMAL128,
            AggregationFunction.AVG to NumericArithmetic.DECIMAL128,
        )

        private val VALUE_CAPABILITIES = listOf(
            QueryCapability.EXACT_MATCH,
            QueryCapability.LITERAL_MATCH,
            QueryCapability.RANGE,
            QueryCapability.SORT,
            QueryCapability.CURSOR_SORT,
            QueryCapability.AGGREGATE_TERMS,
            QueryCapability.AGGREGATE_NUMERIC,
            QueryCapability.AGGREGATE_TEMPORAL,
        )

        private val CURSOR_FAMILIES = listOf(
            setOf(QueryStorageFamily.INTEGRAL, QueryStorageFamily.SIGNED_INTEGRAL, QueryStorageFamily.NUMERIC),
            setOf(QueryStorageFamily.STRING, QueryStorageFamily.EXACT_STRING),
            setOf(QueryStorageFamily.BOOLEAN),
            setOf(QueryStorageFamily.DATE),
        )
    }
}
