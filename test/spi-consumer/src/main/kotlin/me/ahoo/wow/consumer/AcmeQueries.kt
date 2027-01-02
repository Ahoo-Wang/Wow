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

package me.ahoo.wow.consumer

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.query.schema.storageFamilies
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.auth.Authorization
import java.util.concurrent.ConcurrentHashMap

/**
 * The query side of an `acme-snapshots` store: its snapshots' queries over the in-memory reference backend, with the
 * facts of Acme's own [AcmeStorageAdapter], and the indexes the aggregates declare, which Acme keeps as names.
 */
class AcmeQueries(private val storage: InMemoryQueryStorage) : StoreQueries {
    private val held = ConcurrentHashMap<AggregateType, Set<String>>()

    override suspend fun readsReplica(): Boolean = false

    // region indexes
    override fun snapshots(options: StoreQueryOptions): StoreQueryBindings = object : StoreQueryBindings {
        override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> =
            QueryBackendBinding.of(storage.binding(key).backend, AcmeStorageAdapter)

        override val indexes: StoreQueryIndexes = AcmeIndexes(options.indexDdl)
    }

    private inner class AcmeIndexes(private val ddl: Ddl) : StoreQueryIndexes {
        override fun prepare(type: AggregateType) = Unit

        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
            // Builds what the plan names and the store lacks, at once, under `auto`; drops nothing.
            if (!ddl.creates) return inspect(type, plan)
            val planned = namesOf(plan)
            val missing = planned - held[type].orEmpty()
            held.merge(type, planned) { current, _ -> current + planned }
            return report(type, planned, missing.toList(), missing.toList())
        }

        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
            if (!ddl.checks) return QueryIndexReport.NONE
            val planned = namesOf(plan)
            return report(type, planned, emptyList(), (planned - held[type].orEmpty()).toList())
        }

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> {
            // Nothing goes while a planned index is not there: a replacement first, then what it replaces.
            if (!ddl.creates) return emptyList()
            val found = inspect(type, plan)
            if (found.missing.isNotEmpty()) return emptyList()
            held.computeIfPresent(type) { _, current -> current - found.unplanned.toSet() }
            return found.unplanned
        }

        /** What Acme holds against [planned]: Acme builds an index at once, so none is invalid or building. */
        private fun report(type: AggregateType, planned: Set<String>, created: List<String>, missing: List<String>) =
            QueryIndexReport(
                created = created,
                missing = missing,
                invalid = emptyList(),
                building = emptyList(),
                unplanned = (held[type].orEmpty() - planned).filter(QueryIndexNames::isManaged),
            )

        /** Each planned index's managed name: its fingerprint is of its keys, Acme's whole definition of an index. */
        private fun namesOf(plan: QueryIndexPlan): Set<String> = plan.indexes.mapTo(LinkedHashSet()) { index ->
            // Acme's rule on top of the plan's: an index keys one value per record.
            index.keys.forEach { key ->
                require(key.cardinality == QueryCardinality.SINGLE) {
                    "Index [${index.name}] has the key [${key.field}], which holds many values."
                }
            }
            QueryIndexNames.managed("", index.name, index.keys.joinToString { it.field.path }, index.name)
        }
    }
    // endregion indexes
}

/**
 * What Acme's storage serves, in the public vocabulary alone: every path of the model with presence, an element
 * scope where it is an array, and each value capability whose storage families its scalar values all have.
 */
object AcmeStorageAdapter : QueryStorageAdapter {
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

    // region facts
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = QueryStorageFacts.build {
        logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.forEach { (path, value) ->
            val stored = QueryFieldBindingTemplate.of(path, storageTypes = null)
            binding(path, QueryValueBindings.of(capabilitiesOf(value).associateWith { stored }, path, path))
        }
        storage(
            StorageSupport.of(
                aggregation = AggregationSupport.of(
                    having = SupportMode.RESIDUAL,
                    topN = SupportMode.RESIDUAL,
                    denseFill = SupportMode.RESIDUAL,
                ),
                omitsComputedOverflow = true,
            ),
        )
    }
    // endregion facts

    private fun capabilitiesOf(value: QueryValueSchema): Set<QueryCapability> {
        val capabilities = linkedSetOf(QueryCapability.PRESENCE)
        if (value.alternativesOrSelf().any { it.kind == QueryValueKind.ARRAY }) {
            capabilities += QueryCapability.ELEMENT_SCOPE
        }
        val scalars = value.operationValues().filter { it.kind != QueryValueKind.NULL }
        if (scalars.isEmpty() || scalars.any { it.kind != QueryValueKind.SCALAR }) return capabilities
        VALUE_CAPABILITIES.forEach { capability ->
            val families = scalars.map { it.storageFamilies(capability) }
            if (families.all { sets -> sets.isNotEmpty() && sets.all(Set<*>::isNotEmpty) }) capabilities += capability
        }
        return capabilities
    }
}

/**
 * Application-level [ReadAuthorizer] proving that matching [QueryModelRef.Snapshot] and [QueryModelRef.Dataset]
 * (with `else`) compiles on the public application API with no opt-in.
 */
class AcmeReadAuthorizer(private val allowedRole: String) : ReadAuthorizer {
    override suspend fun authorize(caller: Caller, read: ReadAction): Authorization = when (val ref = read.ref) {
        is QueryModelRef.Snapshot -> if (ref.type.context == "acme" || caller.hasRole(allowedRole) == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of("Role [$allowedRole] required to read snapshot ${ref.type}.")
        }
        is QueryModelRef.Dataset -> if (ref.name.context == "acme" && caller.hasRole(allowedRole) == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of("Role [$allowedRole] required to read dataset ${ref.name}.")
        }
        else -> Authorization.Allowed
    }
}
