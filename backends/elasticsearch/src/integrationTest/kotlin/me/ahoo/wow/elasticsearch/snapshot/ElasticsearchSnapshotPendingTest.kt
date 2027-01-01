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

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.transport.ElasticsearchTransport
import co.elastic.clients.transport.Endpoint
import co.elastic.clients.transport.TransportOptions
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture

/**
 * At the store's default refresh (`none`) a write is searchable only after the index's next refresh, and `pending` is
 * a search: a scan from the first refreshes the index before it reads, so it lists every rewrite and stale mark that
 * returned before it (#7431). The in-place rebuild's last scans, from the first, rest on it.
 */
class ElasticsearchSnapshotPendingTest {
    /** A store over the container at [refresh], the store's default (`none`) when null. */
    private fun store(context: String, refresh: String? = null): SnapshotStore {
        val options = refresh?.let { mapOf(ElasticsearchStoreProvider.REFRESH.key to it) } ?: emptyMap()
        return (ElasticsearchStoreProvider().open(ElasticsearchFixture.config(options = options)) as ElasticsearchStore)
            .snapshots(context)
    }

    private fun snapshot(type: AggregateType, id: String, version: Int, revision: Int, epoch: Int = revision) =
        SnapshotRecord(
            ref = type.ref("tenant", id),
            version = version,
            schemaFingerprint = "f",
            state = """{"id":"$id"}""",
            scope = Scope.NONE,
            firstEventTime = 1,
            lastEventTime = 1,
            stateRevision = revision,
            epoch = epoch,
            appendId = "append-$version",
        )

    @Test
    fun `a rewrite that returned is pending for another epoch at the next scan from the first`(): Unit =
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val store = store(context)
            val rebuilds = store.rebuilds
            rebuilds.prepare(type)
            val claimed = SnapshotTable(3, epoch = 3, fill = SnapshotFill.SUBSCRIPTION)
            rebuilds.replace(type, null, claimed).assert().isTrue()
            val ids = (0 until 5).map { "a$it" }
            ids.forEach { store.save(snapshot(type, it, 2, revision = 3, epoch = 3)) }
            rebuilds.pending(type, 3, limit = 10).assert().isEmpty()
            // A node of epoch 2 writes a newer version over epoch 3; the claimant at epoch 3 scans at once.
            ids.forEach { id ->
                store.save(snapshot(type, id, 3, revision = 3, epoch = 2))
                    .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
                rebuilds.pending(type, 3, limit = 10).map { it.ref.id }.assert().contains(id)
            }
        }

    @Test
    fun `a stale mark a refused save left is pending at the next scan from the first`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val store = store(context)
        val rebuilds = store.rebuilds
        rebuilds.prepare(type)
        rebuilds.replace(type, null, SnapshotTable(3, epoch = 3, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        val ids = (0 until 5).map { "b$it" }
        ids.forEach { store.save(snapshot(type, it, 2, revision = 3, epoch = 3)) }
        rebuilds.pending(type, 3, limit = 10).assert().isEmpty()
        // An older node's save of a newer version at revision 2 is refused over revision 3, and marks it stale.
        ids.forEach { id ->
            store.save(snapshot(type, id, 5, revision = 2, epoch = 2))
                .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
            rebuilds.pending(type, 3, limit = 10).map { it.ref.id }.assert().contains(id)
        }
    }

    @Test
    fun `a scan from the first refreshes whatever the reader's refresh, for a writer at none`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        // A rolling upgrade that raised the revision and set wait-for with it: the old node writes at none.
        val writer = store(context)
        val claimant = store(context, refresh = "wait-for")
        claimant.rebuilds.prepare(type)
        claimant.rebuilds.replace(type, null, SnapshotTable(3, epoch = 3, fill = SnapshotFill.SUBSCRIPTION))
            .assert().isTrue()
        claimant.save(snapshot(type, "w0", 2, revision = 3, epoch = 3)).written.assert().isTrue()
        claimant.rebuilds.pending(type, 3, limit = 10).assert().isEmpty()
        writer.save(snapshot(type, "w0", 3, revision = 3, epoch = 2))
            .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        claimant.rebuilds.pending(type, 3, limit = 10).map { it.ref.id }.assert().containsExactly("w0")
    }

    @Test
    fun `a refresh the account is not granted fails naming the index and the privilege`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val client = ElasticsearchAsyncClient(Unrefreshable(ElasticsearchFixture.client._transport()))
        val store = ElasticsearchSnapshotStore(client, ElasticsearchFixture.names, context)
        store.save(snapshot(type, "c0", 2, revision = 3, epoch = 3)).written.assert().isTrue()
        val refused = assertThrows<StorageRefusedException> { runBlocking { store.pending(type, 3, limit = 10) } }
        refused.message.assert().contains("wow_snapshot__${context}__aggregate").contains("maintenance")
        // A page after a ref refreshes nothing: what the scan's first page made searchable is read.
        store.pending(type, 3, type.ref("tenant", "c0"), limit = 10).assert().isEmpty()
    }

    @Test
    fun `a scan from the first of an index deleted under the store finds the table removed`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val store = store(context)
        val rebuilds = store.rebuilds
        rebuilds.prepare(type)
        rebuilds.replace(type, null, SnapshotTable(3, epoch = 3, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        store.save(snapshot(type, "e0", 2, revision = 3, epoch = 3)).written.assert().isTrue()
        val index = ElasticsearchFixture.names.snapshots(context, "aggregate")
        ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index)) }.await()
        // The refresh misses the index, as the search would: the table is found removed, and nothing is pending.
        rebuilds.pending(type, 3, limit = 10).assert().isEmpty()
        checkNotNull(rebuilds.table(type)).removed.assert().isTrue()
    }

    /** [delegate], refusing every refresh as Elasticsearch refuses one to an account without the privilege. */
    private class Unrefreshable(private val delegate: ElasticsearchTransport) : ElasticsearchTransport {
        override fun <RequestT, ResponseT, ErrorT> performRequest(
            request: RequestT,
            endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
            options: TransportOptions?,
        ): ResponseT = delegate.performRequest(request, endpoint, options)

        override fun <RequestT, ResponseT, ErrorT> performRequestAsync(
            request: RequestT,
            endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
            options: TransportOptions?,
        ): CompletableFuture<ResponseT> = if (request is RefreshRequest) {
            val error = ErrorResponse.of { response ->
                response.status(FORBIDDEN).error {
                    it.type("security_exception").reason("action [indices:admin/refresh] is unauthorized")
                }
            }
            CompletableFuture.failedFuture(ElasticsearchException(endpoint.id(), error))
        } else {
            delegate.performRequestAsync(request, endpoint, options)
        }

        override fun jsonpMapper(): JsonpMapper = delegate.jsonpMapper()

        override fun options(): TransportOptions = delegate.options()

        /** The fixture's client stays open for the other tests. */
        override fun close() = Unit
    }

    private companion object {
        const val FORBIDDEN = 403
    }
}
