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

package me.ahoo.wow.client

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.read.aggregate
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.TenantQueryApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.net.http.HttpHeaders
import kotlin.time.Duration.Companion.milliseconds

/** HTTP query client & routed query API freshness observation (`Wow-Freshness` -> [FreshnessListener]). */
class HttpQueryFreshnessTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val mailBox = AggregateType("mail", "box")
    private val localOrder = AggregateType("shop", "order")
    private val dataset = DatasetName.of("mail", "inbox")
    private val caller = Caller.of(tenantId = "t1")

    private val client by lazy {
        WowClient.service(
            "reader-service",
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        )
    }

    private fun snapshotMap(id: String) = mapOf(
        "tenantId" to "t1",
        "aggregateId" to id,
        "version" to 1,
        "deleted" to false,
        "firstEventTime" to 1,
        "lastEventTime" to 2,
        "state" to mapOf("items" to 1),
    )

    private fun jsonReply(value: Any, freshness: String? = null, status: Int = 200): Reply = Reply(
        status = status,
        headers = buildMap {
            put("Content-Type", "application/json")
            freshness?.let { put(WowHeaders.FRESHNESS, it) }
        },
        body = WowJson.mapper.writeValueAsBytes(value),
    )

    private fun eventRow(id: String): String =
        "event: row\nid: p-$id\ndata: ${WowJson.mapper.writeValueAsString(snapshotMap(id))}\n\n"

    private val resumableEnd = "event: end\ndata: {\"reason\":\"hold-expired\",\"resumable\":true}\n\n"
    private val completeEnd = "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n"

    private fun problemReply(status: Int, code: String, freshness: String? = null): Reply = Reply(
        status = status,
        headers = buildMap {
            put("Content-Type", "application/problem+json")
            freshness?.let { put(WowHeaders.FRESHNESS, it) }
        },
        body = WowJson.mapper.writeValueAsBytes(
            mapOf("type" to "urn:wow:error:$code", "title" to "Error", "status" to status, "code" to code),
        ),
    )

    @Test
    fun `all six whole-answer HTTP query operations should deliver Wow-Freshness including single 404`(): Unit =
        runBlocking {
            val seen = mutableListOf<ReadFreshness>()
            val boxes = client.queries.of(caller).observing { seen += it }.snapshots(mailBox)

            peer.reply(jsonReply(snapshotMap("b-1"), "current"))
            boxes.single(SingleQuery(MatchAllFilter))!!.ref.id.assert().isEqualTo("b-1")

            peer.reply(problemReply(404, FrameworkCodes.QUERY_NOT_FOUND, "rebuilding"))
            boxes.single(SingleQuery(MatchAllFilter)).assert().isNull()

            peer.reply(jsonReply(mapOf("list" to listOf(snapshotMap("b-1")), "limited" to false), "behind"))
            boxes.list(ListQuery(MatchAllFilter)).toList().size.assert().isEqualTo(1)

            peer.reply(jsonReply(mapOf("total" to 1, "list" to listOf(snapshotMap("b-1")), "exact" to true), "unknown"))
            boxes.paged(PagedQuery(MatchAllFilter, pagination = Pagination.of(1, 10))).total.assert().isEqualTo(1L)

            peer.reply(jsonReply(mapOf("list" to listOf(snapshotMap("b-1")), "nextCursor" to null), "current"))
            boxes.cursor(CursorQuery(MatchAllFilter)).list.size.assert().isEqualTo(1)

            peer.reply(jsonReply(mapOf("count" to 3, "exact" to true), "rebuilding"))
            boxes.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(3L)

            peer.reply(jsonReply(mapOf("rows" to listOf(mapOf("total" to 2))), "behind"))
            boxes.aggregate<ObjectNode>(AggregationQuery(metrics = listOf(AggregationMetric.Count("total"))))
                .toList().size.assert().isEqualTo(1)

            seen.assert().containsExactly(
                ReadFreshness.CURRENT,
                ReadFreshness.REBUILDING,
                ReadFreshness.BEHIND,
                ReadFreshness.UNKNOWN,
                ReadFreshness.CURRENT,
                ReadFreshness.REBUILDING,
                ReadFreshness.BEHIND,
            )
        }

    @Test
    fun `resumable HTTP stream should notify once strictly before first row using the opening response`(): Unit =
        runBlocking {
            val timeline = mutableListOf<String>()
            peer.reply(
                Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to "behind"),
                    chunks = listOf(eventRow("b-1"), resumableEnd),
                ),
                Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to "current"),
                    chunks = listOf(eventRow("b-2"), completeEnd),
                ),
            )
            client.queries.of(caller).observing { timeline += "freshness:${it.wire}" }
                .snapshots(mailBox)
                .stream(ListQuery(MatchAllFilter))
                .collect { timeline += "row:${it.row.ref.id}" }
            timeline.assert().containsExactly("freshness:behind", "row:b-1", "row:b-2")
        }

    @Test
    fun `HTTP stream should notify on empty stream, never notify on malformed first row, and cancel if listener throws`(): Unit =
        runBlocking {
            val seen = mutableListOf<ReadFreshness>()
            peer.reply(
                Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to "rebuilding"),
                    chunks = listOf(completeEnd),
                ),
            )
            client.queries.of(caller).observing { seen += it }
                .snapshots(mailBox)
                .stream(ListQuery(MatchAllFilter))
                .toList().assert().isEmpty()
            seen.assert().containsExactly(ReadFreshness.REBUILDING)

            // Malformed first row fails before notifying.
            val failedSeen = mutableListOf<ReadFreshness>()
            peer.reply(
                Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to "current"),
                    chunks = listOf("event: row\nid: p-1\ndata: {not-json\n\n", completeEnd),
                ),
            )
            assertThrows<WowProblemException> {
                client.queries.of(caller).observing { failedSeen += it }
                    .snapshots(mailBox)
                    .stream(ListQuery(MatchAllFilter))
                    .toList()
            }
            failedSeen.assert().isEmpty()

            // Throwing listener propagates and aborts stream collection cleanly.
            peer.reply(
                Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to "current"),
                    chunks = listOf(eventRow("b-1"), eventRow("b-2"), completeEnd),
                ),
            )
            val boom = assertThrows<IllegalStateException> {
                client.queries.of(caller).observing { error("stop stream") }
                    .snapshots(mailBox)
                    .stream(ListQuery(MatchAllFilter))
                    .toList()
            }
            boom.message.assert().isEqualTo("stop stream")
        }

    @Test
    fun `repeated Wow-Freshness headers should fail closed to UNKNOWN`() {
        val headers = HttpHeaders.of(
            mapOf(WowHeaders.FRESHNESS to listOf("current", "behind")),
        ) { _, _ -> true }
        freshnessOf(headers).assert().isEqualTo(ReadFreshness.UNKNOWN)
    }

    @Test
    fun `missing or unrecognized Wow-Freshness should fail closed to UNKNOWN, and composition should preserve order`(): Unit =
        runBlocking {
            val order = mutableListOf<String>()
            val queries = client.queries.of(caller)
                .observing { order += "a:${it.wire}" }
                .observing { order += "b:${it.wire}" }

            peer.reply(jsonReply(mapOf("count" to 1, "exact" to true), freshness = null))
            queries.snapshots(mailBox).count(CountQuery(MatchAllFilter))

            peer.reply(jsonReply(mapOf("count" to 2, "exact" to true), freshness = "stale-custom"))
            queries.snapshots(mailBox).dynamic<ObjectNode>().count(CountQuery(MatchAllFilter))

            peer.reply(jsonReply(mapOf("count" to 3, "exact" to true), freshness = "  current  "))
            queries.datasets<ObjectNode>(dataset).count(CountQuery(MatchAllFilter))

            peer.reply(jsonReply(mapOf("count" to 4, "exact" to true), freshness = "behind"))
            queries.events(mailBox).count(CountQuery(MatchAllFilter))

            order.assert().containsExactly(
                "a:unknown",
                "b:unknown",
                "a:unknown",
                "b:unknown",
                "a:current",
                "b:current",
                "a:behind",
                "b:behind",
            )
        }

    @Test
    fun `failing HTTP queries should not invoke FreshnessListener`(): Unit = runBlocking {
        val seen = mutableListOf<ReadFreshness>()
        val boxes = client.queries.of(caller).observing { seen += it }.snapshots(mailBox)

        // Non-QUERY_NOT_FOUND 404 (e.g. route/dataset missing) must throw without notifying.
        peer.reply(
            Reply(
                status = 404,
                headers = mapOf(
                    "Content-Type" to "application/problem+json",
                    WowHeaders.FRESHNESS to "current",
                ),
                body = WowJson.mapper.writeValueAsBytes(
                    mapOf(
                        "type" to "urn:wow:error:wow.dataset.not-found",
                        "title" to "Not Found",
                        "status" to 404,
                        "code" to "wow.dataset.not-found",
                    ),
                ),
            ),
        )
        assertThrows<WowProblemException> { boxes.single(SingleQuery(MatchAllFilter)) }

        // 400 validation problem must throw without notifying.
        peer.reply(
            Reply(
                status = 400,
                headers = mapOf(
                    "Content-Type" to "application/problem+json",
                    WowHeaders.FRESHNESS to "current",
                ),
                body = WowJson.mapper.writeValueAsBytes(
                    mapOf(
                        "type" to "urn:wow:error:wow.query.invalid",
                        "title" to "Bad Request",
                        "status" to 400,
                        "code" to "wow.query.invalid",
                    ),
                ),
            ),
        )
        assertThrows<WowProblemException> { boxes.count(CountQuery(MatchAllFilter)) }

        // Limited default list exceeds budget and must throw without notifying.
        peer.reply(jsonReply(mapOf("list" to listOf(snapshotMap("b-1")), "limited" to true), "current"))
        assertThrows<WowProblemException> { boxes.list(ListQuery(MatchAllFilter)).toList() }

        seen.assert().isEmpty()
    }

    private fun routedFixture(): Triple<RoutedQueryApi, MutableList<FreshnessListener>, TrustedQueries> {
        val localObserved = mutableListOf<FreshnessListener>()
        val localQueries = mockk<Queries>()
        val localObservedQueries = mockk<Queries>()
        every { localQueries.observing(any()) } answers {
            localObserved += firstArg<FreshnessListener>()
            localObservedQueries
        }
        every { localObservedQueries.observing(any()) } returns localObservedQueries
        every { localObservedQueries.events(localOrder) } returns mockk()

        val localTrusted = mockk<TrustedQueries>()
        val localObservedTrusted = mockk<TrustedQueries>()
        every { localTrusted.observing(any()) } answers {
            localObserved += firstArg<FreshnessListener>()
            localObservedTrusted
        }

        val localPinned = mockk<SubscriptionQueries>()
        val localPinnedObserved = mockk<SubscriptionQueries>()
        every { localPinned.observing(any()) } answers {
            localObserved += firstArg<FreshnessListener>()
            localPinnedObserved
        }
        every { localPinnedObserved.observing(any()) } returns localPinnedObserved
        every { localPinned.revealed() } returns localPinned
        every { localPinnedObserved.revealed() } returns localPinnedObserved
        every { localPinnedObserved.trusted() } returns localObservedTrusted

        val localApi = mockk<TenantQueryApi> {
            every { of(caller) } returns localQueries
            every { of(caller, any<TargetScope>()) } returns localQueries
            every { of(caller, any(), any()) } returns localQueries
            every { trusted() } returns localTrusted
            every { tenant("t1") } returns localPinned
        }
        val peers = PeerClients(
            modes = mapOf("mail" to PeerMode.SERVICE),
            local = setOf("shop"),
            contracts = setOf("mail"),
            service = lazy { client },
            user = lazy { client },
            defaultMode = PeerMode.SERVICE,
            serviceName = "shop-service",
        )
        return Triple(RoutedQueryApi(localApi, peers, emptySet()) { false }, localObserved, localObservedTrusted)
    }

    @Test
    fun `RoutedQueryApi should forward observing across both local and peer queries and tenant-scoped views`(): Unit =
        runBlocking {
            val (routed, localObserved, localObservedTrusted) = routedFixture()
            val seen = mutableListOf<ReadFreshness>()
            val listener = FreshnessListener { seen += it }

            val scoped = routed.of(caller).observing(listener)
            peer.reply(jsonReply(mapOf("count" to 5, "exact" to true), "behind"))
            scoped.snapshots(mailBox).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(5L)
            peer.reply(jsonReply(mapOf("count" to 6, "exact" to true), "rebuilding"))
            scoped.datasets<ObjectNode>(dataset)
                .count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(6L)
            localObserved.size.assert().isEqualTo(1)
            localObserved.first().assert().isSameAs(listener)

            val tenantScoped = routed.tenant("t1").observing(listener)
            peer.reply(jsonReply(mapOf("count" to 7, "exact" to true), "current"))
            tenantScoped.snapshots(mailBox).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(7L)
            tenantScoped.trusted().assert().isSameAs(localObservedTrusted)
            peer.reply(jsonReply(mapOf("count" to 8, "exact" to true), "unknown"))
            tenantScoped.revealed().events(mailBox).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(8L)
            scoped.events(localOrder)

            // Two-listener composition on Routed and TenantRouted peer paths preserves registration order.
            val composed = mutableListOf<String>()
            val a = FreshnessListener { composed += "a:${it.wire}" }
            val b = FreshnessListener { composed += "b:${it.wire}" }
            peer.reply(jsonReply(mapOf("count" to 9, "exact" to true), "behind"))
            routed.of(caller).observing(a).observing(b).snapshots(mailBox).count(CountQuery(MatchAllFilter))
            peer.reply(jsonReply(mapOf("count" to 10, "exact" to true), "rebuilding"))
            routed.tenant("t1").observing(a).observing(b).snapshots(mailBox).count(CountQuery(MatchAllFilter))
            composed.assert().containsExactly("a:behind", "b:behind", "a:rebuilding", "b:rebuilding")

            seen.assert().containsExactly(
                ReadFreshness.BEHIND,
                ReadFreshness.REBUILDING,
                ReadFreshness.CURRENT,
                ReadFreshness.UNKNOWN,
            )
        }

    @Test
    fun `a list and a stream of a dataset a peer hosts should notify before rows, and again when a resume is worse`():
        Unit = runBlocking {
        val localQueries = mockk<Queries>()
        every { localQueries.observing(any()) } returns localQueries
        val localApi = mockk<TenantQueryApi> { every { of(caller) } returns localQueries }
        val peers = PeerClients(
            modes = mapOf("mail" to PeerMode.SERVICE),
            local = setOf("shop"),
            contracts = setOf("mail"),
            service = lazy { client },
            user = lazy { client },
            defaultMode = PeerMode.SERVICE,
            serviceName = "shop-service",
            datasetHosts = DatasetHosts.of(mapOf("mail" to listOf("*"))),
        )
        val timeline = mutableListOf<String>()
        val rows = RoutedQueryApi(localApi, peers, emptySet()) { false }.of(caller)
            .observing { timeline += "freshness:${it.wire}" }
            .datasets<ObjectNode>(DatasetName.of("shop", "sales"))

        val listed = mapOf("list" to listOf(mapOf("id" to "s-1"), mapOf("id" to "s-2")), "limited" to false)
        peer.reply(jsonReply(listed, "behind"))
        rows.list(ListQuery(MatchAllFilter)).collect { timeline += "row:${it["id"].asString()}" }
        timeline.assert().containsExactly("freshness:behind", "row:s-1", "row:s-2")

        timeline.clear()
        peer.reply(
            streamReply("current", "event: row\nid: p-1\ndata: {\"id\":\"s-1\"}\n\n", resumableEnd),
            streamReply("behind", "event: row\nid: p-2\ndata: {\"id\":\"s-2\"}\n\n", completeEnd),
        )
        rows.stream(ListQuery(MatchAllFilter)).collect { timeline += "row:${it.row["id"].asString()}" }
        timeline.assert().containsExactly("freshness:current", "row:s-1", "freshness:behind", "row:s-2")
        peer.taken.map { it.path }.distinct().assert().containsExactly("/wow/dataset/shop/sales/query")
    }

    @Test
    fun `a stream that loses its first zero-row answer should not pin freshness from the dead attempt`(): Unit =
        runBlocking {
            listOf("current" to "behind", "behind" to "current").forEach { (lost, answered) ->
                val cutZeroRow = Reply(
                    status = 200,
                    headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to lost),
                    chunks = listOf(": keep-alive\n\n"),
                    abort = true,
                )
                timelineOf(cutZeroRow, streamReply(answered, eventRow("b-1"), completeEnd)).assert()
                    .describedAs("$lost, then $answered").containsExactly("freshness:$answered", "row:b-1")
            }
        }

    /** What a caller hears and reads, in order, of a stream the peer answers with [replies]. */
    private suspend fun timelineOf(vararg replies: Reply): List<String> {
        val timeline = mutableListOf<String>()
        peer.reply(*replies)
        client.queries.of(caller).observing { timeline += "freshness:${it.wire}" }.snapshots(mailBox)
            .stream(ListQuery(MatchAllFilter)).collect { timeline += "row:${it.row.ref.id}" }
        return timeline
    }

    @Test
    fun `a resumed stream should report an answer again only when it is worse than any before, ahead of its rows`():
        Unit = runBlocking {
        val worsening = listOf("current", "unknown", "rebuilding", "behind")
        for ((rank, first) in worsening.withIndex()) {
            for ((resumedRank, resumed) in worsening.withIndex()) {
                val expected = listOf("freshness:$first", "row:b-1") +
                    listOfNotNull("freshness:$resumed".takeIf { resumedRank > rank }) + "row:b-2"
                timelineOf(
                    streamReply(first, eventRow("b-1"), resumableEnd),
                    streamReply(resumed, eventRow("b-2"), completeEnd),
                ).assert().describedAs("$first, then $resumed").isEqualTo(expected)
            }
        }
        // Against the worst reported, not the answer before: what was reported is not told again after a fresher one.
        timelineOf(
            streamReply("rebuilding", eventRow("b-1"), resumableEnd),
            streamReply("current", eventRow("b-2"), resumableEnd),
            streamReply("rebuilding", eventRow("b-3"), resumableEnd),
            streamReply("behind", eventRow("b-4"), completeEnd),
        ).assert().containsExactly(
            "freshness:rebuilding",
            "row:b-1",
            "row:b-2",
            "row:b-3",
            "freshness:behind",
            "row:b-4",
        )
    }

    @Test
    fun `an answer without a row should be reported only as the stream completes in it, and when it is worse`():
        Unit = runBlocking {
        timelineOf(streamReply("current", eventRow("b-1"), resumableEnd), streamReply("behind", completeEnd))
            .assert().containsExactly("freshness:current", "row:b-1", "freshness:behind")
        timelineOf(streamReply("behind", eventRow("b-1"), resumableEnd), streamReply("current", completeEnd))
            .assert().containsExactly("freshness:behind", "row:b-1")
        // The second answer ends resumably without a row: nothing was read of it, and the third completes the stream.
        timelineOf(
            streamReply("current", eventRow("b-1"), resumableEnd),
            streamReply("behind", resumableEnd),
            streamReply("current", completeEnd),
        ).assert().containsExactly("freshness:current", "row:b-1")
    }

    @Test
    fun `an answer whose first row is refused should report nothing`(): Unit = runBlocking {
        val timeline = mutableListOf<String>()
        // It repeats the row before the resume, as a proxy that drops Last-Event-ID does.
        peer.reply(
            streamReply("current", eventRow("b-1"), resumableEnd),
            streamReply("behind", eventRow("b-1"), completeEnd),
        )
        assertThrows<WowProblemException> {
            client.queries.of(caller).observing { timeline += "freshness:${it.wire}" }.snapshots(mailBox)
                .stream(ListQuery(MatchAllFilter)).collect { timeline += "row:${it.row.ref.id}" }
        }
        timeline.assert().containsExactly("freshness:current", "row:b-1")
    }

    private fun streamReply(freshness: String, vararg chunks: String): Reply = Reply(
        status = 200,
        headers = mapOf("Content-Type" to "text/event-stream", WowHeaders.FRESHNESS to freshness),
        chunks = chunks.toList(),
    )
}
