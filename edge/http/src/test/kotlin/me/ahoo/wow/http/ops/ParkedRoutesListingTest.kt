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

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.node.ListingKeys
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.node.ObjectNode
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A listing of the parked entries over HTTP, page by page over the nodes of a service, which share one lease store.
 * What a page holds is [ParkedListingTest]'s.
 */
class ParkedRoutesListingTest : ParkedRoutesFixtures() {
    private val leases = FailingLeases(InMemoryLeaseStore())

    /** The routes of the node [name], whose callers reach every aggregate but those whose id says `hidden`. */
    private fun node(name: String, runtime: SubscriptionRuntime = other): WebTestClient = client(
        runtime,
        access = { _, ref, _ -> "hidden" !in ref.id },
        keys = ListingKeys("shop-service", name, { "$name.internal:7070" }, { listOf(leases) }),
    )

    private suspend fun hide(count: Int) = repeat(count) { park("b-hidden-%04d".format(it)) }

    /** The page after [next], or the first one; [members] its body's besides. */
    private fun WebTestClient.page(next: String?, members: String = """"limit":100"""): Answer =
        list(if (next == null) members else """$members,"after":"$next"""")

    private fun Answer.next(): String? = body!!["next"].takeUnless { it.isNull }?.asString()

    private fun plainCursorOf(id: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(listOf("shop", NAME, "shop", "cart", TENANT, id).joinToString("\u0000").toByteArray())

    @Test
    fun `listing skips hidden entries and never emits a cursor naming an unreadable entry`(): Unit = runBlocking {
        val paymentType = AggregateType("shop", "payment")
        ledger.replace(null, ParkedAggregate(ID, paymentType.ref(TENANT, "p-secret"), 0, 1, "secret", FAILED_AT))
        park("c-1")
        park("c-2")
        val web = client(
            decides = CommandAuthorizer.operational { _, action ->
                if (action.ref.type == paymentType) Authorization.Denied("No payments.") else Authorization.Allowed
            },
        )

        // The first page of one shows c-1 and says there is more, in a cursor that tells nothing of any entry.
        val first = web.list(""""limit":1""")
        first.status.assert().isEqualTo(200)
        first.ids().assert().containsExactly("c-1")
        val firstNext = first.next()!!
        String(Base64.getUrlDecoder().decode(firstNext), Charsets.ISO_8859_1).assert()
            .doesNotContain("p-secret", "payment", NAME)

        // The second shows c-2, and tells nothing of the payment after it.
        val second = web.list(""""limit":1,"after":"$firstNext"""")
        second.status.assert().isEqualTo(200)
        second.ids().assert().containsExactly("c-2")
        second.next().assert().isNull()

        // A caller who can read nothing gets an empty page and null next when ledger is exhausted.
        val none = client(other).list(""""limit":1""", user = "mallory")
        none.status.assert().isEqualTo(200)
        none.ids().assert().isEmpty()
        none.next().assert().isNull()
    }

    @Test
    fun `a caller that sends each page to another node is shown what follows any number of hidden entries`(): Unit =
        runBlocking {
            // More than a page judges at most, so at least one page in the middle shows nothing.
            park("a-0")
            hide(2_500)
            park("c-1")
            val nodes = listOf(node("node-a"), node("node-b"))
            val shown = ArrayList<String>()
            var next: String? = null
            var requests = 0
            do {
                val page = nodes[requests++ % nodes.size].page(next)
                page.status.assert().isEqualTo(200)
                shown += page.ids()
                next = page.next()
            } while (next != null)

            shown.assert().containsExactly("a-0", "c-1")
            requests.assert().isBetween(2, 3)
            // The authorizer never hears of an entry whose aggregate the caller does not reach.
            actions.map { it.second.ref.id }.assert().containsExactly("a-0", "c-1")
        }

    @Test
    fun `every cursor the listing did not write is refused alike`(): Unit = runBlocking {
        listOf("a", "b", "c").forEach { park(it) }
        val node = node("node-a")
        val next = node.page(null, """"limit":1""").next()!!
        val altered = next.dropLast(1) + if (next.last() == 'A') 'B' else 'A'
        val unknownKey = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(Base64.getUrlDecoder().decode(next).also { it[1] = (it[1] + 1).toByte() })
        val counted = Base64.getUrlEncoder().withoutPadding().encodeToString("1000".toByteArray())

        val refusals = listOf(altered, unknownKey, plainCursorOf("a"), "p1.$counted", "p1.", "not base64", "AQ")
            .map { node.page(it, """"limit":1""") } + node.page(next, """"limit":1,"subscription":"$KEY"""")

        refusals.forEach { it.assertMalformed() }
        refusals.map { it.body }.distinct().size.assert().isEqualTo(1)
        refusals.first().body!!["detail"].asString().assert().isEqualTo("after is not a cursor of this listing.")
        node.page(next, """"limit":1""").ids().assert().containsExactly("b")
    }

    @Test
    fun `a caller cannot look for a hidden entry with positions of its own`(): Unit = runBlocking {
        hide(1_500)
        val node = node("node-a")
        // Wherever it points, before, among or after them, it is refused alike, and nothing is read for it.
        listOf("a", "b-hidden-0000", "b-hidden-0499", "b-hidden-0500", "b-hidden-1499", "c").forEach { id ->
            node.page(plainCursorOf(id), """"limit":1""").assertMalformed()
        }
        actions.assert().isEmpty()
    }

    @Test
    fun `a node that does not serve what is left of a listing answers 503 with Retry-After, naming nothing`(): Unit =
        runBlocking {
            val added = Subscription(ADDED, SubscriptionFilter("shop")) { }
            val newer =
                SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing, added), options)
            park("a-1")
            ledger.replace(
                null,
                ParkedAggregate(SubscriptionId("shop", ADDED), type.ref(TENANT, "z-1"), 0, 1, "z-1 failed", FAILED_AT),
            )
            val old = node("node-old")
            val new = node("node-new", newer)

            val first = new.page(null, """"limit":1""")
            first.ids().assert().containsExactly("a-1")
            val refused = old.page(first.next(), """"limit":1""")
            refused.status.assert().isEqualTo(503)
            refused.contentType.assert().contains("problem+json")
            refused.headers.getFirst("Retry-After").assert().isEqualTo("1")
            refused.body!!["retry"].asString().assert().isEqualTo("new-request")
            "${refused.body}".assert().doesNotContain(ADDED, "z-1", "shop")
            // Sent again, it reaches a node that serves it, and the listing goes on from where it was.
            val second = new.page(first.next(), """"limit":1""")
            second.ids().assert().containsExactly("z-1")
            second.next().assert().isNull()
        }

    @Test
    fun `a page whose cursor no other node could open is a 503, and the same request is answered later`(): Unit =
        runBlocking {
            listOf("a", "b", "c").forEach { park(it) }
            val node = node("node-a")
            leases.down = true
            val failed = node.page(null, """"limit":1""")
            failed.status.assert().isEqualTo(503)
            failed.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            failed.headers.getFirst("Retry-After").assert().isEqualTo("1")
            failed.body.has("entries").assert().isFalse()

            leases.down = false
            val first = node.page(null, """"limit":1""")
            first.ids().assert().containsExactly("a")
            // Nor is a cursor whose key may be in a store that is out taken for one made up.
            val other = node("node-b")
            leases.down = true
            other.page(first.next(), """"limit":1""").status.assert().isEqualTo(503)
            leases.down = false
            other.page(first.next(), """"limit":1""").ids().assert().containsExactly("b")
        }

    @Test
    fun `an unavailable peer fails list and entry with 503, naming none of its parked entries`(): Unit = runBlocking {
        parkRemote("ord-1")
        // As `HttpQueryApi` words it.
        val unavailable = WowProblemException(
            FrameworkCodes.PEER_UNAVAILABLE,
            503,
            RetryAdvice.NEW_REQUEST,
            1.seconds,
            "The state of ordering.order/$TENANT/ord-1 ended as wow.peer.unavailable: " +
                "No node of ordering could be reached.",
        )
        val web = askingPeer { throw unavailable }

        listOf(web.list(), web.readRemote("ord-1")).forEach { refused ->
            refused.status.assert().isEqualTo(503)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            refused.body["retry"].asString().assert().isEqualTo("new-request")
            refused.headers.getFirst("Retry-After").assert().isEqualTo("1")
            "${refused.body}".assert().doesNotContain("ord-1", "ordering.order", TENANT)
        }
        actions.assert().isEmpty()
    }

    @Test
    fun `an entry whose history its peer cannot read is hidden, and those after it are listed`(): Unit = runBlocking {
        listOf("ord-1", "ord-2", "ord-3").forEach { parkRemote(it) }
        park("c-1")
        val web = askingPeer { ref ->
            if (ref.id == "ord-2") {
                throw WowProblemException(
                    FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
                    500,
                    RetryAdvice.NONE,
                    null,
                    "The state of $ref was answered HTTP 500 wow.aggregate.history-incomplete: The log lost version 2.",
                )
            }
            Snapshot.of(ref, 1, Scope.NONE, emptyMap(), false, null, 0, 0, HttpJson.mapper.createObjectNode())
        }

        val listed = web.list()
        listed.status.assert().isEqualTo(200)
        listed.ids().assert().containsExactly("ord-1", "ord-3", "c-1")
        listed.next().assert().isNull()

        // Page by page too: the cursor goes on past it.
        val first = web.page(null, """"limit":1""")
        first.ids().assert().containsExactly("ord-1")
        web.page(first.next(), """"limit":1""").ids().assert().containsExactly("ord-3")
        web.readRemote("ord-2").status.assert().isEqualTo(404)
        web.readRemote("ord-3").status.assert().isEqualTo(200)
    }

    private suspend fun parkRemote(id: String) {
        ledger.replace(null, ParkedAggregate(ID, REMOTE.ref(TENANT, id), 0, 1, "$id failed", FAILED_AT))
    }

    private fun WebTestClient.readRemote(id: String): Answer = post(
        "${OpsPaths.PARKED}/${OpsPaths.ENTRY}",
        """{"subscription":"$KEY","context":"ordering","aggregate":"order","tenantId":"$TENANT","id":"$id"}""",
    )

    /** The routes of a node that serves no aggregate itself: its peers answer each state it asks for as [read] does. */
    private fun askingPeer(read: (AggregateRef) -> Snapshot<ObjectNode>): WebTestClient {
        fun statesOf(asked: AggregateType) =
            object : TenantSnapshotQueries<ObjectNode> by mockk<TenantSnapshotQueries<ObjectNode>>() {
                override suspend fun state(id: String): Snapshot<ObjectNode> = read(asked.ref(TENANT, id))
            }
        val queries = object : Queries by mockk<Queries>() {
            override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> = statesOf(type)
        }
        val peers = object : NodeQueryApi {
            override fun of(caller: Caller): Queries = queries
            override fun of(caller: Caller, target: TargetScope): Queries = queries
            override fun trusted(): TrustedQueries = error("unused")
        }
        return client(
            access = OpsAggregateAccess.of(ModelRegistry(emptyList()), StateReads.NONE, WritePolicies.NONE, peers),
        )
    }

    /** [leases], which answers nothing while it is [down]. */
    private class FailingLeases(private val leases: LeaseStore) : LeaseStore by leases {
        @Volatile
        var down = false

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ): Member {
            answer()
            return leases.heartbeat(service, node, address, ttl, groups, membership)
        }

        override suspend fun members(service: String, membership: String): List<Member> {
            answer()
            return leases.members(service, membership)
        }

        private fun answer() {
            if (down) throw StorageUnavailableException("The lease store is down.")
        }
    }

    private companion object {
        /** A subscription a newer release has, after the one every release has. */
        const val ADDED = "OrderProjector.onPlaced"

        /** An aggregate of another context, which sorts before the cart. */
        val REMOTE = AggregateType("ordering", "order")
    }
}
