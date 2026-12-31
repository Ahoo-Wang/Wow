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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.read.StateHandler
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test

/** `GET …/{id}/state?at=` and `GET …/{id}/state/trace` (decision D40). */
class HistoryRoutesTest {
    private val node = HttpNode()
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")

    /** Commits [body] to `add-item` at [at] ms as [user]. */
    private fun add(body: String, at: Long, user: String = "alice") {
        node.now = { at }
        node.post("/shop/cart/c-1/add-item", body, user).status.assert().isEqualTo(200)
    }

    /** Three items added by alice at 1000, 2000 and 3000 ms. */
    private fun history() {
        add("""{"sku":"apple"}""", 1000)
        add("""{"sku":"pear","quantity":2}""", 2000)
        add("""{"sku":"plum","quantity":3}""", 3000)
    }

    private fun at(instant: String, user: String? = "alice", headers: Map<String, String> = emptyMap()): Answer =
        node.client.get().uri("/shop/cart/c-1/state?at={at}", instant).headers { http ->
            user?.let { http.set("X-User", it) }
            headers.forEach { (name, value) -> http.set(name, value) }
        }.answer()

    @Test
    fun `a state at a time is the one after the last commit by then, its version in its ETag`() {
        history()
        val answer = at("1970-01-01T00:00:02.999Z")
        answer.status.assert().isEqualTo(200)
        answer.headers.eTag!!.matches(Regex("\"2-[0-9a-f]{16}\"")).assert().isTrue()
        answer.body!!["version"].asInt().assert().isEqualTo(2)
        answer.body!!["state"]["items"].asInt().assert().isEqualTo(3)
        answer.body!!["ownerId"].asString().assert().isEqualTo("alice")
        // Exact boundaries: a commit is in the state from its millisecond on.
        at("1970-01-01T00:00:01Z").body!!["version"].asInt().assert().isEqualTo(1)
        at("1970-01-01T00:00:03Z").body!!["version"].asInt().assert().isEqualTo(3)
        // An offset names the same instant.
        at("1970-01-01T08:00:02+08:00").body!!["version"].asInt().assert().isEqualTo(2)
        at(
            "1970-01-01T00:00:02Z",
            headers = mapOf("If-None-Match" to answer.headers.eTag!!)
        ).status.assert().isEqualTo(304)
    }

    @Test
    fun `a state at a time is read from a snapshot committed by then`() {
        history()
        runBlocking {
            // A snapshot claiming more items than the log holds shows it is the one read.
            val state = Cart().apply { items = 30 }
            val second = node.log.read(ref, 2, 2).toList().single()
            node.snapshots.save(
                EventCodec().snapshotOf(
                    cartModel,
                    ref,
                    state,
                    2,
                    second.scope,
                    1000L,
                    second.commitTime,
                    appendId = second.appendId,
                    operator = second.operator,
                ),
            )
        }
        at("1970-01-01T00:00:03Z").body!!["state"]["items"].asInt().assert().isEqualTo(33)
        at("1970-01-01T00:00:01Z").body!!["state"]["items"].asInt().assert().isEqualTo(1)
    }

    @Test
    fun `a time before the first commit is 404, one that is not an instant 400`() {
        history()
        at("1970-01-01T00:00:00.999Z").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        at("yesterday").assertCode(400, FrameworkCodes.QUERY_INVALID)
        at("1970-01-01T00:00:01").assertCode(400, FrameworkCodes.QUERY_INVALID)
        node.get(
            "/shop/cart/c-1/state?version=1&at=1970-01-01T00:00:01Z"
        ).assertCode(400, FrameworkCodes.QUERY_INVALID)
    }

    @Test
    fun `a state at a time outside the caller's scope is not found (Q-5)`() {
        history()
        at("1970-01-01T00:00:02Z", user = "bob").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        at("1970-01-01T00:00:02Z", user = null).assertCode(401, FrameworkCodes.AUTH_UNAUTHENTICATED)
    }

    @Test
    fun `a state at a time after a deletion is the deleted one`() {
        history()
        node.now = { 4000 }
        node.client.delete().uri("/shop/cart/c-1").header("X-User", "alice").answer().status.assert().isEqualTo(200)
        at("1970-01-01T00:00:03.5Z").body!!["deleted"].asBoolean().assert().isFalse()
        val deleted = at("1970-01-01T00:00:04Z").body!!
        deleted["deleted"].asBoolean().assert().isTrue()
        deleted["version"].asInt().assert().isEqualTo(4)
    }

    @Test
    fun `a trace gives each commit with its events and the state after it`() {
        history()
        val answer = node.get("/shop/cart/c-1/state/trace")
        answer.status.assert().isEqualTo(200)
        answer.contentType.assert().isEqualTo("application/json")
        val body = answer.body!!
        body["ref"]["id"].asString().assert().isEqualTo("c-1")
        val commits = body["commits"]
        commits.size().assert().isEqualTo(3)
        body.has("next").assert().isTrue()
        body["next"].isNull.assert().isTrue()
        val second = commits[1]
        second["aggregateId"].asString().assert().isEqualTo("c-1")
        second["tenantId"].asString().assert().isEqualTo(TENANT)
        second["version"].asInt().assert().isEqualTo(2)
        second["commitTime"].asLong().assert().isEqualTo(2000L)
        second["commandType"].asString().assert().isEqualTo("shop.cart.AddItem")
        second["events"][0]["name"].asString().assert().isEqualTo("shop.cart.ItemAdded")
        second["events"][0]["revision"].asInt().assert().isEqualTo(1)
        second["events"][0]["body"]["sku"].asString().assert().isEqualTo("pear")
        second["state"]["items"].asInt().assert().isEqualTo(3)
        second["ownerId"].asString().assert().isEqualTo("alice")
        second["spaceId"].isNull.assert().isTrue()
        second.has("scope").assert().isFalse()
        second["access"]["owner"].asString().assert().isEqualTo("alice")
        second["access"]["space"].isNull.assert().isTrue()
        second["deleted"].asBoolean().assert().isFalse()
        commits[2]["state"]["items"].asInt().assert().isEqualTo(6)
    }

    private fun assertTraceMatchesEvents(traceCommits: tools.jackson.databind.JsonNode, queriedStreams: tools.jackson.databind.JsonNode) {
        traceCommits.size().assert().isEqualTo(2)
        queriedStreams.size().assert().isEqualTo(2)
        for (index in 0 until 2) {
            val traced = traceCommits[index]
            val stream = queriedStreams[index]
            val streamNames = stream.propertyNames().asSequence().toSet()
            val traceNames = traced.propertyNames().asSequence().toSet()
            traceNames.assert().isEqualTo(streamNames + setOf("deleted", "state"))
            streamNames.forEach { name ->
                traced[name].assert().describedAs("commit[$index].$name").isEqualTo(stream[name])
            }
            traced["deleted"].asBoolean().assert().isFalse()
            traced["state"]["items"].asInt().assert().isEqualTo(if (index == 0) 1 else 3)
        }
    }

    private fun governedTraceNode(): HttpNode {
        val tier = AccessAttribute.single<Cart, String>("tier", String::class.java)
        val base = queryManifest()
        val governedManifest = base.copyWith(
            contexts = base.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            access = listOf(AccessAttributeManifest("tier", AccessAttributeManifest.Type.STRING)),
                        )
                    },
                )
            },
        )
        return HttpNode(
            manifest = governedManifest,
            cart = { commands ->
                aggregate<Cart>(CONTEXT, "cart") {
                    ownership(Ownership.OWNER)
                    lifecycle(*cartLifecycle(Ownership.OWNER).mapNotNull(Lifecycle.COMMANDS::get).toTypedArray())
                    initial { Cart() }
                    access(tier) { if (it.items > 1) "gold" else "silver" }
                    decide<OpenCart>(Creation.REQUIRED) { _, body ->
                        commands += command
                        Decision.events(CartOpened(body.note))
                    }
                    decide<AddItem>(Creation.ALLOWED) { _, body ->
                        commands += command
                        Decision.events(ItemAdded(body.sku, body.quantity))
                    }
                    decide<Checkout> { _, _ ->
                        commands += command
                        Decision.NoOp
                    }
                    alias<Checkout>("$CONTEXT.cart.CloseCart")
                    evolve<CartOpened> { note = it.note }
                    evolve<ItemAdded> { items += it.quantity }
                }
            },
            queries = { log ->
                HttpQueries(
                    events = listOf(cartEvents(log, manifest = governedManifest)),
                    displayShared = true,
                )
            },
        )
    }

    @Test
    fun `a trace commit matches the events query record on every shared member (#8557)`() {
        val queried = QueryNode()
        queried.http.now = { 1000L }
        queried.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", "alice").status.assert().isEqualTo(200)
        queried.http.now = { 2000L }
        queried.http.post("/shop/cart/c-1/add-item", """{"sku":"pear","quantity":2}""", "alice")
            .status.assert().isEqualTo(200)

        val traceAnswer = queried.http.get("/shop/cart/c-1/state/trace", "alice")
        traceAnswer.status.assert().isEqualTo(200)
        val eventsAnswer = queried.http.post(
            "/shop/cart/events/query",
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"version","direction":"asc"}]}""",
            "alice",
        )
        eventsAnswer.status.assert().isEqualTo(200)
        assertTraceMatchesEvents(traceAnswer.body!!["commits"], eventsAnswer.body!!["list"])
    }

    @Test
    fun `a trace commit matches the events query record with declared access attributes and a space (#8557)`() {
        val governed = governedTraceNode()
        val headers = mapOf("X-Spaces" to "s-1", "Wow-Space" to "s-1")
        governed.now = { 1000L }
        governed.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", "alice", headers).status.assert().isEqualTo(200)
        governed.now = { 2000L }
        governed.post("/shop/cart/c-1/add-item", """{"sku":"pear","quantity":2}""", "alice", headers)
            .status.assert().isEqualTo(200)

        val traceAnswer = governed.get("/shop/cart/c-1/state/trace", "alice", headers)
        traceAnswer.status.assert().isEqualTo(200)
        val eventsAnswer = governed.post(
            "/shop/cart/events/query",
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"version","direction":"asc"}]}""",
            "alice",
            headers,
        )
        eventsAnswer.status.assert().isEqualTo(200)
        val traceCommits = traceAnswer.body!!["commits"]
        assertTraceMatchesEvents(traceCommits, eventsAnswer.body!!["list"])
        for (index in 0 until 2) {
            val traced = traceCommits[index]
            traced["ownerId"].asString().assert().isEqualTo("alice")
            traced["spaceId"].asString().assert().isEqualTo("s-1")
            traced["access"]["owner"].asString().assert().isEqualTo("alice")
            traced["access"]["space"].asString().assert().isEqualTo("s-1")
            traced["access"]["tier"].asString().assert().isEqualTo(if (index == 0) "silver" else "gold")
        }
    }

    @Test
    fun `a trace takes a range and a limit`() {
        history()
        fun page(query: String): Pair<List<Int>, Int?> {
            val body = node.get("/shop/cart/c-1/state/trace?$query").body!!
            body.has("next").assert().describedAs(query).isTrue()
            val versions = body["commits"].values().map { it["version"].asInt() }
            val next = body["next"].takeUnless { it.isNull }?.asInt()
            return versions to next
        }
        page("from=2").assert().isEqualTo(listOf(2, 3) to null)
        page("to=2").assert().isEqualTo(listOf(1, 2) to null)
        page("from=2&to=2").assert().isEqualTo(listOf(2) to null)
        page("limit=2").assert().isEqualTo(listOf(1, 2) to 3)
        page("from=1&to=2&limit=1").assert().isEqualTo(listOf(1) to 2)
        page("from=2&to=2&limit=1").assert().isEqualTo(listOf(2) to null)
        page("from=3&limit=${StateHandler.MAX_TRACE_LIMIT}").assert().isEqualTo(listOf(3) to null)
    }

    @Test
    fun `a trace pages a history of exactly limit commits to an empty page with null next, while missing or hidden aggregates stay 404`() {
        history()
        // A history of exactly `limit` commits answers `next: null` at its head, and asking past the head answers
        // 200 with an empty page and `next: null` rather than 404.
        val exact = node.get("/shop/cart/c-1/state/trace?from=1&limit=3")
        exact.status.assert().isEqualTo(200)
        exact.body!!["commits"].values().map { it["version"].asInt() }.assert().isEqualTo(listOf(1, 2, 3))
        exact.body!!["next"].isNull.assert().isTrue()

        val pastHead = node.get("/shop/cart/c-1/state/trace?from=4&limit=3")
        pastHead.status.assert().isEqualTo(200)
        pastHead.contentType.assert().isEqualTo("application/json")
        pastHead.body!!["ref"]["id"].asString().assert().isEqualTo("c-1")
        pastHead.body!!["commits"].isEmpty.assert().isTrue()
        pastHead.body!!.has("next").assert().isTrue()
        pastHead.body!!["next"].isNull.assert().isTrue()

        // Multi-page walk over an exact multiple of `limit` (4 commits, limit 2).
        add("""{"sku":"fig","quantity":4}""", 4000)
        val walked = mutableListOf<Int>()
        var from: Int? = 1
        var pages = 0
        while (from != null) {
            val answer = node.get("/shop/cart/c-1/state/trace?from=$from&limit=2")
            answer.status.assert().isEqualTo(200)
            walked += answer.body!!["commits"].values().map { it["version"].asInt() }
            from = answer.body!!["next"].takeUnless { it.isNull }?.asInt()
            pages++
        }
        walked.assert().isEqualTo(listOf(1, 2, 3, 4))
        pages.assert().isEqualTo(2)
        val afterWalk = node.get("/shop/cart/c-1/state/trace?from=5&limit=2")
        afterWalk.status.assert().isEqualTo(200)
        afterWalk.body!!["commits"].isEmpty.assert().isTrue()
        afterWalk.body!!["next"].isNull.assert().isTrue()

        // Missing and hidden aggregates remain 404 even when `from` would be past the head.
        node.get("/shop/cart/c-2/state/trace?from=1").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-2/state/trace?from=5").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-1/state/trace?from=1", user = "bob").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-1/state/trace?from=5", user = "bob").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `a trace of a missing aggregate is 404, a parameter that is not one 400`() {
        history()
        node.get("/shop/cart/c-2/state/trace").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-2/state/trace?from=4").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        listOf(
            "from=0",
            "from=one",
            "from=3&to=2",
            "to=0",
            "limit=0",
            "limit=${StateHandler.MAX_TRACE_LIMIT + 1}",
        ).forEach { query ->
            node.get("/shop/cart/c-1/state/trace?$query").assertCode(400, FrameworkCodes.QUERY_INVALID)
        }
    }

    @Test
    fun `a trace is read in the caller's scope, by the aggregate's latest state`() {
        history()
        node.get("/shop/cart/c-1/state/trace", user = "bob").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-1/state/trace", user = null).assertCode(401, FrameworkCodes.AUTH_UNAUTHENTICATED)
        node.now = { 4000 }
        node.post("/shop/cart/c-1/wow.lifecycle.transfer-owner", """{"ownerId":"bob"}""").status.assert().isEqualTo(200)
        // Bob holds the cart from version 4 on: its whole history is read as the cart is now, his (D390).
        node.get("/shop/cart/c-1/state/trace?from=4", user = "bob").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state/trace?from=3", user = "bob").body!!["commits"].size().assert().isEqualTo(2)
        node.get("/shop/cart/c-1/state?version=1", user = "bob").status.assert().isEqualTo(200)
        // Alice no longer sees the cart: she is checked on its latest state before its log is replayed (review R4-Q,
        // Q-1), so even the commits she held are not found for her.
        node.get("/shop/cart/c-1/state/trace?to=3").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        node.get("/shop/cart/c-1/state/trace").assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        val trace = node.get("/shop/cart/c-1/state/trace?from=4", user = "bob").body!!["commits"][0]
        trace["events"][0]["name"].asString().assert().isEqualTo(Lifecycle.OWNER_TRANSFERRED)
        trace["events"][0]["body"]["ownerId"].asString().assert().isEqualTo("bob")
    }

    private fun Answer.assertCode(status: Int, code: String) {
        this.status.assert().isEqualTo(status)
        contentType.assert().isEqualTo("application/problem+json")
        body!!["code"].asString().assert().isEqualTo(code)
    }
}
