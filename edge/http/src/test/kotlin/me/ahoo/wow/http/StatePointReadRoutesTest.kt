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

package me.ahoo.wow.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.read.StateHandler
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The hardening of the state point reads (decision D254, review R4-Q): replays bounded and gated, the caller checked
 * before any replay (Q-1), whatever the caller cannot see not found (Q-5), the ETag of what is read (Q-6), every read
 * observed (Q-7), parameter errors as query errors (Q-4).
 */
class StatePointReadRoutesTest {
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")
    private val codec = EventCodec()

    /** [count] commits of alice's cart appended to the log as the kernel would, one item each, a second apart. */
    private fun HttpNode.history(count: Int) = addItems(ref, count)

    /**
     * A snapshot of alice's cart at [version], as the snapshot subscription would write it, or rewritten in place
     * with [note] as a rebuild of its state revision would (decision D172).
     */
    private fun HttpNode.snapshot(version: Int, note: String? = null) = runBlocking {
        val state = Cart().apply {
            items = version
            this.note = note.orEmpty()
        }
        val snapshot = codec.snapshotOf(
            cartModel,
            ref,
            state,
            version,
            Scope("alice"),
            1000L,
            1000L * version,
            appendId = "append-${ref.id}-$version",
        )
        if (note == null) {
            snapshots.save(snapshot)
        } else {
            val current = checkNotNull(snapshots.load(ref))
            snapshots.rewrite(snapshot, current.tag)
        }
    }

    /** [block]'s answer and the streams of the log it read. */
    private fun HttpNode.reading(block: HttpNode.() -> Answer): Pair<Answer, Int> {
        streamsRead.set(0)
        val answer = block()
        return answer to streamsRead.get()
    }

    @Test
    fun `a long history is replayed within the bound, refused past it, and never read whole`() {
        val node = HttpNode()
        node.history(LONG)
        node.snapshot(10)
        // A read of the history checks its caller on the aggregate at its log's head (#7645): from a snapshot more
        // than the bound behind, its one catch-up stops at the bound (the snapshot's own stream, the bound's streams
        // and the one past it), and the read is refused to a caller who may see the snapshot, on no parameter, since
        // none causes it, and not found for one who may not, never told how far the log runs.
        listOf(
            "state?version=$LONG",
            "state/trace?from=$LONG",
            "state?at=1970-12-31T00:00:00Z",
            "state?version=5000",
        ).forEach { path ->
            val (tooFar, read) = node.reading { get("/shop/cart/c-1/$path") }
            tooFar.assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "")
            tooFar.body!!["detail"].asString().assert().contains("$MAX_REPLAY")
            read.assert().describedAs(path).isEqualTo(MAX_REPLAY + 2)
            val (refused, readRefused) = node.reading { get("/shop/cart/c-1/$path", user = "bob") }
            refused.assertNotFound()
            readRefused.assert().describedAs(path).isEqualTo(MAX_REPLAY + 2)
        }
        // For a minimum version past the snapshot, its one catch-up stops at the bound as a time's replay does, and it
        // is not found, never told how far the log runs.
        val (hidden, uncaught) = node.reading { get("/shop/cart/c-1/state?minVersion=$LONG", user = "bob") }
        hidden.assertNotFound()
        uncaught.assert().isEqualTo(MAX_REPLAY + 2)
        // A caller who may see the cart is told the catch-up is too long, on the parameter that asks for it.
        node.get("/shop/cart/c-1/state?minVersion=$LONG").assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "minVersion")

        // Once the snapshot is at the log's head, each read of the history catches it up by its own stream alone.
        node.snapshot(LONG)
        // Before the snapshot, a state more than the bound from version 1 is refused before any of it is read.
        val (tooFar, unread) = node.reading { get("/shop/cart/c-1/state?version=${LONG - 1}") }
        tooFar.assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "version")
        unread.assert().isEqualTo(CAUGHT_UP)
        val (traced, untraced) = node.reading { get("/shop/cart/c-1/state/trace?from=${LONG - 1}") }
        traced.assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "from")
        untraced.assert().isEqualTo(CAUGHT_UP)
        // As of a time before the snapshot, the log is folded from version 1 as it is read and refused at the bound:
        // the bound's streams and the one past it, never the rest.
        val before = Instant.ofEpochMilli(1000L * (LONG - 1))
        val (late, read) = node.reading { get("/shop/cart/c-1/state?at=$before") }
        late.assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "at")
        read.assert().isEqualTo(CAUGHT_UP + MAX_REPLAY + 1)
        // Within the bound, the state is replayed from version 1, and its last stream read once more for the time
        // and operator of its commit (decision D348 ⑦); its first commit's are the snapshot's.
        val (within, replayed) = node.reading { get("/shop/cart/c-1/state?version=5000") }
        within.status.assert().isEqualTo(200)
        within.body!!["state"]["items"].asInt().assert().isEqualTo(5000)
        within.body!!["version"].asInt().assert().isEqualTo(5000)
        replayed.assert().isEqualTo(CAUGHT_UP + 5000 + 1)
        // A caller who may not see the cart reads nothing of its history.
        val (refused, none) = node.reading { get("/shop/cart/c-1/state?version=5000", user = "bob") }
        refused.assertNotFound()
        none.assert().isEqualTo(CAUGHT_UP)
    }

    @Test
    fun `a minimum version reads the snapshot caught up with the log, and one not reached is 409 with the version`() {
        val node = HttpNode(minVersionWait = 50.milliseconds)
        node.history(3)
        node.snapshot(2)
        node.get("/shop/cart/c-1/state").body!!["version"].asInt().assert().isEqualTo(2)
        // Read your writes: the lagging snapshot is caught up with the log.
        val caughtUp = node.get("/shop/cart/c-1/state?minVersion=3")
        caughtUp.status.assert().isEqualTo(200)
        caughtUp.body!!["version"].asInt().assert().isEqualTo(3)
        caughtUp.body!!["state"]["items"].asInt().assert().isEqualTo(3)
        node.get("/shop/cart/c-1/state?minVersion=2").body!!["version"].asInt().assert().isEqualTo(2)
        // Not committed within the wait: 409, its current version, and a retry later.
        val behind = node.get("/shop/cart/c-1/state?minVersion=4")
        behind.status.assert().isEqualTo(409)
        behind.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED)
        behind.body!!["version"].asInt().assert().isEqualTo(3)
        behind.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("1")
        // A caller who may not see it, and an aggregate with no commit, are not found as ever (Q-5).
        node.get("/shop/cart/c-1/state?minVersion=4", user = "bob").assertNotFound()
        node.get("/shop/cart/none/state?minVersion=1").assertNotFound()
        // It reads the latest state: not with a version or a time, and from 1.
        node.get("/shop/cart/c-1/state?minVersion=3&version=1")
            .assertInvalid(QueryErrorCodes.INVALID_REQUEST, "minVersion")
        node.get("/shop/cart/c-1/state?minVersion=3&at=1970-01-01T00:00:02Z")
            .assertInvalid(QueryErrorCodes.INVALID_REQUEST, "minVersion")
        node.get("/shop/cart/c-1/state?minVersion=0").status.assert().isEqualTo(400)
    }

    @Test
    fun `a caller who may not see the state is refused on its snapshot, or on it caught up for its history`() {
        val node = HttpNode()
        node.history(3)
        node.snapshot(3)
        listOf(
            "/shop/cart/c-1/state" to 0,
            // A version the snapshot has reached: nothing to catch up (one past it costs one catch-up, at most).
            "/shop/cart/c-1/state?minVersion=3" to 0,
            // A read of the history checks the caller on the snapshot caught up with the log (#7645): at the log's
            // head, its own stream, read once more for the time and operator of its commit, and none of the history.
            "/shop/cart/c-1/state?version=1" to CAUGHT_UP,
            "/shop/cart/c-1/state?at=1970-01-01T00:00:02Z" to CAUGHT_UP,
            "/shop/cart/c-1/state/trace" to CAUGHT_UP,
            "/shop/cart/c-1/state/trace?from=2" to CAUGHT_UP,
        ).forEach { (path, streams) ->
            val (answer, read) = node.reading { get(path, user = "bob") }
            answer.assertNotFound()
            read.assert().describedAs(path).isEqualTo(streams)
            // A reader in a space the cart is not in is told the same.
            val (inSpace, readInSpace) = node.reading {
                get(path, headers = mapOf("X-Spaces" to "home", WowHeaders.SPACE to "home"))
            }
            inSpace.assertNotFound()
            readInSpace.assert().describedAs(path).isEqualTo(streams)
        }
        // A cart that does not exist is answered alike, and no log is replayed for a version of it.
        val (missing, read) = node.reading { get("/shop/cart/c-2/state?version=1") }
        missing.assertNotFound()
        read.assert().isZero()
    }

    @Test
    fun `a node without the query engine reads in a target the service reserves, for a caller that names it`() {
        // The state reads of a node with no query engine check their callers against the same read side's rules as
        // its edge: the targets the service reserves among them, which any caller names.
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val node = HttpNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(shared)))
        node.append(added(ref, 1, owner = "(shared)"))
        val inShared = mapOf(WowHeaders.SCOPE to "owner=\"(shared)\"")
        listOf("/shop/cart/c-1/state", "/shop/cart/c-1/state?version=1").forEach { path ->
            node.get(path, headers = inShared).status.assert().describedAs(path).isEqualTo(200)
        }
        node.get("/shop/cart/c-2/state", headers = inShared).assertNotFound()
    }

    @Test
    fun `the bound applies before the first snapshot too`() {
        val node = HttpNode(maxReplay = 2)
        node.history(3)
        node.get("/shop/cart/c-1/state").assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "")
        node.get("/shop/cart/c-1/state?version=1").assertInvalid(QueryErrorCodes.REPLAY_TOO_LONG, "version")
        node.snapshot(2)
        node.get("/shop/cart/c-1/state?version=1").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state/trace?from=2").body!!["commits"].size().assert().isEqualTo(2)
    }

    @Test
    fun `a replay the bulkhead has no permit for is busy`(): Unit = runBlocking {
        val bulkhead = QueryBulkhead("log", maxConcurrent = 1, maxWait = ZERO, maxQueued = 0)
        val held = CompletableDeferred<Unit>()
        val gated = CopyOnWriteArrayList<AggregateRef>()
        val gate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T = bulkhead.run {
                gated += ref
                held.await()
                read()
            }
        }
        val node = HttpNode(replayGate = gate)
        node.history(3)
        node.snapshot(3)
        val first = async(Dispatchers.IO) { node.get("/shop/cart/c-1/state?version=1") }
        withTimeout(10.seconds) {
            while (bulkhead.running == 0) {
                yield()
            }
        }
        val busy = node.get("/shop/cart/c-1/state/trace?from=2")
        busy.status.assert().isEqualTo(429)
        busy.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_BUSY)
        busy.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isNotNull()
        node.get("/shop/cart/c-1/state?at=1970-01-01T00:00:02Z").status.assert().isEqualTo(429)
        // A caller the cart hides is told so too, before any check, as for a cart that does not exist: the catch-up
        // its check at the log's head takes needs a permit (#7645).
        node.get("/shop/cart/c-1/state?version=1", user = "bob").status.assert().isEqualTo(429)
        node.get("/shop/cart/c-2/state?version=1").status.assert().isEqualTo(429)
        // The latest state is the snapshot: it needs no permit.
        node.get("/shop/cart/c-1/state").status.assert().isEqualTo(200)
        held.complete(Unit)
        first.await().status.assert().isEqualTo(200)
        // The first read's two replays: its catch-up with the log's head (#7645), then the version's.
        gated.assert().containsExactly(ref, ref)
    }

    @Test
    fun `a parameter the request gets wrong is an invalid query naming it`() {
        val node = HttpNode()
        node.history(2)
        node.get("/shop/cart/c-1/state?version=0").assertInvalid(QueryErrorCodes.INVALID_VALUE, "version")
        node.get("/shop/cart/c-1/state?at=yesterday").assertInvalid(QueryErrorCodes.INVALID_VALUE, "at")
        node.get("/shop/cart/c-1/state?version=1&at=1970-01-01T00:00:01Z")
            .assertInvalid(QueryErrorCodes.INVALID_REQUEST, "at")
        node.get("/shop/cart/c-1/state/trace?limit=${StateHandler.MAX_TRACE_LIMIT + 1}")
            .assertInvalid(QueryErrorCodes.INVALID_VALUE, "limit")
        node.get("/shop/cart/c-1/state", headers = mapOf(WowHeaders.SCOPE to "owner=\"alice"))
            .assertCode(400, FrameworkCodes.REQUEST_MALFORMED)
        // A state read never crosses tenants (decision D254 ⑦): a Wow-Scope it does not take.
        node.get("/shop/cart/c-1/state", headers = mapOf(WowHeaders.SCOPE to "tenant=*", "X-Admin" to "true"))
            .assertCode(400, FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `the ETag changes with what is read, not only with the version`() {
        val node = HttpNode()
        node.history(2)
        node.snapshot(2)
        val before = node.get("/shop/cart/c-1/state").headers.eTag!!
        // A state rebuilt in place at the same version (decision D172): the version stays, the body does not.
        node.snapshot(2, note = "rebuilt")
        val after = node.get("/shop/cart/c-1/state", headers = mapOf("If-None-Match" to before))
        after.status.assert().isEqualTo(200)
        after.headers.eTag.assert().isNotEqualTo(before)
        after.headers.eTag!!.startsWith("\"2-").assert().isTrue()
    }

    @Test
    @Suppress("LongMethod")
    fun `every state read is observed and audited, a refusal's reason only in the audit`() {
        val audits = CopyOnWriteArrayList<QueryAudit>()
        val ended = CopyOnWriteArrayList<String>()
        val observer = object : QueryObserver {
            override val audits: Boolean = true

            override fun onComplete(ref: QueryModelRef, queryType: QueryType) {
                ended += "complete:$queryType"
            }

            override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) {
                ended += "error:$queryType"
            }

            override fun onAudit(audit: QueryAudit) {
                audits += audit
            }
        }
        val node = HttpNode(
            queries = { HttpQueries(reads = ReadFacade({ null }, observer = observer), displayShared = true) }
        )
        node.history(3)
        node.snapshot(3)
        node.get("/shop/cart/c-1/state").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state?version=1").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state?at=1970-01-01T00:00:02Z").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state/trace?from=2").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state/trace?from=4").status.assert().isEqualTo(200)
        val refused = node.get("/shop/cart/c-1/state?version=1", user = "bob")
        refused.assertNotFound()
        // The caller learns nothing of why.
        refused.body!!["detail"].asString().assert().isEqualTo("No state of $ref.")
        refused.body!!.has("violations").assert().isFalse()
        node.get("/shop/cart/c-2/state").assertNotFound()
        node.get("/shop/cart/c-1/state?version=0").assertInvalid(QueryErrorCodes.INVALID_VALUE, "version")
        ended.assert().containsExactly(
            "complete:STATE",
            "complete:STATE",
            "complete:STATE",
            "complete:TRACE",
            "complete:TRACE",
            "error:STATE",
            "error:STATE",
            "error:STATE",
        )
        audits.map { it.queryType }.assert().containsExactly(
            QueryType.STATE,
            QueryType.STATE,
            QueryType.STATE,
            QueryType.TRACE,
            QueryType.TRACE,
            QueryType.STATE,
            QueryType.STATE,
            QueryType.STATE,
        )
        audits.map { it.rows }.assert().containsExactly(1L, 1L, 1L, 2L, 0L, 0L, 0L, 0L)
        audits.map { it.errorCode }.assert().containsExactly(
            null,
            null,
            null,
            null,
            null,
            "wow.aggregate.not-found:OUT_OF_SCOPE",
            "wow.aggregate.not-found:MISSING",
            "wow.query.invalid:invalid-value",
        )
        audits[5].caller.caller!!.subject.assert().isEqualTo("bob")
        val snapshotRef = QueryModelRef.Snapshot(cartType)
        val eventsRef = QueryModelRef.Events(cartType)
        audits.map { it.ref }.assert().containsExactly(
            snapshotRef,
            snapshotRef,
            snapshotRef,
            eventsRef,
            eventsRef,
            snapshotRef,
            snapshotRef,
            snapshotRef,
        )
        audits.map { it.modelVersion }.toSet().assert().containsExactly(null)
        // The shape of a read, never its id, version or time.
        audits[0].fingerprint.assert().isNotEqualTo(audits[1].fingerprint)
        audits[1].fingerprint.assert().isEqualTo(audits[5].fingerprint)
    }

    private fun Answer.assertNotFound() = assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)

    private fun Answer.assertInvalid(violation: String, path: String) {
        assertCode(400, FrameworkCodes.QUERY_INVALID)
        val first = body!!["violations"][0]
        first["code"].asString().assert().isEqualTo(violation)
        first["path"].asString().assert().isEqualTo(path)
    }

    private fun Answer.assertCode(status: Int, code: String) {
        this.status.assert().isEqualTo(status)
        contentType.assert().isEqualTo("application/problem+json")
        body!!["code"].asString().assert().isEqualTo(code)
    }

    private companion object {
        /** More commits than a state read replays by default, past the snapshot of version 10. */
        const val LONG = 10_050
        const val MAX_REPLAY = KernelStateReads.DEFAULT_MAX_REPLAY

        /**
         * The streams a read of the history reads to catch a snapshot at its log's head up: its own, read once more
         * for the time and operator of its commit.
         */
        const val CAUGHT_UP = 2
    }
}
