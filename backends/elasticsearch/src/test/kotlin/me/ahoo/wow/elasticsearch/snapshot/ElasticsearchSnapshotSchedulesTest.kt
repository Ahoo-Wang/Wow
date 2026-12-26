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
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.UnknownStoredValues
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture

/**
 * [ElasticsearchSnapshotDocuments.snapshot] and [ElasticsearchSnapshotStore] isolate unreadable 10.1 schedule rules
 * and misfire values, and schedules of another layout than the array of `{key, rule}`, per document: [load] returns
 * null so the caller falls back to event log replay, [loadAll] skips only the unreadable document without poisoning
 * readable 10.0 snapshots in the same batch, and WARN logs never leak raw rule text.
 */
class ElasticsearchSnapshotSchedulesTest {
    private val order = AggregateType("shop", "order")

    private fun documentWithSchedules(id: String, schedulesJson: String): ObjectNode {
        val snapshot = SnapshotRecord(
            ref = order.ref("t", id),
            version = 2,
            schemaFingerprint = "fp",
            state = """{"id":"$id"}""",
            firstEventTime = 10L,
            lastEventTime = 20L,
        )
        return ElasticsearchSnapshotDocuments.document(snapshot).apply {
            set(ElasticsearchSnapshotDocuments.SCHEDULES, WowJson.mapper.readTree(schedulesJson))
        }
    }

    @Test
    fun `snapshot returns null on unknown schedule rule subtype, unknown misfire, and malformed rule without leaking text`() {
        val secret = "es-snap-secret-554"
        val unknownType = documentWithSchedules(
            "o-1",
            """[{"key":"remind","rule":{"type":"es_future_rule_101","secret":"$secret"}}]""",
        )
        val unknownMisfire = documentWithSchedules(
            "o-2",
            """[{"key":"remind","rule":{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"es_future_misfire_101"}}]""",
        )
        val malformed = documentWithSchedules(
            "o-3",
            """[{"key":"remind","rule":{"type":"at","epochMillis":"$secret"}}]""",
        )

        val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            ElasticsearchSnapshotDocuments.snapshot(order, unknownType).assert().isNull()
            ElasticsearchSnapshotDocuments.unknown.seen.assert().contains("schedules.type=es_future_rule_101")

            ElasticsearchSnapshotDocuments.snapshot(order, unknownMisfire).assert().isNull()
            ElasticsearchSnapshotDocuments.unknown.seen.assert().contains("schedules.misfire=es_future_misfire_101")

            ElasticsearchSnapshotDocuments.snapshot(order, malformed).assert().isNull()
            // The path is the rule's own: neither the entry's place in the array nor the `rule` it is in.
            ElasticsearchSnapshotDocuments.unknown.seen
                .filter { it.startsWith("schedules.rule.") || it.startsWith("schedules.0") }.assert().isEmpty()

            appender.list.forEach { event ->
                event.formattedMessage.contains(secret).assert().isFalse()
            }
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `schedules of another layout are unreadable and never read as none (#10752)`() {
        val secret = "es-snap-layout-secret-101"
        val rule = """{"type":"at","epochMillis":5000}"""
        val unreadable = mapOf(
            // The object of rules by key a release candidate stored, empty or not.
            """{"$secret":$rule}""" to "schedules=OBJECT, not an array",
            "{}" to "schedules=OBJECT, not an array",
            """"$secret"""" to "schedules=STRING, not an array",
            "null" to "schedules=NULL, not an array",
            """["$secret"]""" to "schedules.key=MISSING, not a string",
            """[{"rule":$rule}]""" to "schedules.key=MISSING, not a string",
            """[{"key":7,"rule":$rule}]""" to "schedules.key=NUMBER, not a string",
            """[{"key":"$secret"}]""" to "schedules.rule=MISSING, not an object",
            """[{"key":"pay","rule":null}]""" to "schedules.rule=NULL, not an object",
            """[{"key":"pay","rule":$rule},{"key":"ship","rule":"$secret"}]""" to
                "schedules.rule=STRING, not an object",
        )
        val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            repeat(2) {
                unreadable.forEach { (schedules, warned) ->
                    ElasticsearchSnapshotDocuments.snapshot(order, documentWithSchedules("o-1", schedules)).assert()
                        .describedAs(schedules).isNull()
                    ElasticsearchSnapshotDocuments.unknown.seen.assert().contains(warned)
                }
            }
            val messages = appender.list.map { it.formattedMessage }
            messages.assert().doesNotHaveDuplicates()
            messages.filter { secret in it }.assert().isEmpty()
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `a document without the field holds no schedules`() {
        val document = documentWithSchedules("o-1", "[]")
        document.remove(ElasticsearchSnapshotDocuments.SCHEDULES)
        checkNotNull(ElasticsearchSnapshotDocuments.snapshot(order, document)).schedules.assert().isEmpty()
        // One a source filter left out is absent of the record too, not an empty map.
        ElasticsearchSnapshotDocuments.record(document).has("schedules").assert().isFalse()
    }

    @Test
    fun `a record shows the object a release candidate stored as it is`() {
        val stored = """{"remind":{"type":"at","epochMillis":5000}}"""
        ElasticsearchSnapshotDocuments.record(documentWithSchedules("o-1", stored)).path("schedules").toString()
            .assert().isEqualTo(stored)
    }

    @Test
    fun `load and loadAll isolate a single unreadable 10_1 snapshot document and return all readable 10_0 snapshots`(): Unit =
        runBlocking {
            val good1 = order.ref("t", "o-1")
            val bad = order.ref("t", "o-bad")
            val good2 = order.ref("t", "o-2")
            val docsById = mapOf(
                ElasticsearchNames.documentId(good1) to documentWithSchedules(
                    "o-1",
                    """[{"key":"pay","rule":{"type":"at","epochMillis":5000}}]""",
                ),
                ElasticsearchNames.documentId(bad) to documentWithSchedules(
                    "o-bad",
                    """[{"key":"pay","rule":{"type":"at","epochMillis":5000}},{"key":"later","rule":{"type":"es_batch_future_101"}}]""",
                ),
                ElasticsearchNames.documentId(good2) to documentWithSchedules("o-2", "[]"),
            )

            val indices = mockk<ElasticsearchIndicesAsyncClient> {
                every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
                    mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
                )
            }
            val client = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns indices
                every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<GetRequest>()
                    val doc = docsById[req.id()]
                    val response = mockk<GetResponse<ObjectNode>> {
                        every { found() } returns (doc != null)
                        every { source() } returns doc
                        every { seqNo() } returns 1L
                        every { primaryTerm() } returns 1L
                    }
                    CompletableFuture.completedFuture(response)
                }
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<MgetRequest>()
                    val items = req.ids().map { id ->
                        val doc = docsById[id]
                        MultiGetResponseItem.of<ObjectNode> { item ->
                            item.result { res ->
                                res.index(req.index()).id(id).found(doc != null)
                                doc?.let { res.source(it).seqNo(1L).primaryTerm(1L) }
                                res
                            }
                        }
                    }
                    CompletableFuture.completedFuture(MgetResponse.of<ObjectNode> { it.docs(items) })
                }
            }
            val store = ElasticsearchSnapshotStore(client, ElasticsearchNames(), "shop", ddl = Ddl.NONE)

            store.load(bad).assert().isNull()

            val loaded = store.loadAll(listOf(good1, bad, good2))
            loaded.keys.assert().containsExactly(good1, good2)
            loaded.getValue(good1).schedules.assert().isEqualTo(mapOf("pay" to ScheduleRule.At(5000)))
            loaded.getValue(good2).schedules.assert().isEmpty()
            ElasticsearchSnapshotDocuments.unknown.seen.assert().contains("schedules.type=es_batch_future_101")
        }

    @Test
    fun `unreadableSchedule formats empty, property, and indexed paths for enum, non-enum, and null targets`() {
        val emptyPathEnum = InvalidFormatException.from(null, "bad enum", "FUTURE_POLICY", Misfire::class.java)
        ElasticsearchSnapshotDocuments.unreadableSchedule(emptyPathEnum).assert()
            .isEqualTo("schedules" to "FUTURE_POLICY")

        val namedPathNonEnum = InvalidFormatException.from(null, "bad long", "secret-val", Long::class.java).apply {
            prependPath(Any(), "epochMillis")
        }
        ElasticsearchSnapshotDocuments.unreadableSchedule(namedPathNonEnum).assert()
            .isEqualTo("schedules.epochMillis" to "InvalidFormatException")

        val indexedPathNullTarget = InvalidFormatException.from(null, "bad item", "secret-item", null).apply {
            prependPath(listOf<Any>(), 0)
        }
        ElasticsearchSnapshotDocuments.unreadableSchedule(indexedPathNullTarget).assert()
            .isEqualTo("schedules.0" to "InvalidFormatException")
    }
}
