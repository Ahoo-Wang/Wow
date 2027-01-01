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

package me.ahoo.wow.elasticsearch

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.transport.rest5_client.Rest5ClientOptions
import co.elastic.clients.transport.rest5_client.low_level.HttpAsyncResponseConsumerFactory.BasicAsyncResponseConsumerFactory
import co.elastic.clients.transport.rest5_client.low_level.RequestOptions
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSink
import me.ahoo.wow.elasticsearch.query.ElasticsearchPagedRewrite
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.util.Random

/**
 * Integration tests proving byte-bounded `_bulk` batching and adaptive paged rewrite shrinking against real
 * Elasticsearch 9.5 (#10754):
 * - Batches totaling >100 MB (above Elasticsearch's default `http.max_content_length`) succeed cleanly without
 *   HTTP 413 or `StorageUnavailableException` for both [ElasticsearchSnapshotStore.saveAll] and
 *   [ElasticsearchEventSink.write].
 * - [ElasticsearchEventSink.stampAll] and [ElasticsearchPagedRewrite.rewrite] succeed across byte-bounded bulk chunks
 *   and shrunk search pages when responses exceed the client's buffer limit.
 */
class ElasticsearchLargeBulkTest {
    @Test
    fun `snapshot saveAll over 100 MB succeeds cleanly via default byte-bounded bulk chunks (#10754)`(): Unit =
        withQuietHttpClient {
            runBlocking {
                val context = ElasticsearchFixture.newContext()
                val type = AggregateType(context, "large_snapshot")
                val store = ElasticsearchSnapshotStore(
                    ElasticsearchFixture.client,
                    ElasticsearchFixture.names,
                    context,
                    ddl = Ddl.AUTO,
                    refresh = Refresh.False,
                )
                val stateJson = """{"blob":"$incompressibleTwoMiB"}"""
                val snapshots = (1..OVER_100MB_COUNT).map { i ->
                    SnapshotRecord.of(
                        ref = type.ref("tenant", "s-$i"),
                        version = 1,
                        schemaFingerprint = "fp",
                        state = stateJson,
                        firstEventTime = 1L,
                        lastEventTime = 1L,
                        appendId = "append-1",
                    )
                }

                val outcomes = store.saveAll(snapshots)
                outcomes.assert().hasSize(OVER_100MB_COUNT).containsOnly(SnapshotSaveOutcome.Written)
                store.load(type.ref("tenant", "s-1"))?.version.assert().isEqualTo(1)
                store.load(type.ref("tenant", "s-$OVER_100MB_COUNT"))?.version.assert().isEqualTo(1)
            }
        }

    @Test
    fun `event sink write over 100 MB succeeds cleanly via default byte-bounded bulk chunks (#10754)`(): Unit =
        withQuietHttpClient {
            runBlocking {
                val context = ElasticsearchFixture.newContext()
                val type = AggregateType(context, "large_event")
                val sink = ElasticsearchEventSink(
                    ElasticsearchFixture.client,
                    ElasticsearchFixture.names,
                    type,
                    Ddl.AUTO,
                    refresh = null,
                )
                val bodyNode = WowJson.mapper.readTree("""{"blob":"$incompressibleTwoMiB"}""")
                val records = (1..OVER_100MB_COUNT).map { i ->
                    StateEventRecord.of(
                        ref = type.ref("tenant", "e-$i"),
                        version = 1,
                        commandId = "cmd-$i",
                        requestId = "req-$i",
                        commandType = "$context.large_event.Record",
                        commitTime = 1_000L + i,
                        events = listOf(StateEventPayload.of("$context.large_event.Recorded", 1, bodyNode)),
                        appendId = "append-1",
                    )
                }

                sink.write(records)

                ElasticsearchFixture.client.indices().refresh { it.index(sink.index) }.await()
                ElasticsearchFixture.client.count { it.index(sink.index) }.await().count()
                    .assert().isEqualTo(OVER_100MB_COUNT.toLong())
            }
        }

    @Test
    fun `event sink stampAll and paged rewrite succeed with small maxBulkBytes and tight response buffer (#10754)`():
        Unit = withQuietHttpClient {
        runBlocking {
            val context = ElasticsearchFixture.newContext()
            val type = AggregateType(context, "chunked_stamp")
            val ref = type.ref("tenant", "o-1")
            val sink = ElasticsearchEventSink(
                ElasticsearchFixture.client,
                ElasticsearchFixture.names,
                type,
                Ddl.AUTO,
                refresh = Refresh.True,
                maxBulkBytes = SMALL_BULK_BYTES,
            )
            val mediumBody = WowJson.mapper.readTree("""{"note":"${"m".repeat(MEDIUM_DOC_BYTES)}"}""")
            val initialAccess = AccessValues.ofStream(mapOf("department" to "sales"), Scope("alice"))
            val updatedAccess = AccessValues.ofStream(mapOf("department" to "eng"), Scope("alice"))
            sink.write(
                (1..MEDIUM_COUNT).map { version ->
                    StateEventRecord.of(
                        ref = ref,
                        version = version,
                        commandId = "c-$version",
                        requestId = "r-$version",
                        commandType = "$context.chunked_stamp.Edit",
                        commitTime = 1_000L + version,
                        events = listOf(StateEventPayload.of("$context.chunked_stamp.Edited", 1, mediumBody)),
                        scope = Scope("alice"),
                        access = initialAccess,
                        accessVersion = version,
                        appendId = "append-$version",
                    )
                },
            )

            // Stamp all 20 documents with a small maxBulkBytes so stamp writes split across multiple _bulk requests.
            val next = MEDIUM_COUNT + 1
            sink.stampAll(listOf(AccessStamp(ref, updatedAccess, asOf = next, epoch = 1, from = 1, until = next)))
                .assert().isEqualTo(MEDIUM_COUNT)

            val sample = ElasticsearchFixture.client.get(
                { it.index(sink.index).id(ElasticsearchNames.streamId(ref, 1)).realtime(true) },
                ObjectNode::class.java,
            ).await()
            sample.source()?.path("access")?.path("department")?.stringValue().assert().isEqualTo("eng")

            // Tight response buffer forces ContentTooLongException page shrinking; small maxBulkBytes forces chunking.
            val tightOptions = RequestOptions.DEFAULT.toBuilder()
                .setHttpAsyncResponseConsumerFactory(BasicAsyncResponseConsumerFactory(TIGHT_RESPONSE_BUFFER))
                .build()
            val tightClient = ElasticsearchFixture.client.withTransportOptions(Rest5ClientOptions(tightOptions, false))
            val rewriteResult = ElasticsearchPagedRewrite(
                client = tightClient,
                rewriteRate = -1,
                pageSize = MEDIUM_COUNT,
                maxBulkBytes = SMALL_BULK_BYTES,
            ).rewrite(sink.index)

            rewriteResult.completed.assert().isTrue()
            rewriteResult.updated.assert().isEqualTo(MEDIUM_COUNT.toLong())
            rewriteResult.refusedCount.assert().isZero()
        }
    }

    @Test
    fun `oversized single document exceeding http max_content_length fails with StorageRefusedException (#10754)`():
        Unit = withQuietHttpClient {
        WowContainers.newElasticsearch().withEnv("http.max_content_length", "1mb").use { container ->
            container.start()
            Rest5Client.builder(HttpHost.create("http://" + container.httpHostAddress)).build().use { restClient ->
                val client = ElasticsearchStore.client(restClient)
                val context = ElasticsearchFixture.newContext()
                runBlocking {
                    verifyOversizedSnapshotRefused(client, context)
                    verifyOversizedEventRefused(client, context)
                }
            }
        }
    }

    private suspend fun verifyOversizedSnapshotRefused(
        client: ElasticsearchAsyncClient,
        context: String,
    ) {
        val type = AggregateType(context, "capped_snapshot")
        val store = ElasticsearchSnapshotStore(
            client,
            ElasticsearchFixture.names,
            context,
            ddl = Ddl.AUTO,
            refresh = Refresh.False,
            maxBulkBytes = CAPPED_BULK_BYTES,
        )
        fun snap(id: String, state: String) = SnapshotRecord.of(
            ref = type.ref("tenant", id),
            version = 1,
            schemaFingerprint = "fp",
            state = state,
            firstEventTime = 1L,
            lastEventTime = 1L,
            appendId = "append-1",
        )
        val small1 = snap("s-1", """{"ok":true}""")
        val huge = snap("s-huge", """{"blob":"$incompressibleTwoMiB"}""")
        val small2 = snap("s-2", """{"ok":true}""")

        assertThrownBy<StorageRefusedException> { runBlocking { store.saveAll(listOf(small1, huge, small2)) } }
            .isNotInstanceOf(StorageUnavailableException::class.java)
        assertThrownBy<StorageRefusedException> { runBlocking { store.save(huge) } }
            .isNotInstanceOf(StorageUnavailableException::class.java)
        store.save(small2).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(small1.ref)?.version.assert().isEqualTo(1)
        store.load(small2.ref)?.version.assert().isEqualTo(1)
        store.load(huge.ref).assert().isNull()
    }

    private suspend fun verifyOversizedEventRefused(
        client: ElasticsearchAsyncClient,
        context: String,
    ) {
        val type = AggregateType(context, "capped_event")
        val sink = ElasticsearchEventSink(
            client,
            ElasticsearchFixture.names,
            type,
            Ddl.AUTO,
            refresh = null,
            maxBulkBytes = CAPPED_BULK_BYTES,
        )
        fun rec(id: String, body: String) = StateEventRecord.of(
            ref = type.ref("tenant", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "$context.capped_event.Record",
            commitTime = 1_000L,
            events = listOf(StateEventPayload.of("$context.capped_event.Recorded", 1, WowJson.mapper.readTree(body))),
            appendId = "append-1",
        )
        val small1 = rec("e-1", """{"ok":true}""")
        val huge = rec("e-huge", """{"blob":"$incompressibleTwoMiB"}""")
        val small2 = rec("e-2", """{"ok":true}""")

        assertThrownBy<StorageRefusedException> { runBlocking { sink.write(listOf(small1, huge, small2)) } }
            .isNotInstanceOf(StorageUnavailableException::class.java)
        sink.write(listOf(small2))
        client.indices().refresh { it.index(sink.index) }.await()
        client.count { it.index(sink.index) }.await().count().assert().isEqualTo(2L)
    }

    /** Suppresses HttpClient 5 wire hex-dump DEBUG logging while sending >100 MB payloads. */
    private inline fun withQuietHttpClient(block: () -> Unit) {
        val hcLogger = LoggerFactory.getLogger("org.apache.hc") as Logger
        val previous = hcLogger.level
        hcLogger.level = Level.WARN
        try {
            block()
        } finally {
            hcLogger.level = previous
        }
    }

    private companion object {
        const val TWO_MIB = 2 * 1024 * 1024

        /** 55 x 2 MiB = ~110 MiB > Elasticsearch's default 100 MB http.max_content_length. */
        const val OVER_100MB_COUNT = 55
        const val MEDIUM_COUNT = 20
        const val MEDIUM_DOC_BYTES = 4_096
        const val SMALL_BULK_BYTES = 10 * 1024
        const val CAPPED_BULK_BYTES = 256 * 1024

        /** Too small to hold all 20 4 KiB documents (~85 KiB), forcing page shrinking from 20 -> 2. */
        const val TIGHT_RESPONSE_BUFFER = 32 * 1024

        val incompressibleTwoMiB: String by lazy {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val random = Random(42L)
            val chars = CharArray(TWO_MIB) { alphabet[random.nextInt(alphabet.length)] }
            String(chars)
        }
    }
}
