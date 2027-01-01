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
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * Duplicate and missing SSE position guards on resumed query streams: a peer or proxy that ignores `Last-Event-ID`
 * and replays an already-seen position (opening, first, checkpoint, or within the bounded window) or drops positions
 * after resume must fail with `wow.query.failed` (`502`, `RetryAdvice.NONE`) instead of emitting duplicate rows. A
 * stream opened after a position counts as resumed from its first answer, and a position no header carries is refused.
 */
class HttpQueryStreamPositionsTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val caller = Caller.of(tenantId = "t1")

    private val client by lazy {
        WowClient.service(
            "reader-service",
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        )
    }

    /** What the streams of [boxes] reported of their answers. */
    private val reported = mutableListOf<ReadFreshness>()

    private val boxes get() = client.queries.of(caller).observing { reported += it }.snapshots(BOX)

    private fun snapshotJson(id: String): String = WowJson.mapper.writeValueAsString(
        mapOf(
            "tenantId" to "t1",
            "aggregateId" to id,
            "version" to 1,
            "deleted" to false,
            "firstEventTime" to 1,
            "lastEventTime" to 2,
            "state" to mapOf("items" to 1),
        ),
    )

    private fun row(id: String, pos: String?): String = buildString {
        append("event: row\n")
        if (pos != null) append("id: ").append(pos).append('\n')
        append("data: ").append(snapshotJson(id)).append("\n\n")
    }

    private val resumableEnd = "event: end\ndata: {\"reason\":\"hold-expired\",\"resumable\":true}\n\n"
    private val completeEnd = "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n"

    /** The failure of the stream of [query] after [after], the peer answering [replies], and the rows before it. */
    private fun refusedStream(
        vararg replies: Reply,
        query: ListQuery = ListQuery(MatchAllFilter),
        after: String? = null,
    ): Pair<WowProblemException, List<String>> {
        peer.taken.clear()
        peer.reply(*replies)
        val emitted = mutableListOf<String>()
        val failure = caught<WowProblemException> {
            runBlocking { boxes.stream(query, after).collect { emitted += it.row.ref.id } }
        }
        return failure to emitted
    }

    private fun assertRefused(failure: WowProblemException, label: String) {
        failure.code.assert().describedAs(label).isEqualTo(FrameworkCodes.QUERY_FAILED)
        failure.status.assert().describedAs(label).isEqualTo(502)
        failure.retry.assert().describedAs(label).isEqualTo(RetryAdvice.NONE)
    }

    @Test
    fun `a resumed stream replaying its opening, first, middle or last position fails and emits no duplicate`() {
        listOf("p-1", "p-2", "p-3", "p-0").forEach { replayed ->
            val (failure, emitted) = refusedStream(
                Reply.events(row("b-1", "p-1"), row("b-2", "p-2"), row("b-3", "p-3"), resumableEnd),
                Reply.events(row("b-dup", replayed), completeEnd),
                after = "p-0",
            )
            emitted.assert().describedAs(replayed).containsExactly("b-1", "b-2", "b-3")
            assertRefused(failure, replayed)
            // Neither the position, which encodes sort values, nor the row is quoted.
            failure.message.assert().describedAs(replayed).doesNotContain(replayed).doesNotContain("b-dup")
            peer.taken.map { it.headers["Last-Event-ID"] }.assert().describedAs(replayed)
                .containsExactly("p-0", "p-3")
        }
    }

    @Test
    fun `a position repeated within one answer, or a resume or more later, is refused`() {
        val (within, before) = refusedStream(Reply.events(row("b-1", "p-1"), row("b-1", "p-1"), completeEnd))
        before.assert().containsExactly("b-1")
        assertRefused(within, "within one answer")
        peer.taken.assert().hasSize(1)

        val (later, read) = refusedStream(
            Reply.events(row("b-1", "p-1"), row("b-2", "p-2"), resumableEnd),
            Reply.events(row("b-3", "p-3"), resumableEnd),
            Reply.events(row("b-4", "p-4"), row("b-2", "p-2"), completeEnd),
        )
        read.assert().containsExactly("b-1", "b-2", "b-3", "b-4")
        assertRefused(later, "two resumes later")
        peer.taken.assert().hasSize(3)
    }

    @Test
    fun `a stream longer than the positions remembered still refuses an answer that starts over or repeats its end`() {
        val count = StreamPositions.MAX_REMEMBERED + 2
        val rows = (1..count).joinToString("") { row("b-$it", "p-$it") }
        listOf("p-0" to "opening", "p-1" to "first", "p-$count" to "last").forEach { (replayed, which) ->
            val (failure, emitted) = refusedStream(
                Reply.events(rows, resumableEnd),
                Reply.events(row("b-dup", replayed), completeEnd),
                after = "p-0",
            )
            emitted.assert().describedAs(which).hasSize(count)
            assertRefused(failure, which)
        }
    }

    @Test
    fun `a limited stream that is resumed refuses a replay, and reads what is left of its limit`(): Unit = runBlocking {
        val limited = ListQuery.of(MatchAllFilter, limit = 3)
        val opening = Reply.events(row("b-1", "p-1"), row("b-2", "p-2"), resumableEnd)
        val (failure, emitted) = refusedStream(
            opening,
            Reply.events(row("b-2", "p-2"), completeEnd),
            query = limited,
        )
        // The replay would have been the limit's last row, and the row after it lost without a word.
        emitted.assert().containsExactly("b-1", "b-2")
        assertRefused(failure, "limited")

        peer.reply(opening, Reply.events(row("b-3", "p-3"), completeEnd))
        boxes.stream(limited).toList().map { it.position }.assert().containsExactly("p-1", "p-2", "p-3")
    }

    @Test
    fun `a row without a position clears stored position so a cut stream fails without resuming from an older row`() {
        val (failure, emitted) = refusedStream(
            Reply(
                status = 200,
                headers = mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf(row("b-1", "p-1"), row("b-2", null)),
                abort = true,
            ),
            Reply.events(completeEnd),
        )
        emitted.assert().containsExactly("b-1", "b-2")
        failure.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        peer.taken.assert().hasSize(1)
    }

    @Test
    fun `a row missing its position after resume is refused with 502`() {
        val (failure, emitted) = refusedStream(
            Reply.events(row("b-1", "p-1"), resumableEnd),
            Reply.events(row("b-2", null), completeEnd),
        )
        emitted.assert().containsExactly("b-1")
        assertRefused(failure, "without a position")
        failure.message.assert().contains("without a position after a resume")
        peer.taken.assert().hasSize(2)
    }

    @Test
    fun `a stream opened after a position refuses a first answer whose row has none, emitting and reporting nothing`() {
        // A proxy dropped Last-Event-ID, and the list from its start would be taken for what comes after the position.
        val (failure, emitted) = refusedStream(
            Reply.events(row("b-1", null), row("b-2", null), completeEnd),
            after = "p-0",
        )
        emitted.assert().isEmpty()
        reported.assert().isEmpty()
        assertRefused(failure, "the first answer")
        failure.message.assert().contains("without a position after a resume").doesNotContain("p-0")
        peer.taken.map { it.headers["Last-Event-ID"] }.assert().containsExactly("p-0")
    }

    @Test
    fun `a row at a position no header carries is refused as it is read, and the position is not quoted`() {
        listOf("\u2603", "\u007F", "secret\u0100value", "secret\u0001value").forEach { unsafe ->
            reported.clear()
            val (failure, emitted) = refusedStream(Reply.events(row("b-1", unsafe), resumableEnd))
            emitted.assert().describedAs(unsafe).isEmpty()
            reported.assert().describedAs(unsafe).isEmpty()
            assertRefused(failure, unsafe)
            failure.message.assert().describedAs(unsafe).contains("with an invalid position").doesNotContain(unsafe)
            // Refused before the request that would have sent it.
            peer.taken.assert().describedAs(unsafe).hasSize(1)
        }
        // What a header carries is a position as any other: Latin-1, a space and a tab.
        StreamPositions(null).read("p \t\u00E9~1").assert().isNull()
    }

    @Test
    fun `a list that has no positions is read whole, and from its start again when nothing of it was read`(): Unit =
        runBlocking {
            val whole = Reply.events(row("b-1", null), row("b-2", null), completeEnd)
            peer.reply(whole)
            boxes.stream(ListQuery(MatchAllFilter)).toList().map { it.row.ref.id to it.position }.assert()
                .containsExactly("b-1" to null, "b-2" to null)
            // The first answer ended before a row: the second is the list from its start, and no resume.
            peer.taken.clear()
            peer.reply(Reply.events(resumableEnd), whole)
            boxes.stream(ListQuery(MatchAllFilter)).toList().map { it.row.ref.id }.assert()
                .containsExactly("b-1", "b-2")
            peer.taken.map { it.headers["Last-Event-ID"] }.assert().containsExactly(null, null)
        }

    @Test
    fun `the positions remembered are bounded, but for the opening, the first and the one resumed after`() {
        val positions = StreamPositions("opening")
        positions.last.assert().isEqualTo("opening")
        positions.read("first").assert().isNull()
        positions.read("second").assert().isNull()
        positions.read("resumed").assert().isNull()
        positions.resuming()
        val count = StreamPositions.MAX_REMEMBERED + 2
        (1..count).forEach { index ->
            positions.read("p-$index").assert().isNull()
            (positions.rememberedCount() <= StreamPositions.MAX_REMEMBERED).assert().isTrue()
        }
        positions.rememberedCount().assert().isEqualTo(StreamPositions.MAX_REMEMBERED)
        positions.last.assert().isEqualTo("p-$count")
        listOf("opening", "first", "resumed", "p-3", "p-$count").forEach { passed ->
            positions.read(passed).assert().describedAs(passed).isNotNull().doesNotContain(passed)
        }
        // A refused row is not read: the next one is judged as before it.
        positions.last.assert().isEqualTo("p-$count")
        // What the bound costs: one of the rest is forgotten once as many were read after it.
        positions.read("second").assert().isNull()
    }
}
