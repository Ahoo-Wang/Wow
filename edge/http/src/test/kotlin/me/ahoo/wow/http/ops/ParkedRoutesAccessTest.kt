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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** Who may see and act on a parked entry, and what an action answers a caller that may change it but not read it. */
class ParkedRoutesAccessTest : ParkedRoutesFixtures() {
    /** Each action, with what its body holds besides the entry's name and its parking. */
    private val changes = mapOf(
        OpsPaths.RETRY to "",
        OpsPaths.SKIP to "",
        OpsPaths.MARK_RECOVERABLE to """"recoverable":"unrecoverable",""",
        OpsPaths.APPLY_RETRY_SPEC to """"maxRetries":2,""",
    )

    /** [action] on the parking [parkingId] of the entry of the same name. */
    private fun WebTestClient.change(action: String, parkingId: String = parkingOf(action)): Answer =
        act(action, action, changes.getValue(action) + names(parkingId))

    /** Asserts that nothing [answer] says tells what the entry holds, which parking it is included. */
    private fun assertTellsNothing(answer: Answer) {
        "${answer.body}".assert()
            .doesNotContain("failed", "fromVersion", "retrySpec", "\"status\"", "$FAILED_AT", "park-")
    }

    /** Asserts that [answer] is a 200 that names the entry of [id] as the request did, and holds no other member. */
    private fun assertNamesAlone(answer: Answer, id: String) {
        answer.status.assert().isEqualTo(200)
        val body = answer.body!!
        body.propertyNames().toList().assert().containsExactlyInAnyOrder("subscription", "aggregate")
        body["subscription"].asString().assert().isEqualTo(KEY)
        body["aggregate"].properties().associate { (name, value) -> name to value.asString() }.assert()
            .isEqualTo(mapOf("context" to "shop", "name" to "cart", "tenantId" to TENANT, "id" to id))
        assertTellsNothing(answer)
    }

    @Test
    fun `an action permitted to a caller whose read of the entry is not tells nothing of what it holds`(): Unit =
        runBlocking {
            changes.keys.forEach { park(it) }
            // The aggregate is the caller's to read and to change; the operator's read of its entry is not granted.
            val client = client(
                decides = CommandAuthorizer.operational { _, action ->
                    if (action.type.name == OpsPaths.READ) Authorization.Denied("No reads.") else Authorization.Allowed
                },
            )
            client.read(OpsPaths.RETRY).status.assert().isEqualTo(403)

            changes.keys.forEach { action ->
                val stale = client.change(action, parkingId = "seen-1")
                stale.status.assert().describedAs(action).isEqualTo(409)
                // It says the parking the caller named again, not the one the entry holds.
                stale.body!!["detail"].asString().assert().contains("does not hold the parking seen-1")
                    .doesNotContain("$FAILED_AT", parkingOf(action))
            }
            listOf(OpsPaths.RETRY, OpsPaths.SKIP).forEach { action ->
                val answer = client.change(action)
                answer.status.assert().describedAs(action).isEqualTo(202)
                answer.body!!.propertyNames().toList().assert().containsExactly("outcome")
            }
            ledger.parked(ID, type.ref(TENANT, OpsPaths.SKIP))!!.request.assert().isEqualTo(LedgerRequest.SKIP)
            listOf(OpsPaths.MARK_RECOVERABLE, OpsPaths.APPLY_RETRY_SPEC).forEach { action ->
                assertNamesAlone(client.change(action), action)
            }
            ledger.parked(ID, type.ref(TENANT, OpsPaths.MARK_RECOVERABLE))!!.recoverable.assert()
                .isEqualTo(Recoverable.UNRECOVERABLE)
        }

    @Test
    fun `a store that is out as an action asks whether its entry may be shown fails it with nothing changed`(): Unit =
        runBlocking {
            changes.keys.forEach { park(it) }
            val before = changes.keys.associateWith { ledger.parked(ID, type.ref(TENANT, it)) }
            val client = client(
                access = { _, _, write -> write || throw StorageUnavailableException("The snapshots are out.") },
            )
            changes.keys.forEach { action ->
                val failed = client.change(action)
                failed.status.assert().describedAs(action).isEqualTo(503)
                failed.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
                failed.headers.getFirst("Retry-After").assert().isEqualTo("1")
                ledger.parked(ID, type.ref(TENANT, action)).assert().describedAs(action)
                    .isEqualTo(before.getValue(action))
            }
        }

    @Test
    fun `an action asks for itself first, then whether its caller may read the entry it answers`(): Unit = runBlocking {
        changes.keys.forEach { park(it) }
        val client = client()
        changes.keys.forEach { action ->
            actions.clear()
            client.change(action).status.assert().describedAs(action).isIn(200, 202)
            val asked = actions.map { it.second.type.name }
            asked.assert().describedAs(action).hasSize(2)
            asked.last().assert().isEqualTo(OpsPaths.READ)
            // Refused for itself, it is asked nothing more.
            actions.clear()
            client.act(action, action, names(parkingOf(action)), user = "mallory").status.assert().isEqualTo(403)
            actions.map { it.second.type.name }.assert().containsExactly(asked.first())
        }
    }

    @Test
    fun `the actions are authenticated and authorized`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        val denied = client.act(OpsPaths.SKIP, "a", user = "mallory")
        denied.status.assert().isEqualTo(403)
        denied.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        denied.body!!["detail"].asString().assert().isEqualTo("Mallory may not.")
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
        actions.single().first.assert().isEqualTo("mallory")

        val anonymous = client.act(OpsPaths.RETRY, "a", user = null)
        anonymous.status.assert().isEqualTo(401)
        anonymous.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
        client.post().uri("${OpsPaths.PARKED}/${OpsPaths.RETRY}")
            .header("X-User", "alice").header("Accept", "text/html").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{${named("a")}}").answer().status.assert().isEqualTo(406)
        // Without an authorizer every action is refused, never allowed by default (review A3-3).
        val unauthorized = WebTestClient
            .bindToRouterFunction(
                parkedRoutes(ParkedOps.of(listOf(other)), cartManifest(), null, headerCallers) { _, _ -> null }
            )
            .build()
        val refused = unauthorized.act(OpsPaths.RETRY, "a")
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.body!!["detail"].asString().assert().contains("no CommandAuthorizer")
        // Nor is any read (review R2.3-9).
        unauthorized.read("a").status.assert().isEqualTo(403)
        val list = unauthorized.list()
        list.status.assert().isEqualTo(403)
        list.body!!["detail"].asString().assert().contains("no CommandAuthorizer")
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
    }

    @Test
    fun `a caller sees and acts on its own tenant's entries alone, a cross-scope caller on every tenant's`(): Unit =
        runBlocking {
            park("a")
            ledger.replace(
                null,
                ParkedAggregate.of(ID, type.ref("other", "b"), 0, 1, "b failed", FAILED_AT, parkingId = parkingOf("b")),
            )
            ledger.replace(
                null,
                ParkedAggregate(SubscriptionId("shop", NAME), type.ref("other", "c"), 0, 1, "c failed", FAILED_AT),
            )
            val client = client(other)
            val listed = client.list(""""limit":1""")
            listed.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("a")
            // The page is full, and nothing after it is the caller's: the other tenant's entries are not told of.
            listed.body!!["next"].isNull.assert().isTrue()
            // Nor may it name a position itself, its own entry's even, to look for what comes after it.
            val past = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(listOf("shop", NAME, "shop", "cart", TENANT, "a").joinToString("\u0000").toByteArray())
            client.list(""""after":"$past"""").assertMalformed()
            client.read("b", tenant = "other").status.assert().isEqualTo(404)
            listOf(OpsPaths.RETRY, OpsPaths.SKIP).forEach { action ->
                client.act(action, "b", tenant = "other").status.assert().isEqualTo(404)
            }
            client.act(OpsPaths.MARK_RECOVERABLE, "b", """"recoverable":"unrecoverable"""", tenant = "other")
                .status.assert().isEqualTo(404)
            client.act(OpsPaths.APPLY_RETRY_SPEC, "b", """"maxRetries":0""", tenant = "other").status.assert()
                .isEqualTo(404)
            ledger.parked(SubscriptionId("shop", NAME), type.ref("other", "b"))!!.let {
                it.request.assert().isNull()
                it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
                it.retrySpec.assert().isNull()
            }
            // Refused before it is authorized: the authorizer never hears of another tenant's entry.
            actions.map { it.second.ref.tenantId }.toSet().assert().containsExactly(TENANT)

            val admin = client.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
                .headers {
                    it.set("X-User", "root")
                    it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue("""{"limit":10}""").answer()
            admin.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert()
                .containsExactly("a", "b", "c")
            client.post().uri("${OpsPaths.PARKED}/${OpsPaths.SKIP}")
                .headers {
                    it.set("X-User", "root")
                    it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue("""{${named("b", "other")},${names(parkingOf("b"))}}""").answer()
                .status.assert().isEqualTo(202)
        }

    @Test
    fun `actions never return entry details or the parking held to a caller that may change but not read`(): Unit =
        runBlocking {
            park("w-1")
            val writeOnly = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(other)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = { _, _, write -> write },
                ) { _, _ -> null },
            ).build()

            writeOnly.read("w-1").status.assert().isEqualTo(404)
            val marked = writeOnly.act(OpsPaths.MARK_RECOVERABLE, "w-1", """"recoverable":"unrecoverable"""")
            assertNamesAlone(marked, "w-1")

            val applied = writeOnly.act(OpsPaths.APPLY_RETRY_SPEC, "w-1", """"maxRetries":2""")
            assertNamesAlone(applied, "w-1")
            // Both were done: the answer leaves out what the entry holds, not whether it was changed.
            ledger.parked(ID, type.ref(TENANT, "w-1"))!!.let {
                it.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                it.retrySpec!!.maxRetries.assert().isEqualTo(2)
            }

            val stale = writeOnly.act(OpsPaths.SKIP, "w-1", names("seen-1"))
            stale.status.assert().isEqualTo(409)
            stale.body!!["detail"].asString().assert().contains("seen-1")
                .doesNotContain(FAILED_AT.toString(), parkingOf("w-1"))

            val retried = writeOnly.act(OpsPaths.RETRY, "w-1")
            retried.status.assert().isEqualTo(202)
            retried.body!!["outcome"].asString().assert().isEqualTo("requested")
            retried.body.has("entry").assert().isFalse()
            assertTellsNothing(retried)
        }

    @Test
    fun `an aggregate the caller does not reach answers 404 when hidden and 403 when readable only`(): Unit =
        runBlocking {
            park("a")
            val asked = CopyOnWriteArrayList<Boolean>()
            fun web(authorizer: CommandAuthorizer?, canRead: Boolean = false) = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(other)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = { _, ref, write ->
                        asked += write
                        ref.id != "a" || (!write && canRead)
                    },
                ) { _, _ -> null },
            ).build()
            val client = web(authorizer)
            val acts = mapOf(
                OpsPaths.ENTRY to "",
                OpsPaths.RETRY to "",
                // Refused for what it names before what it leaves out is told: a skip takes its parkingId.
                OpsPaths.SKIP to "",
                OpsPaths.MARK_RECOVERABLE to """"recoverable":"unrecoverable"""",
                OpsPaths.APPLY_RETRY_SPEC to """"maxRetries":0""",
            )
            val before = ledger.parked(ID, type.ref(TENANT, "a"))
            acts.forEach { (action, members) ->
                val hidden = client.act(action, "a", members)
                hidden.status.assert().describedAs(action).isEqualTo(404)
                actions.assert().isEmpty()
                // As the answer of an entry that is not there, but for the name.
                hidden.body!!["detail"].asString().assert().isEqualTo("$KEY has not parked shop.cart/$TENANT/a.")
            }
            asked.assert().containsExactly(false, true, false, true, false, true, false, true, false)

            // When the caller may read but not change the aggregate, actions answer 403 before the authorizer.
            val readOnly = web(authorizer, canRead = true)
            readOnly.read("a").status.assert().isEqualTo(200)
            actions.clear()
            (acts - OpsPaths.ENTRY).forEach { (action, members) ->
                val forbidden = readOnly.act(action, "a", members)
                forbidden.status.assert().describedAs(action).isEqualTo(403)
                forbidden.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                actions.assert().isEmpty()
            }

            val absent = client.read("absent")
            absent.body!!["detail"].asString().assert().isEqualTo("$KEY has not parked shop.cart/$TENANT/absent.")
            absent.body.propertyNames().toList().assert()
                .isEqualTo(client.read("a").body!!.propertyNames().toList())
            ledger.parked(ID, type.ref(TENANT, "a")).assert().isEqualTo(before)

            // Without an authorizer that decides them, each is refused alike whatever is there, another tenant's too.
            asked.clear()
            acts.forEach { (action, members) ->
                listOf(TENANT, "other").forEach { tenant ->
                    val refused = web(null).act(action, "a", members, tenant = tenant)
                    refused.status.assert().describedAs("$action $tenant").isEqualTo(403)
                }
            }
            asked.assert().isEmpty()
        }
}
