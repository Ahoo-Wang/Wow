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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.query.policy.QueryPolicy
import org.junit.jupiter.api.Test

/**
 * A row the query policies hide from the snapshot queries is hidden from the reads by id too (review A3-11): the
 * state, a version of it, its trace and a read of a minimum version. The policy here hides a cart of two items from every caller but the admin.
 */
class StateVisibilityRoutesTest {
    private val hideTwoItems = QueryPolicy { caller, _ ->
        if (caller.subject == "admin") MatchAllFilter else NotEqualFilter(QueryField("state.items"), 2)
    }
    private val node = QueryNode(policies = listOf(hideTwoItems))

    private fun cart(id: String, quantity: Int, node: QueryNode = this.node) {
        node.http.post(
            "/shop/cart/$id/add-item",
            """{"sku":"apple","quantity":$quantity}""",
            user = "admin",
            headers = mapOf("X-Tenant-Level" to "true")
        )
            .status.assert().isEqualTo(200)
        runBlocking {
            val state = Cart().apply { items = quantity }
            node.http.snapshots.save(
                EventCodec().snapshotOf(cartModel, cartType.ref(TENANT, id), state, 1, Scope.NONE, 1L, 1L)
            )
        }
    }

    private fun Answer.assertNotFound() {
        status.assert().describedAs(body.toString()).isEqualTo(404)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `a state the policies hide is not found, by id, version, time and trace`() {
        cart("c-one", 1)
        cart("c-two", 2)
        val user = "alice"
        val tenantLevel = mapOf("X-Tenant-Level" to "true")
        node.http.get("/shop/cart/c-one/state", user, tenantLevel).status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-one/state?version=1", user, tenantLevel).status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-one/state/trace", user, tenantLevel).status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-one/state?minVersion=1", user, tenantLevel).status.assert().isEqualTo(200)

        node.http.streamsRead.set(0)
        node.http.get("/shop/cart/c-two/state", user, tenantLevel).assertNotFound()
        node.http.get("/shop/cart/c-two/state?minVersion=1", user, tenantLevel).assertNotFound()
        // The policies refuse the caller on the snapshot, before the log is replayed (review R4-Q, Q-1).
        node.http.streamsRead.get().assert().isZero()
        node.http.get("/shop/cart/c-two/state?version=1", user, tenantLevel).assertNotFound()
        node.http.get("/shop/cart/c-two/state?at=2100-01-01T00:00:00Z", user, tenantLevel).assertNotFound()
        node.http.get("/shop/cart/c-two/state/trace", user, tenantLevel).assertNotFound()
        // A read of its history refuses the caller on the snapshot caught up with the log (#7645), before any of the
        // history is replayed: at the log's head, the catch-up reads the snapshot's own stream, once more for the
        // time and operator of its commit.
        node.http.streamsRead.get().assert().isEqualTo(3 * 2)
        // The caller the policy lets through reads it.
        node.http.get("/shop/cart/c-two/state", "admin", tenantLevel).status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-two/state/trace", "admin", tenantLevel).status.assert().isEqualTo(200)
    }

    @Test
    fun `before its first snapshot an aggregate's state follows the same rule, on the state its log holds`() {
        val tenantLevel = mapOf("X-Tenant-Level" to "true")
        listOf("c-one" to 1, "c-two" to 2).forEach { (id, quantity) ->
            node.http.post("/shop/cart/$id/add-item", """{"sku":"apple","quantity":$quantity}""", "admin", tenantLevel)
                .status.assert().isEqualTo(200)
        }
        // No snapshot is written: the state the log holds decides (review R2.3-6), for the state read too (D246).
        node.http.get("/shop/cart/c-two/state", "admin", tenantLevel).status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-two/state", "alice", tenantLevel).assertNotFound()
        node.http.get("/shop/cart/c-one/state", "alice", tenantLevel).status.assert().isEqualTo(200)
    }

    @Test
    fun `without snapshot queries the policies still hide the state`() {
        // Review R3.3-3: the cart's snapshots are not queried, so its policies are evaluated on its state alone.
        val unqueried = QueryNode(policies = listOf(hideTwoItems), snapshots = { null })
        cart("c-one", 1, unqueried)
        cart("c-two", 2, unqueried)
        val tenantLevel = mapOf("X-Tenant-Level" to "true")
        unqueried.http.get("/shop/cart/c-one/state", "alice", tenantLevel).status.assert().isEqualTo(200)
        unqueried.http.get("/shop/cart/c-two/state", "alice", tenantLevel).assertNotFound()
        unqueried.http.get("/shop/cart/c-two/state", "admin", tenantLevel).status.assert().isEqualTo(200)
        unqueried.query("""{"kind":"list","filter":{"op":"match-all"}}""", "admin", headers = tenantLevel)
            .status.assert().isEqualTo(404)
    }

    /** A policy, not the scope, that hides a cart of two or of three items from every caller but the admin. */
    private val twoOrThreeHidden = QueryNode(
        policies = listOf(
            QueryPolicy { caller, _ ->
                if (caller.subject == "admin") MatchAllFilter else NotInFilter(QueryField("state.items"), listOf(2, 3))
            },
        ),
    )

    /** Cart [id] with one commit of each of [quantities], its snapshot behind them at version 1. */
    private fun lagging(id: String, vararg quantities: Int) {
        quantities.forEach { quantity ->
            twoOrThreeHidden.http
                .post("/shop/cart/$id/add-item", """{"sku":"apple","quantity":$quantity}""", "admin", TENANT_LEVEL)
                .status.assert().isEqualTo(200)
        }
        val state = Cart().apply { items = quantities.first() }
        runBlocking {
            twoOrThreeHidden.http.snapshots.save(
                EventCodec().snapshotOf(cartModel, cartType.ref(TENANT, id), state, 1, Scope.NONE, 1L, 1L)
            )
        }
    }

    private fun readAtVersion2(id: String, user: String = "alice") =
        twoOrThreeHidden.http.get("/shop/cart/$id/state?minVersion=2", user, TENANT_LEVEL)

    private fun Answer.assertItems(items: Int) {
        status.assert().describedAs(body.toString()).isEqualTo(200)
        body!!["version"].asInt().assert().isEqualTo(2)
        body["state"]["items"].asInt().assert().isEqualTo(items)
    }

    @Test
    fun `a caller the snapshot hides is answered by the policy's verdict on the state caught up`() {
        // Hidden on the snapshot (two items), the caller is caught up with the log once.
        lagging("c-shown-head", 2, 2)
        lagging("c-hidden-head", 2, 1)
        readAtVersion2("c-shown-head").assertItems(4)
        readAtVersion2("c-hidden-head").assertNotFound()
        // The policy hid it, not the scope: the caller it lets through reads it.
        readAtVersion2("c-hidden-head", "admin").assertItems(3)
    }

    @Test
    fun `a caller the snapshot shows is answered by the policy's verdict on the state the wait ends at`() {
        // Shown on the snapshot (one item) and below the version, the caller waits; the wait ends at the log's head.
        lagging("c-waited-shown", 1, 3)
        lagging("c-waited-hidden", 1, 1)
        readAtVersion2("c-waited-shown").assertItems(4)
        readAtVersion2("c-waited-hidden").assertNotFound()
        readAtVersion2("c-waited-hidden", "admin").assertItems(2)
    }

    private companion object {
        val TENANT_LEVEL = mapOf("X-Tenant-Level" to "true")
    }
}
