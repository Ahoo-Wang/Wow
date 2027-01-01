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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Malformed 2xx JSON envelopes from a peer query route fail with a descriptive [IllegalStateException] naming the
 * query path, operation, expected field/kind, and received JSON node type — never bare [NullPointerException] or
 * [ClassCastException], and never echoing response body values (#8675).
 */
class HttpQueryEnvelopeDiagnosticsTest {
    private val peer = FakePeer()
    private val client = WowClient.service(
        "reader-service",
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
    )

    @AfterEach
    fun close() {
        client.close()
        peer.close()
    }

    private val queries get() = client.queries.of(Caller.of(tenantId = "t1"))
    private val boxes get() = queries.snapshots(BOX)
    private val aggregation = AggregationQuery.of(metrics = listOf(AggregationMetric.Count("n")))

    private fun rawJson(json: String): Reply =
        Reply(200, mapOf("Content-Type" to "application/json"), json.toByteArray())

    private fun record(id: String) = mapOf(
        "tenantId" to "t1",
        "aggregateId" to id,
        "version" to 1,
        "deleted" to false,
        "firstEventTime" to 1,
        "lastEventTime" to 2,
        "state" to mapOf("items" to 1),
    )

    @Test
    fun `list should report descriptive error without leaking values on non-object root`() {
        val nonObjectRoots = listOf(
            "bare array" to ("""[{"secret":"$SECRET"}]""" to "array"),
            "null root" to ("null" to "null"),
            "string root" to (""""$SECRET"""" to "string"),
            "number root" to ("987654321" to "number"),
            "boolean root" to ("true" to "boolean"),
            "empty body" to ("" to "missing"),
        )
        nonObjectRoots.forEach { (label, pair) ->
            val (payload, expectedKind) = pair
            peer.reply(rawJson(payload))
            caught<IllegalStateException> {
                runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() }
            }.message.assert().describedAs(label)
                .isNotNull()
                .contains(SNAPSHOT_PATH)
                .contains("(list)")
                .contains("'list'")
                .contains("got $expectedKind")
                .doesNotContain(SECRET)
                .doesNotContain("987654321")
        }
    }

    @Test
    fun `list should report descriptive error without leaking values on missing field, wrong type, or non-object row`() {
        peer.reply(rawJson("""{"other":"$SECRET"}"""))
        caught<IllegalStateException> {
            runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() }
        }.message.assert()
            .contains(SNAPSHOT_PATH)
            .contains("(list)")
            .contains("'list'")
            .contains("missing")
            .doesNotContain(SECRET)

        val wrongListTypes = listOf(
            """"$SECRET"""" to "string",
            "null" to "null",
            "12345" to "number",
            "true" to "boolean",
            """{"secret":"$SECRET"}""" to "object",
        )
        wrongListTypes.forEach { (fieldJson, expectedKind) ->
            peer.reply(rawJson("""{"list":$fieldJson}"""))
            caught<IllegalStateException> {
                runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() }
            }.message.assert()
                .contains(SNAPSHOT_PATH)
                .contains("(list)")
                .contains("array field 'list'")
                .contains("got $expectedKind")
                .doesNotContain(SECRET)
                .doesNotContain("12345")
        }

        peer.reply(rawJson("""{"list":["$SECRET"],"limited":false}"""))
        caught<IllegalStateException> {
            runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() }
        }.message.assert()
            .contains(SNAPSHOT_PATH)
            .contains("(list)")
            .contains("row")
            .contains("got string")
            .doesNotContain(SECRET)
    }

    @Test
    fun `a list that names no limit should fail when its answer does not say whether it is every match`() {
        listOf("""{"list":[]}""" to "missing", """{"list":[],"limited":null}""" to "got null").forEach { (body, why) ->
            peer.reply(rawJson(body))
            caught<IllegalStateException> { runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() } }
                .message.assert().contains(SNAPSHOT_PATH, "'limited'", why)
        }
        // One that names its limit asked for a part: nothing more is needed to read it.
        peer.reply(rawJson("""{"list":[]}"""))
        runBlocking { boxes.list(ListQuery(MatchAllFilter, limit = 1)).toList() }.assert().isEmpty()
    }

    @Test
    fun `aggregate should report descriptive error without leaking values on bare array, missing rows, wrong type, or non-object root`() {
        val nonObjectRoots = listOf(
            """[{"secret":"$SECRET"}]""" to "array",
            "null" to "null",
            """"$SECRET"""" to "string",
            "424242" to "number",
            "false" to "boolean",
        )
        nonObjectRoots.forEach { (payload, expectedKind) ->
            peer.reply(rawJson(payload))
            caught<IllegalStateException> {
                runBlocking { boxes.aggregate(aggregation, Map::class.java).toList() }
            }.message.assert()
                .contains(SNAPSHOT_PATH)
                .contains("(aggregate)")
                .contains("'rows'")
                .contains("got $expectedKind")
                .doesNotContain(SECRET)
                .doesNotContain("424242")
        }

        peer.reply(rawJson("""{"list":[]}"""))
        caught<IllegalStateException> {
            runBlocking { boxes.aggregate(aggregation, Map::class.java).toList() }
        }.message.assert()
            .contains(SNAPSHOT_PATH)
            .contains("(aggregate)")
            .contains("'rows'")
            .contains("missing")

        peer.reply(rawJson("""{"rows":"$SECRET"}"""))
        caught<IllegalStateException> {
            runBlocking { boxes.aggregate(aggregation, Map::class.java).toList() }
        }.message.assert()
            .contains(SNAPSHOT_PATH)
            .contains("(aggregate)")
            .contains("array field 'rows'")
            .contains("got string")
            .doesNotContain(SECRET)
    }

    @Test
    fun `paged should read valid envelopes with present, null, or omitted optional fields`(): Unit = runBlocking {
        peer.reply(
            Reply.json(mapOf("total" to 2, "list" to listOf(record("b-1")), "exact" to true)),
            Reply.json(mapOf("total" to null, "list" to emptyList<Any>(), "exact" to null)),
            Reply.json(mapOf("list" to emptyList<Any>())),
        )
        val full = boxes.paged(PagedQuery(MatchAllFilter))
        full.total.assert().isEqualTo(2L)
        full.exact.assert().isTrue()
        full.list.map { it.ref.id }.assert().containsExactly("b-1")

        val nulled = boxes.paged(PagedQuery(MatchAllFilter))
        nulled.total.assert().isNull()
        nulled.exact.assert().isFalse()
        nulled.list.assert().isEmpty()

        val minimal = boxes.paged(PagedQuery(MatchAllFilter))
        minimal.total.assert().isNull()
        minimal.exact.assert().isFalse()
        minimal.list.assert().isEmpty()
    }

    @Test
    fun `paged should report descriptive errors without leaking values on malformed root or fields`() {
        listOf("[]" to "array", "null" to "null", """"$SECRET"""" to "string", "777" to "number")
            .forEach { (payload, kind) ->
                peer.reply(rawJson(payload))
                caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
                    .assert()
                    .contains(SNAPSHOT_PATH)
                    .contains("(paged)")
                    .contains("'list'")
                    .contains("got $kind")
                    .doesNotContain(SECRET)
                    .doesNotContain("777")
            }

        peer.reply(rawJson("""{"total":1}"""))
        caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
            .assert().contains(SNAPSHOT_PATH).contains("(paged)").contains("'list'").contains("missing")

        peer.reply(rawJson("""{"total":1,"list":"$SECRET"}"""))
        caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
            .assert().contains("array field 'list'").contains("got string").doesNotContain(SECRET)

        peer.reply(rawJson("""{"total":1,"list":["$SECRET"]}"""))
        caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
            .assert().contains("(paged)").contains("row").contains("got string").doesNotContain(SECRET)

        listOf(
            """"$SECRET"""" to "string",
            "1.5" to "number",
            "999999999999999999999999999" to "number",
            "true" to "boolean",
        ).forEach { (totalJson, kind) ->
            peer.reply(rawJson("""{"total":$totalJson,"list":[]}"""))
            caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
                .assert()
                .contains(SNAPSHOT_PATH)
                .contains("(paged)")
                .contains("integer field 'total'")
                .contains("got $kind")
                .doesNotContain(SECRET)
                .doesNotContain("999999999999999999999999999")
        }

        peer.reply(rawJson("""{"total":1,"list":[],"exact":"$SECRET"}"""))
        caught<IllegalStateException> { runBlocking { boxes.paged(PagedQuery(MatchAllFilter)) } }.message
            .assert()
            .contains(SNAPSHOT_PATH)
            .contains("(paged)")
            .contains("boolean field 'exact'")
            .contains("got string")
            .doesNotContain(SECRET)
    }

    @Test
    fun `cursor should read valid envelopes and report descriptive errors without leaking values on malformed fields`(): Unit =
        runBlocking {
            peer.reply(
                Reply.json(mapOf("list" to listOf(record("b-1")), "nextCursor" to "cur-2")),
                Reply.json(mapOf("list" to emptyList<Any>(), "nextCursor" to null)),
            )
            val page = boxes.cursor(CursorQuery(MatchAllFilter))
            page.list.map { it.ref.id }.assert().containsExactly("b-1")
            page.nextCursor.assert().isEqualTo("cur-2")
            boxes.cursor(CursorQuery(MatchAllFilter)).nextCursor.assert().isNull()

            listOf(
                Reply.json(mapOf("list" to emptyList<Any>())),
                Reply.json(mapOf("list" to listOf(record("b-1")))),
            ).forEach { missingCursor ->
                peer.reply(missingCursor)
                caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                    .assert().contains(SNAPSHOT_PATH).contains("(cursor)").contains("'nextCursor'").contains("missing")
                    .doesNotContain("b-1")
            }

            listOf("[]" to "array", "null" to "null", """"$SECRET"""" to "string").forEach { (payload, kind) ->
                peer.reply(rawJson(payload))
                caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                    .assert().contains(SNAPSHOT_PATH).contains("(cursor)").contains("'list'").contains("got $kind")
                    .doesNotContain(SECRET)
            }

            peer.reply(rawJson("""{"nextCursor":"cur-2"}"""))
            caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                .assert().contains(SNAPSHOT_PATH).contains("(cursor)").contains("'list'").contains("missing")

            peer.reply(rawJson("""{"list":"$SECRET"}"""))
            caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                .assert().contains("array field 'list'").contains("got string").doesNotContain(SECRET)

            peer.reply(rawJson("""{"list":["$SECRET"]}"""))
            caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                .assert().contains("(cursor)").contains("row").contains("got string").doesNotContain(SECRET)

            listOf("12345" to "number", """{"secret":"$SECRET"}""" to "object", "true" to "boolean")
                .forEach { (cursorJson, kind) ->
                    peer.reply(rawJson("""{"list":[],"nextCursor":$cursorJson}"""))
                    caught<IllegalStateException> { runBlocking { boxes.cursor(CursorQuery(MatchAllFilter)) } }.message
                        .assert()
                        .contains(SNAPSHOT_PATH)
                        .contains("(cursor)")
                        .contains("string field 'nextCursor'")
                        .contains("got $kind")
                        .doesNotContain(SECRET)
                        .doesNotContain("12345")
                }
        }

    @Test
    fun `count should read valid envelopes and report descriptive errors without leaking values`(): Unit = runBlocking {
        peer.reply(Reply.json(mapOf("count" to 7, "exact" to true)))
        val counted = boxes.count(CountQuery(MatchAllFilter))
        counted.count.assert().isEqualTo(7L)
        counted.exact.assert().isTrue()

        peer.reply(rawJson("""["$SECRET"]"""))
        caught<IllegalStateException> { runBlocking { boxes.count(CountQuery(MatchAllFilter)) } }.message
            .assert().contains(SNAPSHOT_PATH).contains("(count)").contains("JSON object").contains("got array")
            .doesNotContain(SECRET)

        peer.reply(rawJson("""{"exact":true}"""))
        caught<IllegalStateException> { runBlocking { boxes.count(CountQuery(MatchAllFilter)) } }.message
            .assert().contains(SNAPSHOT_PATH).contains("(count)").contains("integer field 'count'").contains("missing")

        peer.reply(rawJson("""{"count":"$SECRET","exact":true}"""))
        caught<IllegalStateException> { runBlocking { boxes.count(CountQuery(MatchAllFilter)) } }.message
            .assert().contains("integer field 'count'").contains("got string").doesNotContain(SECRET)

        peer.reply(rawJson("""{"count":5}"""))
        caught<IllegalStateException> { runBlocking { boxes.count(CountQuery(MatchAllFilter)) } }.message
            .assert().contains(SNAPSHOT_PATH).contains("(count)").contains("boolean field 'exact'").contains("missing")

        peer.reply(rawJson("""{"count":5,"exact":"$SECRET"}"""))
        caught<IllegalStateException> { runBlocking { boxes.count(CountQuery(MatchAllFilter)) } }.message
            .assert().contains("boolean field 'exact'").contains("got string").doesNotContain(SECRET)
    }

    @Test
    fun `single, stream, state, and dataset queries should report descriptive errors on malformed payloads`(): Unit =
        runBlocking {
            peer.reply(Reply.json(record("b-1")))
            boxes.single(SingleQuery(MatchAllFilter))!!.ref.id.assert().isEqualTo("b-1")

            peer.reply(rawJson("""["$SECRET"]"""))
            caught<IllegalStateException> { runBlocking { boxes.single(SingleQuery(MatchAllFilter)) } }.message
                .assert().contains(SNAPSHOT_PATH).contains("(single)").contains("JSON object").contains("got array")
                .doesNotContain(SECRET)

            peer.reply(Reply.events("event: row\nid: p-1\ndata: \"$SECRET\"\n\n"))
            caught<IllegalStateException> { runBlocking { boxes.stream(ListQuery(MatchAllFilter)).toList() } }.message
                .assert().contains(SNAPSHOT_PATH).contains("(stream)").contains("row").contains("got string")
                .doesNotContain(SECRET)

            peer.reply(rawJson("""["$SECRET"]"""))
            caught<IllegalStateException> { runBlocking { boxes.state("b-1") } }.message
                .assert().contains("The state of mail.box/t1/b-1").contains("JSON object").contains("got array")
                .doesNotContain(SECRET)

            val orders = queries.datasets(DatasetName.of("mail", "orders"), Map::class.java)
            peer.reply(rawJson(WowJson.mapper.writeValueAsString(listOf(mapOf("secret" to SECRET)))))
            caught<IllegalStateException> { runBlocking { orders.list(ListQuery(MatchAllFilter)).toList() } }.message
                .assert()
                .contains("/wow/dataset/mail/orders/query")
                .contains("(list)")
                .contains("'list'")
                .contains("got array")
                .doesNotContain(SECRET)

            // Blank 200 bodies remain IllegalStateException ("got missing") across whole-body reads.
            val blankCalls: List<Pair<String, suspend () -> Any?>> = listOf(
                SNAPSHOT_PATH to { boxes.single(SingleQuery(MatchAllFilter)) },
                SNAPSHOT_PATH to { boxes.paged(PagedQuery(MatchAllFilter)) },
                SNAPSHOT_PATH to { boxes.cursor(CursorQuery(MatchAllFilter)) },
                SNAPSHOT_PATH to { boxes.count(CountQuery(MatchAllFilter)) },
                SNAPSHOT_PATH to { boxes.aggregate(aggregation, Map::class.java).toList() },
                "The state of mail.box/t1/b-1" to { boxes.state("b-1") },
            )
            blankCalls.forEach { (expectedWhat, call) ->
                peer.reply(rawJson("   "))
                caught<IllegalStateException> { runBlocking { call() } }.message
                    .assert().contains(expectedWhat).contains("got missing")
            }
        }

    @Test
    fun `unreadable 200 bodies translate to non-retryable 502 wow-query-failed without leaking values (#11174)`() {
        val signIn = Reply(200, mapOf("Content-Type" to "text/html"), "<html>Sign in $TOKEN</html>".toByteArray())
        val payloads = listOf(
            "html sign-in page" to signIn,
            "bare token" to rawJson(TOKEN),
            "truncated json" to rawJson("""{"list":[{"secret":"$TOKEN"""),
            "trailing text" to rawJson("""{"list":[],"limited":false} $TOKEN"""),
        )
        val eventsPath = "/mail/box/events/query"
        val datasetPath = "/wow/dataset/mail/orders/query"
        val stateRef = BOX.ref("t1", "b-1")
        val stateWhat = "The state of $stateRef"
        val orders = queries.datasets(DatasetName.of("mail", "orders"), Map::class.java)
        val reads: List<Pair<String, suspend () -> Any?>> = listOf(
            "The query of $SNAPSHOT_PATH" to { boxes.single(SingleQuery(MatchAllFilter)) },
            "The query of $SNAPSHOT_PATH" to { boxes.list(ListQuery(MatchAllFilter)).toList() },
            "The query of $SNAPSHOT_PATH" to { boxes.paged(PagedQuery(MatchAllFilter)) },
            "The query of $SNAPSHOT_PATH" to { boxes.cursor(CursorQuery(MatchAllFilter)) },
            "The query of $SNAPSHOT_PATH" to { boxes.count(CountQuery(MatchAllFilter)) },
            "The query of $SNAPSHOT_PATH" to { boxes.aggregate(aggregation, Map::class.java).toList() },
            stateWhat to { boxes.state("b-1") },
            stateWhat to { boxes.state(stateRef) },
            stateWhat to { boxes.state("b-1", 1) },
            "The query of $eventsPath" to { queries.events(BOX).list(ListQuery(MatchAllFilter)).toList() },
            "The query of $datasetPath" to { orders.list(ListQuery(MatchAllFilter)).toList() },
        )
        reads.forEach { (expectedWhat, call) ->
            payloads.forEach { (label, reply) ->
                peer.taken.clear()
                peer.reply(reply)
                val problem = caught<WowProblemException> { runBlocking { call() } }
                val desc = "$expectedWhat / $label"
                problem.status.assert().describedAs(desc).isEqualTo(502)
                problem.code.assert().describedAs(desc).isEqualTo(FrameworkCodes.QUERY_FAILED)
                problem.retry.assert().describedAs(desc).isEqualTo(RetryAdvice.NONE)
                problem.cause.assert().describedAs(desc).isInstanceOf(JacksonException::class.java)
                problem.message.assert().describedAs(desc)
                    .contains(expectedWhat)
                    .contains(problem.cause!!.javaClass.name)
                    .doesNotContain(TOKEN)
                peer.taken.assert().describedAs(desc).hasSize(1)
            }
        }
    }

    @Test
    fun `unreadable SSE row or end event fails stream with non-retryable 502 wow-query-failed without retrying (#11174)`() {
        val goodRow = "event: row\nid: p-1\ndata: ${WowJson.mapper.writeValueAsString(record("b-1"))}\n\n"
        val badEvents = listOf(
            "bad row" to "${goodRow}event: row\nid: p-2\ndata: $TOKEN\n\n",
            "bad end" to "${goodRow}event: end\ndata: <html>$TOKEN</html>\n\n",
        )
        badEvents.forEach { (label, sse) ->
            peer.taken.clear()
            peer.reply(Reply.events(sse))
            val emitted = mutableListOf<String>()
            val problem = caught<WowProblemException> {
                runBlocking {
                    boxes.stream(ListQuery(MatchAllFilter)).collect { emitted += it.row.ref.id }
                }
            }
            emitted.assert().describedAs(label).containsExactly("b-1")
            problem.status.assert().describedAs(label).isEqualTo(502)
            problem.code.assert().describedAs(label).isEqualTo(FrameworkCodes.QUERY_FAILED)
            problem.retry.assert().describedAs(label).isEqualTo(RetryAdvice.NONE)
            problem.cause.assert().describedAs(label).isInstanceOf(JacksonException::class.java)
            problem.message.assert().describedAs(label)
                .contains("The query of $SNAPSHOT_PATH")
                .contains(problem.cause!!.javaClass.name)
                .doesNotContain(TOKEN)
            peer.taken.assert().describedAs(label).hasSize(1)
        }
    }

    private companion object {
        const val SNAPSHOT_PATH = "/mail/box/snapshot/query"
        const val SECRET = "secret-bearer-token-8675"
        const val TOKEN = "hunter2secret"
    }
}
