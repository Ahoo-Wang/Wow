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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.viewstore.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** What the view store answers over HTTP while its snapshots are rebuilding or behind, on the memory backend. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewStoreFreshnessTest {
    /** The freshness of every snapshot query of the node, in place of what the host samples. */
    class GivenFreshness : ReadFreshnessSource {
        @Volatile
        var signal: FreshnessSignal = FreshnessSignal.CURRENT

        override fun snapshots(type: AggregateType): FreshnessSignal = signal

        override fun events(type: AggregateType): FreshnessSignal = FreshnessSignal.UNKNOWN

        override fun dataset(dataset: QueryDataset): FreshnessSignal = FreshnessSignal.UNKNOWN
    }

    @Configuration(proxyBeanMethods = false)
    class FreshnessConfiguration {
        @Bean
        fun givenFreshness(): GivenFreshness = GivenFreshness()
    }

    private val store = startViewStore(
        "wow.view-store.system-views[0].id" to "all",
        "wow.view-store.system-views[0].definition-id" to "orders",
        "wow.view-store.system-views[0].title" to "All",
        "wow.view-store.system-views[0].config" to RECORD,
        sources = listOf(FreshnessConfiguration::class.java),
    )
    private val freshness = store.context.getBean(GivenFreshness::class.java)

    @BeforeEach
    fun caughtUp() {
        freshness.signal = FreshnessSignal.CURRENT
    }

    @AfterAll
    fun close() {
        store.close()
    }

    private fun create(who: Who, definitionId: String = "orders"): String =
        store.post(
            "/view-store/view/create-view",
            """{"definitionId":"$definitionId","title":"Orders","config":$RECORD}""",
            who,
        ).assertOk().id

    @Test
    fun `while behind, a system view should open, and a hidden view and none should be refused alike`() {
        val stored = create(ADMIN.system)
        val hidden = create(ALICE)
        listOf(FreshnessSignal.LAGGING, FreshnessSignal.REBUILDING).forEach { signal ->
            freshness.signal = signal
            listOf("all", stored).forEach { id ->
                store.get("/view-store/views/$id", BOB).assertOk().json["scope"].asString().assert()
                    .describedAs("$id, $signal").isEqualTo("system")
            }
            val refusals = listOf(hidden, "v-none").map { id ->
                val refused = store.get("/view-store/views/$id", BOB).assertProblem(UNAVAILABLE, STORAGE_UNAVAILABLE)
                listOf("status", "code", "title", "detail").map { refused.json[it] }
            }
            refusals.toSet().assert().describedAs(signal.name).hasSize(1)
            // Its owner's is found, though the snapshots are behind.
            store.get("/view-store/views/$hidden", ALICE).assertOk().json["id"].asString().assert().isEqualTo(hidden)
        }
        caughtUp()
        listOf(hidden, "v-none").forEach { id ->
            store.get("/view-store/views/$id", BOB).assertProblem(NOT_FOUND, "view-store.not-found")
        }
    }

    @Test
    fun `a caller acting as the system owner should be told that a system view may be missing, not that none is`() {
        val stored = create(ADMIN.system)
        listOf(FreshnessSignal.LAGGING, FreshnessSignal.REBUILDING).forEach { signal ->
            freshness.signal = signal
            store.get("/view-store/views/v-none", BOB.system).assertProblem(UNAVAILABLE, STORAGE_UNAVAILABLE)
            listOf("all", stored).forEach { id ->
                store.get("/view-store/views/$id", BOB.system).assertOk().json["id"].asString().assert()
                    .describedAs("$id, $signal").isEqualTo(id)
            }
        }
        listOf(FreshnessSignal.CURRENT, FreshnessSignal.UNKNOWN).forEach { signal ->
            freshness.signal = signal
            store.get("/view-store/views/v-none", BOB.system).assertProblem(NOT_FOUND, "view-store.not-found")
            store.get("/view-store/views/$stored", BOB.system).assertOk()
        }
    }

    @Test
    fun `a definition without a system view should list none, and its saved views, however fresh the snapshots are`() {
        val shared = create(CAROL.shared, "customers")
        val personal = create(BOB, "customers")
        fun systemViews(definitionId: String): Int =
            store.get("/view-store/system-views?definitionId=$definitionId", BOB).assertOk().json["views"].size()
        fun saved(who: Who) = store.post(
            "/view-store/view/snapshot/query",
            """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"customers"}}""",
            who,
        ).assertOk()
        FreshnessSignal.entries.forEach { signal ->
            freshness.signal = signal
            // A client lists them first: refused, they would hide the saved views below.
            systemViews("customers").assert().describedAs(signal.name).isEqualTo(0)
            systemViews("orders").assert().describedAs(signal.name).isGreaterThan(0)
            listOf(BOB.shared to shared, BOB to personal).forEach { (who, id) ->
                val listed = saved(who)
                listed.header(WowHeaders.FRESHNESS).assert().isEqualTo(signal.freshness.wire)
                listed.ids.assert().describedAs(signal.name).containsExactly(id)
            }
        }
    }

    @Test
    fun `every view answered should carry how fresh the snapshots it was read from are`() {
        val stored = create(ADMIN.system)
        val shared = create(CAROL.shared)
        val personal = create(BOB)
        FreshnessSignal.entries.forEach { signal ->
            freshness.signal = signal
            val expected = signal.freshness.wire
            val listed = store.get("/view-store/system-views", BOB).assertOk()
            listed.header(WowHeaders.FRESHNESS).assert().describedAs(signal.name).isEqualTo(expected)
            listed.json["views"].values().map { it["id"].asString() }.assert().describedAs(signal.name)
                .contains("all", stored)
            // None listed is as fresh as the snapshots that hold none.
            val none = store.get("/view-store/system-views?definitionId=none", BOB).assertOk()
            none.json["views"].size().assert().describedAs(signal.name).isEqualTo(0)
            none.header(WowHeaders.FRESHNESS).assert().describedAs(signal.name).isEqualTo(expected)
            // The configured view too: the snapshots may miss one stored over it.
            mapOf("all" to "system", stored to "system", shared to "shared", personal to "personal")
                .forEach { (id, scope) ->
                    val view = store.get("/view-store/views/$id", BOB).assertOk()
                    view.json["id"].asString().assert().isEqualTo(id)
                    view.json["scope"].asString().assert().describedAs("$id, $signal").isEqualTo(scope)
                    view.header(WowHeaders.FRESHNESS).assert().describedAs("$id, $signal").isEqualTo(expected)
                }
        }
        // As the wire says it, whatever the signals are: each of the four was answered above.
        FreshnessSignal.entries.map { it.freshness.wire }.toSet().assert()
            .containsExactlyInAnyOrder("current", "unknown", "rebuilding", "behind")
    }

    @Test
    fun `no refusal should carry a freshness, whatever the snapshots' is`() {
        fun assertNone(path: String, who: Who, status: Int, code: String) =
            store.get(path, who).assertProblem(status, code).header(WowHeaders.FRESHNESS).assert()
                .describedAs("$path, ${freshness.signal}").isNull()
        FreshnessSignal.entries.forEach { signal ->
            freshness.signal = signal
            if (signal == FreshnessSignal.CURRENT || signal == FreshnessSignal.UNKNOWN) {
                assertNone("/view-store/views/v-none", BOB, NOT_FOUND, "view-store.not-found")
            } else {
                // It may be there, and the snapshots miss it.
                assertNone("/view-store/views/v-none", BOB, UNAVAILABLE, STORAGE_UNAVAILABLE)
            }
            listOf("/view-store/system-views", "/view-store/views/all").forEach { path ->
                assertNone(path, BOB.withoutApp, BAD_REQUEST, "view-store.app-required")
            }
        }
    }

    @Test
    fun `a claim refused while behind should commit nothing, and succeed under its request id once caught up`() {
        val view = create(CAROL.shared)
        fun version(): Int = store.get("/view-store/view/$view/state", CAROL.shared).assertOk().json["version"].asInt()
        fun claim() = store.post(
            "/view-store/view/$view/claim-view",
            "{}",
            CAROL.shared,
            mapOf(WowHeaders.REQUEST_ID to "claim-$view"),
        )
        freshness.signal = FreshnessSignal.REBUILDING
        claim().assertProblem(UNAVAILABLE, STORAGE_UNAVAILABLE)
        version().assert().isEqualTo(1)
        freshness.signal = FreshnessSignal.LAGGING
        claim().assertProblem(UNAVAILABLE, STORAGE_UNAVAILABLE)
        version().assert().isEqualTo(1)

        caughtUp()
        claim().assertOk().json["version"].asInt().assert().isEqualTo(2)
    }

    private companion object {
        const val UNAVAILABLE = 503
        const val NOT_FOUND = 404
        const val BAD_REQUEST = 400
        const val STORAGE_UNAVAILABLE = "wow.storage.unavailable"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""

        val ALICE = Who.user("alice")
        val BOB = Who.user("bob")
        val CAROL = Who.user("carol", null, ViewStoreRoles.SHARED_WRITER)
        val ADMIN = Who.user("admin", "(platform)", ViewStoreRoles.SYSTEM_WRITER)
    }
}
