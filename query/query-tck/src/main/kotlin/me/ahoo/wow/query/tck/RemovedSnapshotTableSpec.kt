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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * What a store's snapshot queries answer once a snapshot table (its table, collection or index) is missing, held for
 * every store that records its tables ([SnapshotRebuildStore]) with the same cases, under every `ddl` (#10345). A
 * table missing under its record was removed, and whatever it held is not answered as nothing: every query is refused
 * with [QueryDatasetUnavailableException]. A store under `ddl: none` reads the record too and writes nothing to it. A
 * table without a record, never made, holds nothing: it is answered as empty.
 *
 * What the record says is never guessed: a query that cannot read it, or finds the tables' registry in a format this
 * version does not read, fails, and is not answered as empty either.
 *
 * The queries are those of the store as the host opens it, its [StoreQueries] facet. A store's test opens it over the
 * test's database ([open]) and over one no store used ([openUnused]), and does what only an operator does: it removes
 * the table ([remove]), reads its record as stored ([record]) and lists what the unused database holds ([structures]),
 * where it makes a later version's registry too ([recordLater]).
 */
@WowSpi
abstract class RemovedSnapshotTableSpec : SnapshotQueryFixtures() {
    /** A store over the test's database under [ddl], opened anew as a node that starts opens it. */
    protected abstract fun open(ddl: Ddl): Store

    /** A store under `ddl: none` over a database nothing was made in: not even the registry of the snapshot tables. */
    protected abstract fun openUnused(): Store

    /** The name of each table, collection or index the database of [unused] ([openUnused]) holds, whoever made it. */
    protected abstract suspend fun structures(unused: Store): List<String>

    /**
     * Makes the registry of the snapshot tables in the database of [unused] ([openUnused]), empty, as a later version
     * of Wow would: recorded in a format after the one this version reads.
     */
    protected abstract suspend fun recordLater(unused: Store)

    /** Removes [type]'s snapshot table, as an operator does: its structure is gone, its record kept. */
    protected abstract suspend fun remove(type: AggregateType)

    /** The whole record of [type]'s snapshot table as the store keeps it, or null when it has none. */
    protected abstract suspend fun record(type: AggregateType): String?

    /**
     * The `ddl` under which a query itself finds its table removed: every one, unless the store's statements miss no
     * table, and what manages its tables (a maintenance round) looks for them instead. `none` is always among them:
     * nothing else looks there.
     */
    protected open val refusing: Set<Ddl> = Ddl.entries.toSet()

    /** Records [type]'s table, as a node's start does, then saves [snapshots] to it. */
    override suspend fun store(snapshots: List<SnapshotRecord>) {
        rebuilds(Ddl.AUTO).apply {
            prepare(type)
            replace(type, null, SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION))
        }
        val store = open(Ddl.AUTO).snapshots(type.context)
        snapshots.forEach { store.save(it).written.assert().isTrue() }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> = binding(open(Ddl.AUTO))

    private fun binding(store: Store): QueryBackendBinding<QueryBackend> {
        val queries = checkNotNull(store.facet<StoreQueries>()) { "The store ${store.name} is not queried." }
        val snapshots = checkNotNull(queries.snapshots(StoreQueryOptions.of(store.config.ddl)))
        return checkNotNull(snapshots.binding(type))
    }

    private fun rebuilds(ddl: Ddl): SnapshotRebuildStore = open(ddl).snapshots(type.context).rebuilds

    /** The queries of [type]'s snapshots in [store], and the schema their facts give now. */
    protected suspend fun queriesOf(store: Store): Fixture = binding(store).let { Fixture(it.backend, schemaOf(it)) }

    /** Each query of a snapshot model over [filter], by name, as how many records, or snapshots counted, it answers. */
    private fun Fixture.queries(filter: FilterExpression): Map<String, suspend () -> Long> {
        val admission = QueryAdmission.Trusted
        val count = AggregationMetric.Count(COUNT)
        val grouped = AggregationQuery(
            filter,
            groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
            metrics = listOf(count),
        )
        return linkedMapOf(
            "list" to { list(ListQuery(filter)).size.toLong() },
            SINGLE to { if (backend.single(admission.single(SingleQuery(filter), schema)) == null) 0L else 1L },
            "page, its total" to {
                val page = backend.paged(admission.paged(PagedQuery(filter, total = TotalMode.EXACT), schema))
                page.list.size.toLong().assert().isEqualTo(page.total)
                checkNotNull(page.total)
            },
            "page without a total" to {
                backend.paged(admission.paged(PagedQuery(filter, total = TotalMode.NONE), schema)).list.size.toLong()
            },
            "cursor" to {
                backend.cursor(admission.cursor(CursorQuery(filter, size = PAGE), schema)).list.size.toLong()
            },
            "count" to { backend.countBounded(admission.count(CountQuery(filter), schema)).count },
            "bounded count" to { backend.countBounded(admission.count(CountQuery(filter, PAGE), schema)).count },
            "groups" to { aggregate(grouped).sumOf { it.path(COUNT).longValue() } },
            "summary" to {
                aggregate(AggregationQuery(filter, metrics = listOf(count))).single().path(COUNT).longValue()
            },
        )
    }

    /**
     * Every query of [queries] fails: [check] reads each one's failure, null when it was answered, and what to say of
     * it.
     */
    protected suspend fun failed(
        queries: Fixture,
        state: String,
        check: suspend (failure: Throwable?, query: String) -> Unit,
    ) {
        // The filter of the second pass matches nothing: neither is its answer of a removed table known to be none.
        listOf(MatchAllFilter, NOTHING).forEach { filter ->
            queries.queries(filter).forEach { (name, query) ->
                val answer = runCatching { query() }
                check(answer.exceptionOrNull(), "$name of $filter, $state: $answer")
            }
        }
    }

    /** Every query of [queries] is refused, naming the type and why, and runs [after] once it was. */
    protected suspend fun refused(queries: Fixture, state: String, after: suspend (query: String) -> Unit = {}) =
        failed(queries, state) { failure, query ->
            failure.assert().describedAs(query).isInstanceOf(QueryDatasetUnavailableException::class.java)
            checkNotNull(failure).message.assert().contains("[$type]").contains("removed from their store")
            after(query)
        }

    /**
     * Every query of [queries] fails on the registry of the snapshot tables, recorded in a format this version does not
     * read: the caller is told the storage failed, and the cause, which is logged, says why.
     */
    protected suspend fun laterFormat(queries: Fixture, state: String) = failed(queries, state) { failure, query ->
        failure.assert().describedAs(query).isInstanceOf(QueryExecutionException::class.java)
        val refused = checkNotNull(failure).cause
        refused.assert().describedAs(query).isInstanceOf(IllegalStateException::class.java)
        checkNotNull(refused).message.assert().describedAs(query).contains("wow_snapshot_table", "this version")
    }

    /** Every query of [queries] is answered, as of [orders], each of which is in the table. */
    private suspend fun filled(queries: Fixture, state: String) {
        queries.queries(MatchAllFilter).forEach { (name, query) ->
            query().assert().describedAs("$name, $state")
                .isEqualTo(if (name == SINGLE) 1L else orders().size.toLong())
        }
    }

    /** Every query of [queries] over [filter] is answered, as of no snapshot. */
    private suspend fun empty(queries: Fixture, state: String, filter: FilterExpression = MatchAllFilter) {
        queries.queries(filter).forEach { (name, query) ->
            query().assert().describedAs("$name, $state").isZero()
        }
    }

    /** A table removed under a running node, and under one that starts after it, is refused under [ddl]. */
    private fun removedUnder(
        ddl: Ddl,
        after: suspend (recorded: String?, query: String) -> Unit = { _, _ -> },
    ) = blocking {
        assumeTrue(ddl == Ddl.NONE || ddl in refusing, "What manages the tables finds it, not a query.")
        store(orders())
        val node = open(ddl)
        val running = queriesOf(node)
        running.queries(MatchAllFilter).getValue("count")().assert().isEqualTo(orders().size.toLong())
        val recorded = record(type)
        recorded.assert().isNotNull()
        remove(type)
        refused(running, "under a running node") { after(recorded, it) }
        // The schema read since is that of a table not there: admitted against it, a query is refused alike.
        refused(queriesOf(node), "its schema read since") { after(recorded, it) }
        refused(queriesOf(open(ddl)), "under a node that starts") { after(recorded, it) }
    }

    @Test
    fun `under auto a query of a table removed under its record should be refused`() = removedUnder(Ddl.AUTO)

    @Test
    fun `under validate a query of a table removed under its record should be refused`() = removedUnder(Ddl.VALIDATE)

    @Test
    fun `under none a query of a table removed under its record should be refused, the record unchanged`() =
        removedUnder(Ddl.NONE) { recorded, query -> record(type).assert().describedAs(query).isEqualTo(recorded) }

    @Test
    fun `under none a query of a table another node recorded removed should be refused, the record unchanged`() {
        blocking {
            store(orders())
            remove(type)
            // A node that manages its tables finds it, and records it.
            checkNotNull(rebuilds(Ddl.AUTO).table(type)).removed.assert().isTrue()
            val recorded = record(type)
            refused(queriesOf(open(Ddl.NONE)), "recorded removed") { query ->
                record(type).assert().describedAs(query).isEqualTo(recorded)
            }
        }
    }

    @Test
    fun `the queries that refused a removed table should answer it once it is filled again`() {
        blocking {
            store(orders())
            val nodes = refusing.associateWith { queriesOf(open(it)) }
            remove(type)
            nodes.forEach { (ddl, queries) -> refused(queries, "under $ddl") }
            val operator = rebuilds(Ddl.AUTO)
            val removed = checkNotNull(operator.table(type))
            removed.removed.assert().isTrue()
            operator.prepare(type)
            operator.replace(type, removed, removed.renewed(2)).assert().isTrue()
            checkNotNull(operator.table(type)).removed.assert().isFalse()
            nodes.forEach { (ddl, queries) -> empty(queries, "renewed, under $ddl") }
            store(orders())
            nodes.forEach { (ddl, queries) -> filled(queries, "filled again, under $ddl") }
        }
    }

    @Test
    fun `a query of a table never made should be answered as empty, recording none`() {
        blocking {
            // The registry is there: another type's table is in it.
            val other = AggregateType(type.context, "other")
            rebuilds(Ddl.AUTO).apply {
                prepare(other)
                replace(other, null, SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION))
            }
            Ddl.entries.forEach { ddl ->
                empty(queriesOf(open(ddl)), "under $ddl")
                record(type).assert().describedAs("under $ddl").isNull()
            }
        }
    }

    @Test
    fun `under none a query of a database no store used should be answered as empty, making nothing`() {
        blocking {
            val unused = openUnused()
            empty(queriesOf(unused), "with no registry")
            // Neither the registry the queries look for, nor its format record, nor the table.
            structures(unused).assert().isEmpty()
        }
    }

    @Test
    fun `under none a query should be refused while the registry is of a later format, never answered as empty`() {
        blocking {
            val unused = openUnused()
            recordLater(unused)
            structures(unused).assert().isNotEmpty()
            // The registry lists no table: read all the same, it would say the type's was never made.
            laterFormat(queriesOf(unused), "the registry of a later format")
        }
    }

    @Test
    fun `a query of a table that stands should be answered as empty when it finds nothing`() {
        blocking {
            store(emptyList())
            Ddl.entries.forEach { ddl -> empty(queriesOf(open(ddl)), "recorded, nothing saved, under $ddl") }
            store(orders())
            Ddl.entries.forEach { ddl -> empty(queriesOf(open(ddl)), "nothing matches, under $ddl", NOTHING) }
        }
    }

    private companion object {
        const val COUNT = "count"
        const val SINGLE = "single"
        const val PAGE = 100
        val STATUS = QueryField("state.status")

        /** Matches none of the spec's orders. */
        val NOTHING: FilterExpression = EqualFilter(STATUS, "NONE")
    }
}
