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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.read.CommittedStateReads
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds

/**
 * End-to-end stale snapshot verification through [me.ahoo.wow.query.engine.ReadFacade], the HTTP state routes, and
 * [InProcessQueryApi] (#8768, #8771):
 * - `?minVersion=` and `snapshots<T>().state(id, minVersion)` never short-circuit on an unverified stale snapshot;
 * - history reads (`?version=`, `?at=`, `/state/trace`) over an empty log with a stale snapshot answer 404 rather than
 *   adopting the stale snapshot as `head`.
 */
class StaleSnapshotStateRoutesTest {
    private val ref = cartType.ref(TENANT, "c-1")
    private val codec = EventCodec()
    private val alice = Caller(tenantId = TENANT, scope = Scope("alice", null), subject = "alice")

    private fun stack(): Pair<HttpNode, InProcessQueryApi> {
        val engine = QueryEngine.Builder(queryManifest())
            .snapshots(InMemoryQueryStorage()) { it == cartType }
            .build()
        val node = HttpNode(manifest = queryManifest(), minVersionWait = 40.milliseconds) {
            HttpQueries.of(engine, displayShared = true)
        }
        val api = InProcessQueryApi(
            engine,
            ReadModels(listOf(ReadModels.Model(cartType, Cart::class.java))),
            latest = CommittedStateReads { node.reads },
        )
        return node to api
    }

    private fun saveStaleSnapshot(node: HttpNode, version: Int, items: Int) = runBlocking {
        val state = Cart().apply { this.items = items }
        node.snapshots.save(
            codec.snapshotOf(
                cartModel,
                ref,
                state,
                version,
                Scope("alice"),
                firstEventTime = 500L,
                lastEventTime = 99_000L,
                appendId = "append-lost",
            ),
        )
    }

    @Test
    fun `minVersion over HTTP and in process never returns an unverified stale snapshot`() {
        val (node, api) = stack()
        // New history has 3 items (1 + 1 + 1); stale snapshot at v3 from lost history holds 300 items.
        node.addItems(ref, 3)
        saveStaleSnapshot(node, version = 3, items = 300)

        val http = node.get("/shop/cart/c-1/state?minVersion=3", user = "alice")
        http.status.assert().isEqualTo(200)
        val httpBody = checkNotNull(http.body)
        httpBody["version"].asInt().assert().isEqualTo(3)
        httpBody["state"]["items"].asInt().assert().isEqualTo(3)

        val inProcess = runBlocking { api.of(alice).snapshots<Cart>().state("c-1", minVersion = 3) }
        inProcess!!.version.assert().isEqualTo(3)
        inProcess.state.items.assert().isEqualTo(3)
    }

    @Test
    fun `minVersion over a shorter log with a stale snapshot ahead of it answers 409 with the log's version`() {
        val (node, api) = stack()
        // Log restored to v2 (2 items); stale snapshot at v3 holds 300 items.
        node.addItems(ref, 2)
        saveStaleSnapshot(node, version = 3, items = 300)

        val http = node.get("/shop/cart/c-1/state?minVersion=3", user = "alice")
        http.status.assert().isEqualTo(409)
        val httpBody = checkNotNull(http.body)
        httpBody["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED)
        httpBody["version"].asInt().assert().isEqualTo(2)

        val behind = assertThrows<MinVersionNotReachedException> {
            runBlocking { api.of(alice).snapshots<Cart>().state("c-1", minVersion = 3) }
        }
        behind.version.assert().isEqualTo(2)
    }

    @Test
    fun `history and minVersion reads over an empty log with a stale snapshot answer 404 instead of stale head`() {
        val (node, api) = stack()
        // Log restored before aggregate creation (empty log); stale v3 snapshot remains in the store.
        saveStaleSnapshot(node, version = 3, items = 300)

        listOf(
            "/shop/cart/c-1/state?minVersion=3",
            "/shop/cart/c-1/state?version=1",
            "/shop/cart/c-1/state?at=1970-01-01T00:00:05Z",
            "/shop/cart/c-1/state/trace",
            "/shop/cart/c-1/state/trace?from=5",
        ).forEach { path ->
            val answer = node.get(path, user = "alice")
            answer.status.assert().describedAs(path).isEqualTo(404)
            answer.body!!["code"].asString().assert().describedAs(path).isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        }

        runBlocking { api.of(alice).snapshots<Cart>().state("c-1", minVersion = 3) }.assert().isNull()
    }
}
