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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The snapshot boundaries on a backend that refuses a computed value beyond a double's range and declares so, as
 * PostgreSQL does: a derived one is held to that refusal, and every other boundary answers as on the memory backend,
 * which this is.
 */
class RefusingSnapshotBoundaryTest : SnapshotBoundarySpec() {
    private val storage = InMemoryQueryStorage()

    /** Whether the storage declares that it refuses an overflow; else it is the memory backend, which omits one. */
    private var refuses = true

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        snapshots.forEach(storage::save)
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> {
        val memory = storage.binding(type)
        if (!refuses) return memory
        return QueryBackendBinding(OverflowRefusingBackend(memory.backend), OverflowRefusingAdapter(memory.storage))
    }

    /** What the check of the boundary [id] comes to over a storage that answers each aggregation as [answer] does. */
    private fun checked(id: String, answer: suspend (AggregationQuery) -> List<ObjectNode>): Result<Unit> = blocking {
        val target = BoundaryTarget(
            QueryBoundaries.CASES.single { it.id == id },
            given(emptyList()).schema,
            QueryField("state.amount"),
            group = QueryField("state.status"),
            aggregate = answer,
        )
        runCatching { target.check(QueryField(SnapshotFields.AGGREGATE_ID), MatchNoneFilter) { 0 } }
    }

    @Test
    fun `a derived value beyond a double's range is refused by its code, and by no other failure or answer`() {
        fun derived(answer: suspend (AggregationQuery) -> List<ObjectNode>) =
            checked(QueryBoundaries.DERIVED_BEYOND_DOUBLE, answer)
        fun failing(failure: Throwable) = derived { throw failure }

        failing(QueryOutOfRangeException()).getOrThrow()
        // A storage that refuses the value itself keeps its driver's error as the cause.
        failing(QueryOutOfRangeException(IllegalStateException("numeric overflow"))).getOrThrow()
        failing(QueryExecutionException("unexpected refusal")).exceptionOrNull().assert()
            .isInstanceOf(AssertionError::class.java)
        failing(QueryStorageUnavailableException()).exceptionOrNull().assert()
            .isInstanceOf(QueryStorageUnavailableException::class.java)
        // The null of a storage that omits the overflow, where this one's schema declares that it refuses it.
        val omitted = WowJson.mapper.createObjectNode().putNull("copy").putNull("inverse")
        derived { listOf(omitted) }.exceptionOrNull().assert().isInstanceOf(AssertionError::class.java)
    }

    @Test
    fun `no derived value is an answer only beside the sum it read, where a storage omits the overflow`() {
        refuses = false
        fun derived(total: ObjectNode.() -> Unit) = checked(QueryBoundaries.DERIVED_BEYOND_DOUBLE) {
            listOf(WowJson.mapper.createObjectNode().putNull("copy").putNull("inverse").apply(total))
        }

        derived { put("total", BigDecimal("1e400").add(BigDecimal("10.5"))) }.getOrThrow()
        // An empty summary, one without a value, and one that left the great number out.
        listOf<ObjectNode.() -> Unit>({ }, { putNull("total") }, { put("total", BigDecimal("10.5")) }).forEach {
            derived(it).exceptionOrNull().assert().isInstanceOf(AssertionError::class.java)
        }
    }

    /** What the check of the boundary [id] comes to over a storage that answers a query of a total as [answer] does. */
    private fun ofTotal(id: String, answer: suspend (AggregationQuery) -> List<ObjectNode>): Result<Unit> =
        checked(id) { query ->
            if (query.metrics.any { it.alias == "total" }) {
                answer(query)
            } else {
                List(2) { WowJson.mapper.createObjectNode().putNull("share") }
            }
        }

    /** What the check of the boundary [id] comes to over a storage whose every query of a total fails with [failure]. */
    private fun withoutTotal(id: String, failure: Throwable): Result<Unit> = ofTotal(id) { throw failure }

    @Test
    fun `a failure that is no answer of the storage's is thrown as it is, a declared divergence or not`() {
        listOf(QueryBoundaries.DERIVED_BEYOND_DOUBLE, QueryBoundaries.WINDOW_SHARE_OVERFLOW).forEach { id ->
            listOf(
                IllegalStateException("Aggregation metric [total] must be finite."),
                IOException("broken pipe"),
                CancellationException("cancelled"),
                QueryStorageUnavailableException(),
                QueryTimeoutException(Duration.ofSeconds(1)),
                QueryBusyException("main", maxConcurrent = 1),
            ).forEach { failure ->
                listOf(emptySet<String>(), setOf(id)).forEach { declared ->
                    runCatching { standard(id, declared, BOUNDARY_RULE) { withoutTotal(id, failure).getOrThrow() } }
                        .exceptionOrNull().assert().describedAs("$id, declared $declared: $failure")
                        .isInstanceOf(failure::class.java)
                }
            }
        }
        // What the storage does answer with is a divergence to declare.
        val id = QueryBoundaries.WINDOW_SHARE_OVERFLOW
        assertThrows<TestAbortedException> {
            standard(id, setOf(id), BOUNDARY_RULE) {
                withoutTotal(id, QueryExecutionException("Aggregation metric [amount] must be finite.")).getOrThrow()
            }
        }
    }

    @Test
    fun `a storage's fault the core reports as a query error is thrown as it is, a declared divergence or not`() {
        val fixture = blocking { given(emptyList()) }
        val broken = BrokenBackend(fixture.backend)
        listOf(QueryBoundaries.DERIVED_BEYOND_DOUBLE, QueryBoundaries.WINDOW_SHARE_OVERFLOW).forEach { id ->
            listOf(emptySet<String>(), setOf(id)).forEach { declared ->
                val failure = runCatching {
                    standard(id, declared, BOUNDARY_RULE) {
                        ofTotal(id) { query ->
                            broken.aggregate(QueryAdmission.Trusted.aggregate(query, fixture.schema)).toList()
                        }.getOrThrow()
                    }
                }.exceptionOrNull()
                failure.assert().describedAs("$id, declared $declared: $failure")
                    .isInstanceOf(QueryExecutionException::class.java)
                failure?.cause.assert().describedAs("$id, declared $declared: $failure")
                    .isInstanceOf(IOException::class.java)
            }
        }
    }

    @Test
    fun `a total beyond a double's range is refused by its name or its range, and by no unrelated failure`() {
        fun total(failure: Throwable) = withoutTotal(QueryBoundaries.WINDOW_SHARE_OVERFLOW, failure)

        listOf(
            QueryExecutionException("Aggregation metric [total] must be finite."),
            QueryOutOfRangeException(),
            QueryOutOfRangeException(IllegalStateException("numeric overflow")),
        ).forEach { total(it).getOrThrow() }
        listOf(
            QueryExecutionException("Aggregation metric [amount] must be finite."),
            QueryExecutionException("Column [total] is not in the table."),
        ).forEach { failure ->
            total(failure).exceptionOrNull().assert().describedAs("$failure").isInstanceOf(AssertionError::class.java)
        }
        listOf(
            QueryStorageUnavailableException(),
            QueryTimeoutException(Duration.ofSeconds(1)),
        ).forEach { failure ->
            total(failure).exceptionOrNull().assert().describedAs("$failure").isInstanceOf(failure::class.java)
        }
    }

    /** [adapter]'s storage, which omits no computed overflow. */
    private class OverflowRefusingAdapter(private val adapter: QueryStorageAdapter) : QueryStorageAdapter {
        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            val facts = adapter.facts(logicalSchema)
            return QueryStorageFacts(
                bindings = facts.bindings,
                storage = StorageSupport.of(
                    aggregation = facts.storage.aggregation,
                    parallelArraySort = facts.storage.parallelArraySort,
                    omitsComputedOverflow = false,
                ),
            )
        }
    }

    /** [backend], but a derived metric it computes to no value fails the query as out of range. */
    private class OverflowRefusingBackend(private val backend: QueryBackend) : QueryBackend by backend {
        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
            val derived = query.query.metrics.filterIsInstance<AggregationMetric.Derived>().map { it.alias }
            return backend.aggregate(query, window).onEach { row ->
                if (derived.any { row.path(it).isNull }) throw QueryOutOfRangeException()
            }
        }
    }

    /** [backend] over a connection that breaks under every aggregation. */
    private class BrokenBackend(backend: QueryBackend) : QueryBackend by backend {
        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
            flow { throw IOException("broken pipe") }
    }
}

/**
 * The dataset boundaries on a storage whose decimals end at 76 digits and whose dates are instants, as ClickHouse's: the
 * boundaries over a number it does not keep are skipped, and one instant written twice is stored once, as itself.
 */
class NarrowDatasetBoundaryTest : DatasetBoundarySpec() {
    private val storage = InMemoryDatasetStorage()

    override fun stores(amount: BigDecimal): Boolean = amount.abs() < WIDEST

    override fun createDatasetBindings(): QueryBindings<QueryDataset> = storage

    override suspend fun createTable(table: DatasetTable): ObjectNode = storage.put(table.name, table.rows.map(::row))

    private fun row(values: Map<String, Any?>): ObjectNode = WowJson.mapper.createObjectNode().also { row ->
        values.forEach { (column, value) ->
            when (value) {
                null -> row.putNull(column)
                is String -> row.put(column, value)
                is Boolean -> row.put(column, value)
                is Long -> row.put(column, value)
                is Double -> row.put(column, value)
                is BigDecimal -> row.put(column, value)
                is Instant -> row.put(column, value.toString())
                is List<*> -> row.putArray(column).also { array -> value.forEach { array.add(it as String) } }
                else -> error("Unsupported TCK value [$value].")
            }
        }
    }

    private companion object {
        val WIDEST: BigDecimal = BigDecimal.TEN.pow(76)
    }
}

/** The boundaries of an event's body on the memory backend, by the hooks' defaults alone. */
class DefaultEventBoundaryTest : EventBoundarySpec() {
    private val streams = CopyOnWriteArrayList<EventStreamRecord>()
    private val storage = InMemoryEventQueryStorage({ type -> streams.filter { it.ref.type == type } })

    override suspend fun store(streams: List<Append>) {
        this.streams += streams.map { it.stream }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> = storage.binding(type)
}
