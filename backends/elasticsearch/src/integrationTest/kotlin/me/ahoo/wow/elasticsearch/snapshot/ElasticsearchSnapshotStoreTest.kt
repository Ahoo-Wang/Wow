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

package me.ahoo.wow.elasticsearch.snapshot

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.UpdateRequest
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.transport.ElasticsearchTransport
import co.elastic.clients.transport.Endpoint
import co.elastic.clients.transport.TransportOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.tck.snapshot.SnapshotStoreSpec
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class ElasticsearchSnapshotStoreTest : SnapshotStoreSpec() {
    /**
     * The store at its default refresh (`none`), as a service runs it: a write is searchable only after the index's next
     * refresh, so the spec's `pending` cases hold what the store owes there (#7431).
     */
    override fun createStore(context: String): SnapshotStore =
        (ElasticsearchStoreProvider().open(ElasticsearchFixture.config(options = emptyMap())) as ElasticsearchStore)
            .snapshots(context)

    @Test
    fun `a store of another context refuses the ref`() {
        val store = createStore(ElasticsearchFixture.newContext())
        val ref = AggregateType(ElasticsearchFixture.newContext(), "aggregate").ref("tenant", "a")
        assertThrownBy<IllegalArgumentException> { runBlocking { store.load(ref) } }
    }

    /**
     * The snapshot table registry is mapped `dynamic: false`, as the snapshot and events indices are: a field a later
     * version writes within the format is kept in `_source`, unindexed, where `strict` refused the whole document.
     */
    @Test
    fun `the snapshot table registry should keep a field a later version writes, and read the table`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val store = ElasticsearchFixture.store().snapshots(context) as ElasticsearchSnapshotStore
            val type = AggregateType(context, "aggregate")
            store.prepare(type)
            store.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            val id = ElasticsearchFixture.names.snapshots(context, type.name)
            // Its fill is stored by its wire name, as every stored enumeration is.
            val tables = ElasticsearchFixture.names.snapshotTables
            ElasticsearchFixture.client.get({ it.index(tables).id(id) }, ObjectNode::class.java).await()
                .source()!!.path("fill").stringValue().assert().isEqualTo("subscription")
            val later = JsonNodeFactory.instance.objectNode().put("revision", 2).put("access_schema", "")
                .put("epoch", 2).put("rebuilding", true).put("backfilled", false).put("fill", "subscription")
                .put("removed", false).put("generation", 1).put("marks", 0L).put("later", "a 10.1 field")
            ElasticsearchFixture.client.index<ObjectNode> {
                it.index(tables).id(id).document(later).refresh(Refresh.True)
            }.await()
            checkNotNull(store.table(type)).revision.assert().isEqualTo(2)
            // A fill this version does not know, its old spelling among them, is refused, naming it.
            later.put("fill", "SUBSCRIPTION")
            ElasticsearchFixture.client.index<ObjectNode> {
                it.index(tables).id(id).document(later).refresh(Refresh.True)
            }.await()
            assertThrownBy<IllegalStateException> { runBlocking { store.table(type) } }
                .message().contains("SUBSCRIPTION")
        }

    @Test
    fun `validate refuses a missing index and none touches nothing`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val validating = ElasticsearchFixture.store(Ddl.VALIDATE).snapshots(context)
        val ref = AggregateType(context, "aggregate").ref("tenant", "a")
        val ref2 = AggregateType(context, "aggregate").ref("tenant", "b")
        assertThrownBy<IllegalStateException> { runBlocking { validating.load(ref) } }
        assertThrownBy<IllegalStateException> { runBlocking { validating.loadAll(listOf(ref, ref2)) } }
        val none = ElasticsearchFixture.store(Ddl.NONE).snapshots(context)
        none.load(ref).assert().isNull()
        none.loadAll(listOf(ref, ref2)).assert().isEmpty()
        // Created once, a validating store reads it.
        (ElasticsearchFixture.store().snapshots(context) as ElasticsearchSnapshotStore).createIndex("aggregate")
        validating.load(ref).assert().isNull()
        validating.loadAll(listOf(ref, ref2)).assert().isEmpty()
    }

    @Test
    fun `an index of another layout behind the alias is refused`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
        ElasticsearchFixture.client.indices().create {
            it.index(ElasticsearchIndices.concreteOf(index)).aliases(index) { alias -> alias.isWriteIndex(true) }
        }.get()
        val store = ElasticsearchFixture.store().snapshots(context)
        assertThrownBy<IllegalStateException> {
            runBlocking { store.load(AggregateType(context, "aggregate").ref("tenant", "a")) }
        }.hasMessageContaining("records the layout")
    }

    @Test
    fun `an index of the layout that maps a property otherwise is refused by validate and by auto, naming it`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
            val keyword = "\"tenant_id\": { \"type\": \"keyword\" }"
            ElasticsearchSnapshotIndex.DEFINITION.indexOf(keyword).assert().isNotNegative()
            val definition =
                ElasticsearchSnapshotIndex.DEFINITION.replaceFirst(keyword, "\"tenant_id\": { \"type\": \"text\" }")
            ElasticsearchFixture.client.indices().create {
                it.index(ElasticsearchIndices.concreteOf(index)).withJson(definition.reader())
                    .aliases(index) { alias -> alias.isWriteIndex(true) }
            }.get()
            for (ddl in listOf(Ddl.VALIDATE, Ddl.AUTO)) {
                val store = ElasticsearchFixture.store(ddl).snapshots(context)
                assertThrownBy<IllegalStateException> {
                    runBlocking { store.load(AggregateType(context, "aggregate").ref("tenant", "a")) }
                }.hasMessageContaining("properties.tenant_id.type is \"text\", where this version maps \"keyword\"")
                    .hasMessageContaining("delete [${ElasticsearchIndices.concreteOf(index)}]")
            }
        }

    @Test
    fun `a concrete index of the alias's own name is refused, naming what to do`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
            ElasticsearchFixture.client.indices().create { it.index(index) }.get()
            for (ddl in listOf(Ddl.AUTO, Ddl.VALIDATE)) {
                val store = ElasticsearchFixture.store(ddl).snapshots(context)
                assertThrownBy<IllegalStateException> {
                    runBlocking { store.load(AggregateType(context, "aggregate").ref("tenant", "a")) }
                }.hasMessage(ElasticsearchIndices.concreteIndex(index))
            }
        }

    @Test
    fun `an alias of several indices, or one that is not its index's write alias, is refused`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val several = ElasticsearchFixture.names.snapshots(context, "several")
        for (suffix in listOf("--1", "--2")) {
            ElasticsearchFixture.client.indices().create { create ->
                create.index(several + suffix).aliases(several) { alias -> alias }
            }.get()
        }
        val unwritten = ElasticsearchFixture.names.snapshots(context, "unwritten")
        ElasticsearchFixture.client.indices().create {
            it.index(ElasticsearchIndices.concreteOf(unwritten))
                .aliases(unwritten) { alias -> alias.isWriteIndex(false) }
        }.get()
        val store = ElasticsearchFixture.store().snapshots(context)
        assertThrownBy<IllegalStateException> {
            runBlocking { store.load(AggregateType(context, "several").ref("tenant", "a")) }
        }.hasMessageContaining("[$several] points at 2 indices")
        assertThrownBy<IllegalStateException> {
            runBlocking { store.load(AggregateType(context, "unwritten").ref("tenant", "a")) }
        }.hasMessageContaining("[$unwritten] is not the write alias")
    }

    @Test
    fun `an alias made by hand without is_write_index is its one index's write alias`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val index = ElasticsearchFixture.names.snapshots(context, type.name)
        // As the operate page has an operator create the pair, but with the alias's flag left out.
        ElasticsearchFixture.client.indices().create {
            it.withJson(java.io.StringReader(ElasticsearchSnapshotIndex.DEFINITION))
                .index(ElasticsearchIndices.concreteOf(index)).aliases(index) { alias -> alias }
        }.get()
        val store = ElasticsearchFixture.store(Ddl.VALIDATE).snapshots(context)
        store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
        store.load(type.ref("tenant", "a"))?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a single document Elasticsearch refuses fails its save as refused`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val store = createStore(context)
        // A field name Elasticsearch cannot map, written through the index API rather than a batch.
        assertThrownBy<StorageRefusedException> {
            runBlocking { store.save(snapshot("a", 1, aggregate = type).copyWith(state = """{"":1}""")) }
        }
    }

    @Test
    fun `under none a write to a missing index is refused, naming it, and creates nothing`(): Unit = runBlocking {
        // #6785: without the alias, Elasticsearch created the index on the first write, with a mapping it guessed.
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "unmade")
        val index = ElasticsearchFixture.names.snapshots(context, type.name)
        val store = ElasticsearchFixture.store(Ddl.NONE).snapshots(context)
        assertThrownBy<IllegalStateException> { runBlocking { store.save(snapshot("a", 1, aggregate = type)) } }
            .hasMessage(ElasticsearchIndices.missingAlias(index))
        val outcome = store.saveAll(listOf(snapshot("b", 1, aggregate = type))).single()
        (outcome as SnapshotSaveOutcome.Failed).cause.message.assert()
            .isEqualTo(ElasticsearchIndices.missingAlias(index))
        ElasticsearchFixture.client.indices().exists { it.index(index) }.get().value().assert().isFalse()
        ElasticsearchFixture.client.indices().exists { it.index(ElasticsearchIndices.concreteOf(index)) }.get().value()
            .assert().isFalse()
    }

    @Test
    fun `a refused save marks a stale version once, and a deleted index loads nothing`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val store = createStore(context)
        val type = AggregateType(context, "aggregate")
        val newer = snapshot("a", 2, aggregate = type).copyWith(stateRevision = 2, epoch = 2)
        store.save(newer).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("a", 5, aggregate = type).copyWith(epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.save(snapshot("a", 4, aggregate = type).copyWith(epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.rebuilds.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(newer.ref)
        ElasticsearchFixture.client.indices().delete {
            it.index(ElasticsearchIndices.concreteOf(ElasticsearchFixture.names.snapshots(context, "aggregate")))
        }.get()
        store.load(newer.ref).assert().isNull()
        store.loadAll(listOf(newer.ref, type.ref("tenant", "b"))).assert().isEmpty()
    }

    @Test
    fun `a batch's document Elasticsearch refuses fails alone`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val store = createStore(context)
        val type = AggregateType(context, "aggregate")
        val saved = snapshot("a", 1, aggregate = type)
        // A field name Elasticsearch cannot map.
        val refused = snapshot("b", 1, aggregate = type).copyWith(state = """{"":1}""")
        val outcomes = store.saveAll(listOf(saved, refused))
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        (outcomes[1] as SnapshotSaveOutcome.Failed).cause.assert().isInstanceOf(IllegalArgumentException::class.java)
        store.load(saved.ref)?.version.assert().isEqualTo(1)
        store.load(refused.ref).assert().isNull()
    }

    @Test
    fun `a batch to an index deleted under the store is refused, and under auto the next one creates the pair again`():
        Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val store = createStore(context)
        val type = AggregateType(context, "aggregate")
        val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
        store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
        // The index is gone under the store, which made sure of it: the multi-get reports it missing so each document
        // reads as absent, and the write is refused rather than creating an index of a guessed mapping.
        ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index)) }.get()
        val batch = listOf(snapshot("a", 2, aggregate = type), snapshot("b", 1, aggregate = type))
        store.saveAll(batch).forEach { outcome ->
            (outcome as SnapshotSaveOutcome.Failed).cause.message.assert()
                .isEqualTo(ElasticsearchIndices.missingAlias(index))
        }
        ElasticsearchFixture.client.indices().exists { it.index(index) }.get().value().assert().isFalse()
        store.saveAll(batch).assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.Written)
        ElasticsearchFixture.client.indices().existsAlias { it.name(index) }.get().value().assert().isTrue()
    }

    override suspend fun removeTable(aggregate: AggregateType): Boolean {
        val index = ElasticsearchFixture.names.snapshots(aggregate.context, aggregate.name)
        ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index)) }.await()
        return true
    }

    override suspend fun writeRecordField(aggregate: AggregateType, field: String, value: String): Boolean {
        val names = ElasticsearchFixture.names
        val request = UpdateRequest.of<ObjectNode, Map<String, String>> {
            it.index(names.snapshotTables).id(names.snapshots(aggregate.context, aggregate.name))
                .doc(mapOf(field to value)).refresh(Refresh.True)
        }
        ElasticsearchFixture.client.update(request, ObjectNode::class.java).await()
        return true
    }

    override suspend fun recordField(aggregate: AggregateType, field: String): String? {
        val names = ElasticsearchFixture.names
        val request = GetRequest.of {
            it.index(names.snapshotTables).id(names.snapshots(aggregate.context, aggregate.name)).realtime(true)
        }
        val record = ElasticsearchFixture.client.get(request, ObjectNode::class.java).await()
        return record.source()?.get(field)?.stringValue()
    }

    override fun createGatedStore(context: String, beforeRecordWrite: () -> Unit): SnapshotStore {
        val names = ElasticsearchFixture.names
        val client = ElasticsearchFixture.client._transport()
        val transport = GatedTransport(client, names.snapshotTables, beforeRecordWrite)
        return ElasticsearchSnapshotStore(ElasticsearchAsyncClient(transport), names, context)
    }

    override suspend fun refusedTypeStore(context: String, made: String): SnapshotStore {
        (ElasticsearchFixture.store().snapshots(context) as ElasticsearchSnapshotStore).createIndex(made)
        return ElasticsearchFixture.store(Ddl.VALIDATE).snapshots(context)
    }

    @Test
    fun `a write that missed an index renewed meanwhile should be told so, not that auto makes it again empty`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val holding = AtomicBoolean()
            val arrived = CompletableDeferred<Unit>()
            val released = CountDownLatch(1)
            val checking = createGatedStore(context) {
                if (holding.compareAndSet(true, false)) {
                    arrived.complete(Unit)
                    released.await()
                }
            }
            val initial = SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)
            checking.rebuilds.prepare(type)
            checking.rebuilds.replace(type, null, initial).assert().isTrue()
            checking.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
            removeTable(type)
            val logger = LoggerFactory.getLogger(ElasticsearchSnapshotStore::class.java.name) as Logger
            val told = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(told)
            try {
                // Its write misses the index; its removal mark waits while another node renews the table.
                holding.set(true)
                val write = snapshot("a", 2, aggregate = type)
                val saving = async(Dispatchers.Default) { runCatching { checking.save(write) } }
                try {
                    select {
                        arrived.onAwait { true }
                        saving.onAwait { false }
                    }.assert().isTrue()
                    val renewer = createStore(context).rebuilds
                    renewer.prepare(type)
                    renewer.replace(type, initial, initial.renewed(2)).assert().isTrue()
                } finally {
                    released.countDown()
                }
                // The mark lost: not removed, the write's failure stands, and the log says what happened.
                saving.await().exceptionOrNull().assert().isInstanceOf(MissingAliasException::class.java)
                val messages = told.list.map { it.formattedMessage }
                messages.any { "was made again meanwhile by another node" in it }.assert().isTrue()
                messages.none { "creates it again at the next use, empty" in it }.assert().isTrue()
            } finally {
                logger.detachAppender(told)
            }
            checking.save(snapshot("a", 3, aggregate = type)).written.assert().isTrue()
        }

    /**
     * [delegate], each write of a document of [tables], the registry of the tables' records, sent once
     * [beforeRecordWrite] has returned, which runs on a thread of its own.
     */
    private class GatedTransport(
        private val delegate: ElasticsearchTransport,
        private val tables: String,
        private val beforeRecordWrite: () -> Unit,
    ) : ElasticsearchTransport {
        override fun <RequestT, ResponseT, ErrorT> performRequest(
            request: RequestT,
            endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
            options: TransportOptions?,
        ): ResponseT = delegate.performRequest(request, endpoint, options)

        override fun <RequestT, ResponseT, ErrorT> performRequestAsync(
            request: RequestT,
            endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
            options: TransportOptions?,
        ): CompletableFuture<ResponseT> = if (request is IndexRequest<*> && request.index() == tables) {
            CompletableFuture.runAsync(beforeRecordWrite)
                .thenCompose { delegate.performRequestAsync(request, endpoint, options) }
        } else {
            delegate.performRequestAsync(request, endpoint, options)
        }

        override fun jsonpMapper(): JsonpMapper = delegate.jsonpMapper()

        override fun options(): TransportOptions = delegate.options()

        /** The fixture's client stays open for the other tests. */
        override fun close() = Unit
    }

    @Test
    fun `an index deleted under a running store's table record should be found removed by the write that misses it`():
        Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val store = createStore(context)
        val type = AggregateType(context, "aggregate")
        val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
        store.rebuilds.prepare(type)
        store.rebuilds.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
        removeTable(type)
        // The write that misses it writes nothing, and is not a failure: what it held is the log's.
        store.save(snapshot("a", 2, aggregate = type)).written.assert().isFalse()
        store.saveAll(listOf(snapshot("b", 1, aggregate = type))).assert().containsExactly(SnapshotSaveOutcome.Refused)
        store.load(type.ref("tenant", "a")).assert().isNull()
        checkNotNull(store.rebuilds.table(type)).removed.assert().isTrue()
        // Not created again under auto.
        ElasticsearchFixture.client.indices().existsAlias { it.name(index) }.get().value().assert().isFalse()
    }

    @Test
    fun `a batch missing a running store's table record index should be found removed, not failed`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val store = createStore(context)
            val type = AggregateType(context, "aggregate")
            store.rebuilds.prepare(type)
            store.rebuilds.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            store.saveAll(listOf(snapshot("a", 1, aggregate = type))).assert()
                .containsExactly(SnapshotSaveOutcome.Written)
            removeTable(type)
            store.saveAll(listOf(snapshot("a", 2, aggregate = type), snapshot("b", 1, aggregate = type))).assert()
                .containsExactly(SnapshotSaveOutcome.Refused, SnapshotSaveOutcome.Refused)
            checkNotNull(store.rebuilds.table(type)).removed.assert().isTrue()
        }

    @Test
    fun `many first writes to a fresh index, from several stores at once, all land`(): Unit = runBlocking {
        repeat(ROUNDS) {
            val context = ElasticsearchFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val stores = (1..STORES).map { createStore(context) }
            val saved = coroutineScope {
                (1..WRITERS).map { writer ->
                    async(Dispatchers.Default) {
                        stores[writer % STORES].save(snapshot("w$writer", 1, aggregate = type)).written
                    }
                }.awaitAll()
            }
            saved.assert().doesNotContain(false)
            for (writer in 1..WRITERS) {
                stores.first().load(type.ref("tenant", "w$writer"))?.version.assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `a first write waits for an index whose primary is not active yet`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
        // The index exists, as another node just created it, and its primary is not assigned yet.
        val unassigned = ElasticsearchSnapshotIndex.DEFINITION.replace(
            "\"index.mapping.ignore_malformed\": true",
            "\"index.mapping.ignore_malformed\": true, \"index.routing.allocation.require._name\": \"nowhere\"",
        )
        ElasticsearchFixture.client.indices().create {
            it.withJson(java.io.StringReader(unassigned)).index(ElasticsearchIndices.concreteOf(index))
                .aliases(index) { alias -> alias.isWriteIndex(true) }.waitForActiveShards { active -> active.count(0) }
        }.get()
        val type = AggregateType(context, "aggregate")
        val saving = async(Dispatchers.Default) { createStore(context).save(snapshot("a", 1, aggregate = type)) }
        delay(ALLOCATION_DELAY)
        saving.isCompleted.assert().isFalse()
        ElasticsearchFixture.client.indices().putSettings {
            it.index(index).withJson(java.io.StringReader("""{"index.routing.allocation.require._name": null}"""))
        }.get()
        saving.await().written.assert().isTrue()
        createStore(context).load(type.ref("tenant", "a"))?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a write that returned is read back by id at once at the default refresh, before any search sees it`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val opened = ElasticsearchStoreProvider().open(ElasticsearchFixture.config(options = emptyMap()))
            val store = (opened as ElasticsearchStore).snapshots(context) as ElasticsearchSnapshotStore
            store.createIndex("aggregate")
            val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
            // No refresh runs on its own: only a real-time read can see what is written next.
            ElasticsearchFixture.client.indices().putSettings {
                it.index(index).withJson(java.io.StringReader("""{"index.refresh_interval": "-1"}"""))
            }.get()
            val type = AggregateType(context, "aggregate")
            val ref = type.ref("tenant", "a")
            store.save(snapshot("a", 1, aggregate = type)).written.assert().isTrue()
            store.load(ref)?.version.assert().isEqualTo(1)
            // Each later write is guarded by the document it reads in real time.
            store.save(snapshot("a", 2, aggregate = type)).written.assert().isTrue()
            store.save(snapshot("a", 1, aggregate = type)).written.assert().isFalse()
            store.load(ref)?.version.assert().isEqualTo(2)
            store.saveAll(listOf(snapshot("a", 3, aggregate = type), snapshot("b", 1, aggregate = type)))
                .assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.Written)
            val refB = type.ref("tenant", "b")
            store.load(ref)?.version.assert().isEqualTo(3)
            store.load(refB)?.version.assert().isEqualTo(1)
            val batchLoaded = store.loadAll(listOf(ref, refB, type.ref("tenant", "absent")))
            batchLoaded.keys.assert().containsExactly(ref, refB)
            batchLoaded.getValue(ref).version.assert().isEqualTo(3)
            batchLoaded.getValue(refB).version.assert().isEqualTo(1)
            ElasticsearchFixture.client.count { it.index(index) }.get().count().assert().isZero()
        }

    @Test
    fun `the longest id the rule takes, behind a long tenant, is saved and read back by its bounded document id`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val store = createStore(context) as ElasticsearchSnapshotStore
            store.createIndex("aggregate")
            val type = AggregateType(context, "aggregate")
            // 512 bytes of id behind 64 characters of tenant: more than the 512 bytes Elasticsearch takes in an _id.
            val tenant = "t".repeat(LONG_TENANT)
            val ids = listOf("购".repeat(170) + "xx", "😀".repeat(128), "x".repeat(256))
            ids.forEach { id ->
                store.save(snapshot(id, 1, tenant = tenant, aggregate = type)).written.assert().isTrue()
                store.save(snapshot(id, 2, tenant = tenant, aggregate = type)).written.assert().isTrue()
                store.save(snapshot(id, 1, tenant = tenant, aggregate = type)).written.assert().isFalse()
                store.load(type.ref(tenant, id))?.version.assert().isEqualTo(2)
            }
            store.saveAll(ids.map { snapshot(it, 3, tenant = tenant, aggregate = type) })
                .assert().containsOnly(SnapshotSaveOutcome.Written)
            ids.map { store.load(type.ref(tenant, it))?.version }.assert().containsOnly(3)
            // One document each, its _id within the bytes Elasticsearch takes.
            val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
            val documentIds = ElasticsearchFixture.client.search(
                { it.index(index).size(ids.size + 1) },
                Void::class.java,
            ).get().hits().hits().map { checkNotNull(it.id()) }
            documentIds.assert().hasSize(ids.size)
            documentIds.forEach { it.toByteArray(Charsets.UTF_8).size.assert().isLessThanOrEqualTo(512) }
        }

    @Test
    fun `a store that waits for the refresh keeps four writes in flight, the others the default two`() {
        fun inFlight(refresh: String?): Int {
            val options = refresh?.let { mapOf(ElasticsearchStoreProvider.REFRESH.key to it) } ?: emptyMap()
            val opened = ElasticsearchStoreProvider().open(ElasticsearchFixture.config(options = options))
            return (opened as ElasticsearchStore).snapshots(ElasticsearchFixture.newContext()).writesInFlight
        }
        inFlight("wait-for").assert().isEqualTo(4)
        inFlight("none").assert().isEqualTo(SnapshotStore.DEFAULT_WRITES_IN_FLIGHT)
        inFlight("immediate").assert().isEqualTo(SnapshotStore.DEFAULT_WRITES_IN_FLIGHT)
        inFlight(null).assert().isEqualTo(SnapshotStore.DEFAULT_WRITES_IN_FLIGHT)
    }

    @Test
    fun `saveAll batches multiple aggregate types and preserves full state on MarkStale`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val store = createStore(context)
        val orders = AggregateType(context, "order")
        val payments = AggregateType(context, "payment")
        val newerOrder = snapshot("o1", 2, aggregate = orders).copyWith(
            stateRevision = 2,
            epoch = 2,
            state = """{"id":"o1","keep":"preserved"}""",
        )
        store.save(newerOrder).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val staleAttempt = snapshot("o1", 5, aggregate = orders).copyWith(stateRevision = 1, epoch = 1)
        val payment = snapshot("p1", 1, aggregate = payments)
        store.saveAll(listOf(staleAttempt, payment)).assert().containsExactly(
            SnapshotSaveOutcome.RefusedPending,
            SnapshotSaveOutcome.Written,
        )
        val loaded = store.loadAll(listOf(newerOrder.ref, payment.ref))
        loaded[newerOrder.ref]?.state.assert().isEqualTo("""{"id":"o1","keep":"preserved"}""")
        loaded[newerOrder.ref]?.version.assert().isEqualTo(2)
        loaded[payment.ref]?.version.assert().isEqualTo(1)
        store.rebuilds.pending(orders, 2, limit = 10).map { it.ref }.assert().containsExactly(newerOrder.ref)
    }

    @Test
    fun `outdated checks schema_fingerprint via an ephemeral runtime field without mutating persisted mappings`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val store = createStore(context) as ElasticsearchSnapshotStore
            val type = AggregateType(context, "aggregate")
            val index = ElasticsearchFixture.names.snapshots(context, type.name)
            val current = "0123456789abcdef"
            val older = "fedcba9876543210"
            store.save(snapshot("a", 1, aggregate = type).copyWith(schemaFingerprint = older, epoch = 1))
                .assert().isEqualTo(SnapshotSaveOutcome.Written)
            val before = ElasticsearchFixture.client.indices().getMapping { it.index(index) }.await()
                .mappings().values.single().mappings()
            store.rebuilds.outdated(type, current).assert().isTrue()
            store.rebuilds.outdated(type, older).assert().isFalse()

            val after = ElasticsearchFixture.client.indices().getMapping { it.index(index) }.await()
                .mappings().values.single().mappings()
            after.toString().assert().isEqualTo(before.toString())
            after.runtime().assert().doesNotContainKey("wow_outdated_shape")
            after.properties().assert().doesNotContainKey("wow_outdated_shape")
            val fpMapping = checkNotNull(after.properties()["schema_fingerprint"]?.keyword())
            fpMapping.index().assert().isEqualTo(false)
            fpMapping.docValues()?.enabled().assert().isEqualTo(false)

            // F8: outdated on a missing type creates neither alias nor concrete index.
            val unmade = AggregateType(context, "unmade_outdated")
            val unmadeIndex = ElasticsearchFixture.names.snapshots(context, unmade.name)
            store.rebuilds.outdated(unmade, current).assert().isFalse()
            ElasticsearchFixture.client.indices().exists { it.index(unmadeIndex) }.get().value().assert().isFalse()
            ElasticsearchFixture.client.indices().exists { it.index(ElasticsearchIndices.concreteOf(unmadeIndex)) }
                .get().value().assert().isFalse()
        }

    private companion object {
        const val ALLOCATION_DELAY = 1_500L
        const val LONG_TENANT = 64
        const val ROUNDS = 10
        const val STORES = 8
        const val WRITERS = 64
    }
}
