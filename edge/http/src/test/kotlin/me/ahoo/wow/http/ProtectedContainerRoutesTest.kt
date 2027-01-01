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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * Purely `CONFIDENTIAL` array and map containers fold to `[]` / `{}` across `list`, `single`, `GET /state`, and
 * `GET /state/trace` (including event bodies), while mixed containers keep their elements with confidential fields
 * masked (#8800), and `DISPLAY` fields refuse comparison by default (#8457).
 */
class ProtectedContainerRoutesTest {
    private val tenantLevel = mapOf("X-Tenant-Level" to "true")

    private fun containerManifest(): Manifest {
        val base = StateMaskingRoutesTest.sensitiveManifest()

        @Suppress("UNCHECKED_CAST")
        val cart = base.defs.getValue("Cart") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = cart.getValue("properties") as Map<String, Any?>
        val confidential = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val display = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "display"))
        val cards = mapOf(
            "type" to "array",
            "items" to mapOf("type" to "object", "properties" to mapOf("number" to confidential)),
        )
        val wallets = mapOf("type" to "object", "additionalProperties" to confidential)
        val payments = mapOf(
            "type" to "array",
            "items" to mapOf(
                "type" to "object",
                "properties" to mapOf("label" to mapOf("type" to "string"), "number" to confidential),
            ),
        )
        val credentials = mapOf(
            "type" to "array",
            "items" to mapOf(
                "type" to "object",
                "properties" to mapOf("phone" to display, "number" to confidential),
            ),
        )
        val extra = mapOf("cards" to cards, "wallets" to wallets, "payments" to payments, "credentials" to credentials)
        return base.copyWith(defs = base.defs + ("Cart" to (cart + ("properties" to (properties + extra)))))
    }

    private fun cardsJson(count: Int): String =
        (1..count).joinToString(",", "[", "]") { """{"number":"4${"$it".padStart(15, '0')}"}""" }

    private fun walletsJson(count: Int): String =
        (1..count).joinToString(",", "{", "}") { "\"wallet-$it\":\"s3cret-$it\"" }

    private fun save(node: QueryNode, id: String, count: Int) {
        node.storage.save(
            SnapshotRecord(
                ref = cartType.ref(TENANT, id),
                version = 1,
                schemaFingerprint = "fp",
                state = """{"items":1,"note":"cart-$id","cards":${cardsJson(count)},"wallets":${walletsJson(count)},""" +
                    """"payments":[{"label":"p-$id","number":"4111111111111111"}],""" +
                    """"credentials":[{"phone":"13800001111","number":"4222222222222222"}]}""",
                scope = Scope("alice"),
                deleted = false,
                firstEventTime = 1000L,
                lastEventTime = 1001L,
                appendId = "append-1",
            ),
        )
    }

    @Test
    fun `list, single and GET state fold purely confidential arrays and maps while keeping mixed containers`() {
        val node = QueryNode(manifest = containerManifest())
        save(node, "c-1", count = 3)
        save(node, "c-2", count = 1)
        save(node, "c-3", count = 0)

        val list = node.query("""{"kind":"list","filter":{"op":"match-all"}}""", "alice", headers = tenantLevel)
        list.status.assert().isEqualTo(200)
        val rows = list.body!!.get("list")!!.associateBy { it.get("aggregateId")!!.asString() }
        listOf("c-1", "c-2", "c-3").forEach { id ->
            val state = rows.getValue(id).get("state")!!
            state.get("cards")!!.toString().assert().describedAs("list cards $id").isEqualTo("[]")
            state.get("wallets")!!.toString().assert().describedAs("list wallets $id").isEqualTo("{}")
            state.get("payments")!!.size().assert().isEqualTo(1)
            state.get("payments")!!.get(0)!!.get("label")!!.asString().assert().isEqualTo("p-$id")
            state.get("payments")!!.get(0)!!.get("number")!!.asString().assert().isEqualTo("****************")
            state.get("credentials")!!.size().assert().isEqualTo(1)
            state.get("credentials")!!.get(0)!!.get("phone")!!.asString().assert().isEqualTo("***********")
            state.get("credentials")!!.get(0)!!.get("number")!!.asString().assert().isEqualTo("****************")
        }

        val single = node.query(
            """{"kind":"single","filter":{"op":"id","value":"c-1"}}""",
            "alice",
            headers = tenantLevel,
        )
        single.status.assert().isEqualTo(200)
        single.body!!.get("state")!!.get("cards")!!.toString().assert().isEqualTo("[]")
        single.body!!.get("state")!!.get("wallets")!!.toString().assert().isEqualTo("{}")
        single.body!!.get("state")!!.get("payments")!!.size().assert().isEqualTo(1)

        // GET /state uses PayloadMasks over the same SchemaMasker rule.
        node.http.post("/shop/cart/c-1/open-cart", """{"note":"hunter-2048"}""").status.assert().isEqualTo(200)
        runBlocking {
            node.http.snapshots.save(
                EventCodec().snapshotOf(
                    cartModel,
                    cartType.ref(TENANT, "c-1"),
                    """{"items":1,"note":"hunter-2048","cards":${cardsJson(3)},"wallets":${walletsJson(3)},""" +
                        """"payments":[{"label":"primary","number":"4111111111111111"}],""" +
                        """"credentials":[{"phone":"13800001111","number":"4222222222222222"}]}""",
                    1,
                    Scope("alice"),
                    1L,
                    2L,
                    appendId = "append-1",
                    access = emptyMap(),
                    leftOut = emptySet(),
                ),
            )
        }
        val state = node.http.get("/shop/cart/c-1/state", "alice", tenantLevel)
        state.status.assert().isEqualTo(200)
        state.body!!.get("state")!!.get("cards")!!.toString().assert().isEqualTo("[]")
        state.body!!.get("state")!!.get("wallets")!!.toString().assert().isEqualTo("{}")
        state.body!!.get("state")!!.get("payments")!!.size().assert().isEqualTo(1)
        state.body!!.get("state")!!.get("payments")!!.get(0)!!.get("number")!!.asString()
            .assert().isEqualTo("****************")
    }

    @Test
    fun `DISPLAY range and equality filters are refused by default on HTTP query routes`() {
        val node = QueryNode(manifest = containerManifest())
        save(node, "c-1", count = 1)
        listOf(
            """{"kind":"count","filter":{"op":"gt","field":"state.note","value":"a"}}""",
            """{"kind":"count","filter":{"op":"eq","field":"state.note","value":"cart-c-1"}}""",
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"state.note","direction":"asc"}]}""",
        ).forEach { body ->
            val answer = node.query(body, "alice", headers = tenantLevel)
            answer.status.assert().describedAs(body).isEqualTo(400)
            answer.body!!.get("violations")!!.get(0)!!.get("code")!!.asString()
                .assert().describedAs(body).isEqualTo("protected-comparison")
        }
    }

    data class IssueCards(val cards: List<String>, val wallets: Map<String, String>)

    data class CardsIssued(val cards: List<String>, val wallets: Map<String, String>)

    class Wallet {
        var cards: List<String> = emptyList()
        var wallets: Map<String, String> = emptyMap()
    }

    private fun walletManifest(): Manifest {
        val secret = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val holding = mapOf(
            "cards" to mapOf("type" to "array", "items" to secret),
            "wallets" to mapOf("type" to "object", "additionalProperties" to secret),
        )
        val wallet = AggregateManifest(
            name = "wallet",
            state = StateManifest(Manifest.schemaRef("Wallet")),
            commands = listOf(
                CommandManifest(
                    name = "IssueCards",
                    schema = Manifest.schemaRef("IssueCards"),
                    creation = Creation.ALLOWED,
                    routes = CommandRoutes.of(CONTEXT, "wallet", "IssueCards", Creation.ALLOWED),
                ),
            ) + cartLifecycle().map { SystemCommands.lifecycle(CONTEXT, "wallet", it) },
            events = listOf(EventManifest("CardsIssued", schema = Manifest.schemaRef("CardsIssued"))),
        )
        val base = cartManifest()
        val context = base.contexts.single()
        return base.copyWith(
            contexts = listOf(context.copyWith(aggregates = context.aggregates + wallet)),
            defs = base.defs + mapOf(
                "Wallet" to mapOf("type" to "object", "properties" to holding),
                "IssueCards" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "cards" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                        "wallets" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
                    ),
                ),
                "CardsIssued" to mapOf("type" to "object", "properties" to holding),
            ),
        )
    }

    @Test
    fun `GET state and GET state trace fold purely confidential arrays and maps in both state and event bodies`() {
        val walletModel = aggregate<Wallet>(CONTEXT, "wallet") {
            initial { Wallet() }
            decide<IssueCards>(Creation.ALLOWED) { _, body -> Decision.events(CardsIssued(body.cards, body.wallets)) }
            evolve<CardsIssued> {
                cards = it.cards
                wallets = it.wallets
            }
        }
        val node = HttpNode(manifest = walletManifest(), aggregates = listOf(walletModel))
        node.post(
            "/shop/wallet/w-1/issue-cards",
            """{"cards":["s3cret-1","s3cret-2","s3cret-3"],"wallets":{"wallet-1":"s3cret-1","wallet-2":"s3cret-2"}}""",
            "alice",
        ).status.assert().isEqualTo(200)
        node.post(
            "/shop/wallet/w-1/issue-cards",
            """{"cards":["s3cret-9"],"wallets":{"wallet-9":"s3cret-9"}}""",
            "alice",
        ).status.assert().isEqualTo(200)

        val state = node.get("/shop/wallet/w-1/state", "alice")
        state.status.assert().isEqualTo(200)
        state.body!!.get("state")!!.get("cards")!!.toString().assert().isEqualTo("[]")
        state.body!!.get("state")!!.get("wallets")!!.toString().assert().isEqualTo("{}")

        val trace = node.get("/shop/wallet/w-1/state/trace", "alice")
        trace.status.assert().isEqualTo(200)
        val commits = trace.body!!.get("commits")!!
        commits.size().assert().isEqualTo(2)
        commits.forEach { commit ->
            commit.get("state")!!.get("cards")!!.toString().assert().isEqualTo("[]")
            commit.get("state")!!.get("wallets")!!.toString().assert().isEqualTo("{}")
            val body = commit.get("events")!!.get(0)!!.get("body")!!
            body.get("cards")!!.toString().assert().isEqualTo("[]")
            body.get("wallets")!!.toString().assert().isEqualTo("{}")
        }
    }
}
