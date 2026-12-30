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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.query.backend.BackendFreshnessAware
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Unit tests for read-only (`ddl: validate` / `ddl: none`) rewrite observation and [BackendFreshnessAware]
 * wiring across [ElasticsearchSnapshotQueries] and [ElasticsearchEventQueries] (#10373).
 */
class ElasticsearchRewriteFreshnessUnitTest {
    private val time = TestTimeSource()

    private val snapshotSchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "name" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private val eventsSchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                EventStreamFields.EVENTS to QueryValueSchema(
                    QueryValueKind.ARRAY,
                    items = QueryValueSchema(
                        QueryValueKind.OBJECT,
                        properties = mapOf(
                            "body" to QueryValueSchema(
                                QueryValueKind.OBJECT,
                                properties = mapOf(
                                    "note" to QueryValueSchema(
                                        QueryValueKind.SCALAR,
                                        valueTypes = setOf(QueryValueType.STRING),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun stateMappings(
        client: ElasticsearchAsyncClient,
        payload: ElasticsearchPayload = ElasticsearchPayload.Root(SnapshotFields.STATE),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    ): ElasticsearchStateMappings = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        payload,
        timeSource = time,
        rewritePause = {},
        rewriteScope = scope,
    )

    @Test
    fun `validate with missing fields and no _meta wow_rewrite leaves freshness null for snapshots and events (#10373)`():
        Unit = runBlocking {
        val snapStore = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}""",
        )
        val snapMappings = stateMappings(snapStore.client())
        snapMappings.load(INDEX, snapshotSchema, create = false)
        snapMappings.owes(INDEX).assert().isFalse()
        snapMappings.freshness(INDEX).assert().isNull()

        val eventsStore = FakeMappingStore(
            """{"_meta":{"wow_index":"events","wow_format":1},"properties":{"events":{"type":"nested","properties":{"body":{"type":"object","dynamic":false}}}}}""",
        )
        val eventMappings = stateMappings(eventsStore.client(), ElasticsearchPayload.EventBodies)
        eventMappings.load(INDEX, eventsSchema, create = false)
        eventMappings.owes(INDEX).assert().isFalse()
        eventMappings.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `validate and none observe _meta wow_rewrite as rebuilding and re-read at most every 10s until cleared (#10373)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val reads = AtomicInteger()
        var failNextRead = false
        val client = store.client(
            beforeGet = {
                reads.incrementAndGet()
                if (failNextRead) {
                    failNextRead = false
                    throw IOException("cluster glitch")
                }
            },
        )
        val validating = stateMappings(client)
        val none = stateMappings(client)

        validating.load(INDEX, snapshotSchema, create = false)
        validating.owes(INDEX).assert().isFalse()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        none.observe(INDEX)
        none.owes(INDEX).assert().isFalse()
        none.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        store.putCount.assert().isEqualTo(0)

        // Within 10s: follow does nothing and issues no mapping read.
        val readsAfterLoad = reads.get()
        validating.follow(INDEX).assert().isNull()
        none.follow(INDEX).assert().isNull()
        reads.get().assert().isEqualTo(readsAfterLoad)

        // At 10s while debt still stands: re-reads once, stays rebuilding.
        time += 10.seconds
        validating.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        reads.get().assert().isEqualTo(readsAfterLoad + 1)

        // Transient read failure keeps rebuilding and backs off 10s.
        failNextRead = true
        time += 10.seconds
        validating.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

        // Once cleared, both validate and none drop rebuilding after the interval and stop reading.
        store.record(null)
        time += 10.seconds
        validating.follow(INDEX)?.join()
        none.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isNull()
        none.freshness(INDEX).assert().isNull()
        val readsAfterClear = reads.get()
        time += 10.seconds
        validating.follow(INDEX).assert().isNull()
        none.follow(INDEX).assert().isNull()
        reads.get().assert().isEqualTo(readsAfterClear)
    }

    @Test
    fun `observe on a provisional index or an index without debt leaves freshness null (#10373)`(): Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val mappings = stateMappings(store.client())
        mappings.observe(INDEX).provisional.assert().isFalse()
        mappings.freshness(INDEX).assert().isNull()

        store.delete()
        val deleted = stateMappings(store.client())
        deleted.observe(INDEX).provisional.assert().isTrue()
        deleted.freshness(INDEX).assert().isNull()

        // Access-only payload never observes rewrite debt.
        val owedStore = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"access":{"type":"object"}}}""",
        )
        val accessOnly = stateMappings(owedStore.client(), ElasticsearchPayload.Access(SnapshotFields.ACCESS))
        accessOnly.observe(INDEX)
        accessOnly.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `snapshot and events query bindings expose BackendFreshnessAware across auto, validate and none (#10373)`():
        Unit = runBlocking {
        val type = AggregateType("shop", "order")
        val names = ElasticsearchNames()
        val snapshotStore = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},""" +
                """"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val eventsStore = FakeMappingStore(
            """{"_meta":{"wow_index":"events","wow_format":1,"wow_rewrite":{"fields":["events.body.note"]}},""" +
                """"properties":{"events":{"type":"nested","properties":{"body":{"properties":{"note":{"type":"keyword"}}}}}}}""",
        )
        // Under auto the rewrite runs, and does not end: a query meanwhile reports it.
        listOf(snapshotStore, eventsStore).forEach { it.pages.held = CompletableFuture() }

        for (ddl in listOf(Ddl.VALIDATE, Ddl.NONE, Ddl.AUTO)) {
            val snapBinding = ElasticsearchSnapshotQueries(
                snapshotStore.client(),
                names,
                indexDdl = ddl,
                timeSource = time,
                rewritePause = {},
            ).binding(type)
            val snapAware = snapBinding.backend as BackendFreshnessAware
            snapAware.freshnessSignal().assert().isNull()
            snapBinding.storage.facts(snapshotSchema)
            snapAware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)

            val eventBinding = ElasticsearchEventQueries(
                eventsStore.client(),
                names,
                indexDdl = ddl,
                timeSource = time,
                rewritePause = {},
            ).binding(type)
            val eventAware = eventBinding.backend as BackendFreshnessAware
            eventAware.freshnessSignal().assert().isNull()
            eventBinding.storage.facts(eventsSchema)
            eventAware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)
        }
    }

    @Test
    fun `observed rewrite skips concurrent follow while a check is in flight and clears when empty (#10373)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdNext = AtomicBoolean(false)
        val client = store.client(
            beforeGet = {
                if (holdNext.compareAndSet(true, false)) {
                    inFlight.countDown()
                    release.await()
                }
            },
        )
        val asyncMappings = stateMappings(client, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        asyncMappings.observe(INDEX)
        asyncMappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

        holdNext.set(true)
        time += 10.seconds
        val first = checkNotNull(asyncMappings.follow(INDEX))
        inFlight.await()
        // While the first read is in flight, another follow returns null even past the interval.
        time += 10.seconds
        asyncMappings.follow(INDEX).assert().isNull()
        store.record(null)
        release.countDown()
        first.join()
        asyncMappings.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `cancelled observed check keeps rebuilding and releases hold for a later check (#10373)`(): Unit = runBlocking {
        val suspended = CompletableDeferred<Unit>()
        val records = object : RewriteRecords {
            var calls = 0
            override suspend fun read(index: String): RewriteMeta? {
                if (calls++ == 0) {
                    suspended.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                return null
            }

            override suspend fun change(
                index: String,
                settled: Collection<String>,
                change: (RewriteMeta) -> RewriteMeta?,
            ): RewriteMeta? = null

            override suspend fun owe(index: String, fields: Collection<String>): RewriteMeta? = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val observed = ObservedRewrites(records, scope, time)
        observed.observe(INDEX, listOf("state.name"))
        time += 10.seconds
        val first = checkNotNull(observed.follow(INDEX))
        suspended.await()
        first.cancelAndJoin()
        observed.contains(INDEX).assert().isTrue()

        // Hold was released on cancellation: next check after interval succeeds and clears.
        time += 10.seconds
        checkNotNull(observed.follow(INDEX)).join()
        observed.contains(INDEX).assert().isFalse()
    }

    @Test
    fun `freshnessSignal triggers the 10s background check even for descriptor-only traffic (#10373)`(): Unit =
        runBlocking {
            val type = AggregateType("shop", "order")
            val store = FakeMappingStore(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},""" +
                    """"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
            )
            val queries = ElasticsearchSnapshotQueries(
                store.client(),
                ElasticsearchNames(),
                indexDdl = Ddl.VALIDATE,
                timeSource = time,
                rewritePause = {},
            )
            val binding = queries.binding(type)
            val aware = binding.backend as BackendFreshnessAware
            binding.storage.facts(snapshotSchema)
            aware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)

            // Clear _meta.wow_rewrite and poll freshnessSignal() alone (no query before hook).
            store.record(null)
            time += 10.seconds
            aware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)
            var cleared = false
            repeat(POLL_ATTEMPTS) {
                if (aware.freshnessSignal() == null) {
                    cleared = true
                    return@repeat
                }
                delay(POLL_PAUSE_MS)
            }
            cleared.assert().isTrue()
        }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val POLL_ATTEMPTS = 50
        const val POLL_PAUSE_MS = 10L
    }
}
