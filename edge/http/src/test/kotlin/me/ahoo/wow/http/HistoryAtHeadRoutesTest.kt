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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * A read of an aggregate's history (`?version=`, `?at=`, the trace) checks its caller on the aggregate at its log's
 * head (#7645): its latest state caught up with the log once, bounded and without waiting, whatever the snapshot as
 * stored shows, and answers no version after that head.
 *
 * The cart is alice's for versions 1 to 3 and passes to bob at version 4, its snapshot at version 3 lagging behind.
 * Carol never sees it.
 */
class HistoryAtHeadRoutesTest {
    private val ref = cartType.ref(TENANT, "c-1")
    private val gate = CountingGate()

    private fun node(maxReplay: Int = 10) = HttpNode(replayGate = gate, maxReplay = maxReplay)

    /** Alice's cart up to version 3, passed to bob at version 4, its snapshot at version 3 lagging behind. */
    private fun HttpNode.moved() = apply {
        addItems(ref, 3)
        append(transferred(ref, 4, "bob"))
        snapshot(ref, 3)
    }

    private fun HttpNode.read(path: String, user: String) = costOf(gate) { get("/shop/cart/c-1/$path", user) }

    @Test
    fun `a caller the head hides reads none of the history its lagging snapshot shows, at the cost of the catch-up`() {
        val node = node().moved()
        // The latest state is the snapshot as stored, still alice's.
        node.get("/shop/cart/c-1/state").body!!["ownerId"].asString().assert().isEqualTo("alice")
        listOf("alice", "carol").forEach { user ->
            HISTORY.forEach { path ->
                val (answer, cost) = node.read(path, user)
                answer.assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
                // The catch-up alone: its snapshot's load and its one replay, of the snapshot's own stream and the
                // next, read once more for the time and operator of its commit (D348 ⑦). No history is replayed.
                cost.assert().describedAs("$user $path").isEqualTo(ReadCost(3, 1, 1))
            }
        }
    }

    @Test
    fun `a caller the head shows reads the history its lagging snapshot hides, as the aggregate is now`() {
        val node = node().moved()
        node.get("/shop/cart/c-1/state", user = "bob").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        val transfer = node.get("/shop/cart/c-1/state?version=4", user = "bob")
        transfer.status.assert().isEqualTo(200)
        transfer.body!!["version"].asInt().assert().isEqualTo(4)
        transfer.body!!["ownerId"].asString().assert().isEqualTo("bob")
        // A version recorded as alice's is read by bob: the history follows the aggregate's current owner (D390 ④).
        val first = node.get("/shop/cart/c-1/state?version=1", user = "bob").body!!
        first["version"].asInt().assert().isEqualTo(1)
        first["ownerId"].asString().assert().isEqualTo("alice")
        node.get("/shop/cart/c-1/state?at=1970-01-01T00:00:04Z", user = "bob").body!!["version"].asInt()
            .assert().isEqualTo(4)
        node.get("/shop/cart/c-1/state?at=1970-01-01T00:00:02Z", user = "bob").body!!["version"].asInt()
            .assert().isEqualTo(2)
        val commits = node.get("/shop/cart/c-1/state/trace", user = "bob").body!!["commits"]
        commits.values().map { it["version"].asInt() }.assert().containsExactly(1, 2, 3, 4)
        commits[3]["events"][0]["name"].asString().assert().isEqualTo(Lifecycle.OWNER_TRANSFERRED)
        node.get("/shop/cart/c-1/state/trace?to=3", user = "bob").body!!["commits"].size().assert().isEqualTo(3)
    }

    @Test
    fun `a catch-up past the bound leaves a caller the snapshot hides not found, and refuses one it shows`() {
        val node = node(maxReplay = 2)
        // Alice's cart up to version 4, passed to bob at version 5, its snapshot at version 1: three commits behind.
        node.addItems(ref, 4)
        node.append(transferred(ref, 5, "bob"))
        node.snapshot(ref, 1)
        listOf("state?version=2", "state?at=1970-01-01T00:00:02Z", "state/trace?to=2", "state/trace").forEach { path ->
            // The catch-up's load and its replay, which stops past the bound (the snapshot's own stream, the bound's
            // two and the one past it), then the latest state's load: no history is replayed, for any caller.
            listOf("bob", "carol").forEach { user ->
                val (hidden, cost) = node.read(path, user)
                hidden.assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
                cost.assert().describedAs("$user $path").isEqualTo(ReadCost(4, 2, 1))
            }
            // Alice may see the snapshot: never answered on its word, she is told the snapshot lags too far. No
            // parameter of the request causes it, so the violation names none.
            val (tooLong, cost) = node.read(path, "alice")
            tooLong.assertCode(400, FrameworkCodes.QUERY_INVALID)
            tooLong.body!!["detail"].asString().assert().contains("more than 2 commits", "its snapshot lags its log")
            val violation = tooLong.body!!["violations"][0]
            violation["code"].asString().assert().isEqualTo(QueryErrorCodes.REPLAY_TOO_LONG)
            violation["path"].asString().assert().describedAs(path).isEmpty()
            cost.assert().describedAs(path).isEqualTo(ReadCost(4, 2, 1))
        }
    }

    /**
     * A node with alice's cart at version 3, its snapshot at its head, where the cart passes to bob as a read's second
     * replay starts: after alice was checked on version 3 by the catch-up's replay, the first.
     */
    private fun racing() = node().apply {
        addItems(ref, 3)
        snapshot(ref, 3)
        gate.replays.set(0)
        gate.onReplay = { replay -> if (replay == 2) log.append(transferred(ref, 4, "bob")) }
    }

    @Test
    fun `a time read past the head is answered the head the caller was checked on, and reads nothing again`() {
        val node = node(maxReplay = 2)
        node.addItems(ref, 3)
        node.snapshot(ref, 3)
        // A commit and its snapshot land as the time's replay starts, after alice was checked on version 3 by the
        // catch-up's replay, the first: the time's replay, from the snapshot it loaded, reads version 4.
        gate.replays.set(0)
        gate.onReplay = { replay ->
            if (replay == 2) {
                node.log.append(added(ref, 4))
                val state = Cart().apply { items = 4 }
                node.snapshots.save(EventCodec().snapshotOf(cartModel, ref, state, 4, Scope("alice"), 1000L, 4000L, appendId = "append-${ref.id}-4"))
            }
        }
        val answer = node.get("/shop/cart/c-1/state?at=1970-01-01T00:00:05Z")
        answer.status.assert().describedAs(answer.body.toString()).isEqualTo(200)
        answer.body!!["version"].asInt().assert().isEqualTo(3)
        answer.body!!["state"]["items"].asInt().assert().isEqualTo(3)
        // Version 3 is not read a second time: past a snapshot that moved on, that read would replay from version 1,
        // past the bound.
        gate.replays.get().assert().isEqualTo(2)
    }

    @Test
    fun `the internal port's state read of a version is checked at the head too`() {
        val node = node().moved()
        val services = DeclaredServices.resolver(TENANT)
        val routes = WebTestClient.bindToRouterFunction(
            peerReadRoutes(node.manifest, node.gateway, services, node.httpQueries, node.reads),
        ).build()

        // A peer's read sent for [user], an end user, which the internal port reads as that user.
        fun read(path: String, user: String) = routes.get().uri("/shop/cart/c-1/$path").headers {
            it.set(WowHeaders.SERVICE, "basket-service")
            val call = CallContext.of("c", TENANT, Scope(user), Causation("c", "c"), Operator.of(user, TENANT))
            it.set(WowHeaders.CALL, CallHeaders.format(call))
        }.answer()
        read("state?version=4", "alice").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        read("state?version=2", "alice").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        read("state?version=4", "bob").body!!["ownerId"].asString().assert().isEqualTo("bob")
    }

    @Test
    fun `a catch-up that fails unexpectedly is a 500 that says nothing of it, for every caller`() {
        // As an access derivation that throws on the state at the log's head: a replayed state has no stored
        // attributes to fall back on.
        val node = node().moved()
        gate.onReplay = { error("secret derivation failure") }
        listOf("alice", "bob", "carol").forEach { user ->
            val answer = node.get("/shop/cart/c-1/state?version=2", user)
            answer.status.assert().describedAs(user).isEqualTo(500)
            answer.body.toString().assert().doesNotContain("secret")
        }
    }

    @Test
    fun `a commit that lands after the caller was checked is not answered`() {
        val commits = racing().get("/shop/cart/c-1/state/trace").body!!["commits"]
        commits.values().map { it["version"].asInt() }.assert().containsExactly(1, 2, 3)
        // A time past the head reads the state at the head.
        val late = racing().get("/shop/cart/c-1/state?at=1970-01-01T00:00:05Z").body!!
        late["version"].asInt().assert().isEqualTo(3)
        late["ownerId"].asString().assert().isEqualTo("alice")
        // A version past the head was not committed when alice was checked: not found for `?version=`, an empty page
        // with null `next` for a trace, and neither replays the log.
        racing().get("/shop/cart/c-1/state?version=4").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        gate.replays.get().assert().isEqualTo(1)
        val pastHead = racing().get("/shop/cart/c-1/state/trace?from=4")
        pastHead.status.assert().isEqualTo(200)
        pastHead.body!!["commits"].isEmpty.assert().isTrue()
        pastHead.body!!["next"].isNull.assert().isTrue()
        gate.replays.get().assert().isEqualTo(1)
    }

    private fun Answer.assertCode(status: Int, code: String) {
        this.status.assert().describedAs(body.toString()).isEqualTo(status)
        body!!["code"].asString().assert().isEqualTo(code)
    }

    private companion object {
        /** The history reads of the cart: each version, each time and the trace. */
        val HISTORY = listOf(
            "state?version=4",
            "state?version=2",
            "state?at=1970-01-01T00:00:04Z",
            "state?at=1970-01-01T00:00:02Z",
            "state/trace",
            "state/trace?from=2&to=3",
        )
    }
}
