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

package me.ahoo.wow.ops.server.topology

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.ops.server.OpsRoles
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.json.JsonMapper
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `GET /ops/topology/manifests` ([TopologyRoute]) without a host: who reads, as whom each Manifest is read, and how
 * one context's failure stays its own. Each row configures contexts, how each peer answers its read, and the caller,
 * and checks the answer or the refusal.
 */
@OptIn(InternalWowApi::class) // throws the client's refusal of a context no Manifest peer describes (Misuse.Argument)
class TopologyRouteTest {
    /** A peer's answer to a read of its Manifest, given the caller the read is made as. */
    private fun interface Peer {
        suspend fun answer(caller: Caller): Manifest
    }

    /** The reads the route made: each context and the caller it was read as. */
    private class Reads {
        val made: MutableList<Pair<String, Caller>> = Collections.synchronizedList(mutableListOf())
    }

    private class Row(
        val name: String,
        val contexts: List<String>,
        val peers: Map<String, Peer>,
        val caller: Caller = VIEWER,
        val local: () -> Manifest? = { null },
        val timeout: kotlin.time.Duration = 5.seconds,
        val check: (Result<TopologyManifests>, Reads) -> Unit,
    )

    @TestFactory
    fun rows(): List<DynamicTest> = table().map { row ->
        DynamicTest.dynamicTest(row.name) {
            val reads = Reads()
            val route = TopologyRoute(
                contexts = row.contexts,
                local = row.local,
                manifests = { context, caller ->
                    reads.made += context to caller
                    val peer = checkNotNull(row.peers[context]) { "No peer of $context in the row." }
                    peer.answer(caller)
                },
                readTimeout = row.timeout,
            )
            // A bound of the harness alone, past every row's read timeout: a route that waited on a held read fails.
            val answer = runCatching {
                runBlocking { withTimeout(HARNESS_BOUND) { route.manifests(callOf(row.caller)) } }
            }
            row.check(answer, reads)
            // No reason ever carries a failure's message: the messages of every row's failures hold SECRET.
            answer.getOrNull()?.let { JSON.writeValueAsString(it.contexts).assert().doesNotContain(SECRET) }
        }
    }

    private fun table(): List<Row> =
        readRows() + peerFailureRows() + reviewedFailureRows() + unreadableRows() + sharedRows() + callerRows()

    private fun readRows(): List<Row> = listOf(
        Row(
            "every context read, each with its service and version, the Manifests keyed by service",
            contexts = listOf("shop", "pay"),
            peers = mapOf("shop" to served(SHOP), "pay" to served(PAY)),
        ) { answer, reads ->
            val manifests = answer.getOrThrow()
            manifests.contexts.assert().containsExactly(
                ContextRead("shop", ContextRead.STATUS_READ, "shop-service", "1.2.0"),
                ContextRead("pay", ContextRead.STATUS_READ, "pay-service", "3.0.1"),
            )
            manifests.manifests.keys.assert().containsExactly("shop-service", "pay-service")
            // As the public port's `GET /wow/manifest` serves it: without the JVM class names a peer's internal port
            // gives, at any depth of its schemas.
            val shop = manifests.manifests.getValue("shop-service")
            JSON.writeValueAsString(shop).assert().doesNotContain("x-wow-class")
            shop.assert().isEqualTo(JSON.valueToTree(ManifestTree.write(SHOP_PUBLIC)))
            reads.made.map { it.first }.assert().containsExactlyInAnyOrder("shop", "pay")
        },
    )

    private fun peerFailureRows(): List<Row> = listOf(
        Row(
            "one context refused by its peer is unavailable with the refusal's code, the others read",
            contexts = listOf("shop", "pay"),
            peers = mapOf(
                "shop" to served(SHOP),
                "pay" to Peer { throw problem(FrameworkCodes.AUTH_FORBIDDEN, 403) },
            ),
        ) { answer, _ ->
            val manifests = answer.getOrThrow()
            manifests.contexts.assert().containsExactly(
                ContextRead("shop", ContextRead.STATUS_READ, "shop-service", "1.2.0"),
                ContextRead("pay", ContextRead.STATUS_UNAVAILABLE, reason = FrameworkCodes.AUTH_FORBIDDEN),
            )
            manifests.manifests.keys.assert().containsExactly("shop-service")
        },
        Row(
            "one context held past the read timeout is unavailable with timeout, the others read",
            contexts = listOf("shop", "pay"),
            // Held by a gate nobody opens: only the timeout ends its read.
            peers = mapOf("shop" to served(SHOP), "pay" to Peer { CompletableDeferred<Manifest>().await() }),
            timeout = 200.milliseconds,
        ) { answer, _ ->
            answer.getOrThrow().contexts.assert().containsExactly(
                ContextRead("shop", ContextRead.STATUS_READ, "shop-service", "1.2.0"),
                ContextRead("pay", ContextRead.STATUS_UNAVAILABLE, reason = ContextRead.REASON_TIMEOUT),
            )
        },
        concurrentRow(),
    )

    private fun reviewedFailureRows(): List<Row> = listOf(
        Row(
            "a code that is no code, a proxy's text or an overlong one, is answered as http.<status>",
            contexts = listOf("shop", "pay", "stock"),
            peers = mapOf(
                "shop" to Peer { throw problem("upstream connect error $SECRET 10.0.3.4:9090", 502) },
                "pay" to Peer { throw problem("a".repeat(129), 503) },
                "stock" to served(SHOP),
            ),
        ) { answer, _ ->
            answer.getOrThrow().contexts.map { it.reason }.assert().containsExactly("http.502", "http.503", null)
        },
        Row(
            "a reader's own timeout is its context's timeout",
            contexts = listOf("shop", "pay"),
            // The reader's own bound fires on a gate nobody opens, well within the route's.
            peers = mapOf(
                "shop" to served(SHOP),
                "pay" to Peer { withTimeout(1.milliseconds) { CompletableDeferred<Manifest>().await() } },
            ),
        ) { answer, _ ->
            answer.getOrThrow().contexts.map { it.reason }.assert().containsExactly(null, ContextRead.REASON_TIMEOUT)
        },
        Row(
            "the node's own Manifest that cannot be had marks its context alone unreadable, read as a peer's",
            contexts = listOf("ops", "shop"),
            peers = mapOf("shop" to served(SHOP)),
            local = { error("$SECRET two Manifest beans") },
        ) { answer, _ ->
            answer.getOrThrow().contexts.map { it.status to it.reason }.assert().containsExactly(
                ContextRead.STATUS_UNAVAILABLE to ContextRead.REASON_UNREADABLE,
                ContextRead.STATUS_READ to null,
            )
        },
    )

    private fun unreadableRows(): List<Row> = listOf(
        Row(
            "a context no Manifest peer describes is unavailable as unreadable",
            contexts = listOf("shop", "stock"),
            peers = mapOf(
                "shop" to served(SHOP),
                // What WowClient.manifestOf throws, before any request, for a context not listed as a Manifest peer.
                "stock" to Peer { throw Misuse.Argument("$SECRET stock is not described by its Manifest.") },
            ),
        ) { answer, _ ->
            answer.getOrThrow().contexts.last().assert()
                .isEqualTo(ContextRead("stock", ContextRead.STATUS_UNAVAILABLE, reason = "unreadable"))
        },
        Row(
            "a Manifest this node cannot read is unavailable as unreadable",
            contexts = listOf("shop", "stock"),
            peers = mapOf(
                "shop" to served(SHOP),
                // What the client's read of a Manifest throws for a format or a `requires` marker it does not know.
                "stock" to Peer {
                    ManifestTree.read(mapOf("format" to Manifest.FORMAT + 1, "contexts" to emptyList<Any>())) {
                        error("$SECRET $it")
                    }
                },
            ),
        ) { answer, _ ->
            answer.getOrThrow().contexts.last().assert()
                .isEqualTo(ContextRead("stock", ContextRead.STATUS_UNAVAILABLE, reason = "unreadable"))
        },
        Row(
            "a transport's failure is unavailable with its code, any other failure as unreadable",
            contexts = listOf("shop", "pay", "stock"),
            peers = mapOf(
                "shop" to Peer { throw problem(FrameworkCodes.PEER_UNAVAILABLE, 503) },
                "pay" to Peer { error("$SECRET the Manifest does not parse") },
                // A reader's own cancellation (its own timeout, say) is its context's failure, not the request's.
                "stock" to Peer { throw CancellationException("$SECRET the reader gave up") },
            ),
        ) { answer, _ ->
            answer.getOrThrow().contexts.map { it.reason }.assert()
                .containsExactly(FrameworkCodes.PEER_UNAVAILABLE, "unreadable", "unreadable")
        },
    )

    private fun sharedRows(): List<Row> = listOf(
        Row(
            "a Manifest that names no service is keyed by its context, with no version",
            contexts = listOf("legacy"),
            peers = mapOf(
                "legacy" to served(
                    ManifestTree.read(
                        mapOf("format" to Manifest.FORMAT, "contexts" to listOf(mapOf("name" to "legacy"))),
                        ManifestTree.REFUSE,
                    ),
                ),
            ),
        ) { answer, _ ->
            val manifests = answer.getOrThrow()
            manifests.contexts.single().assert().isEqualTo(ContextRead("legacy", ContextRead.STATUS_READ, "legacy"))
            manifests.manifests.keys.assert().containsExactly("legacy")
        },
        Row(
            "two contexts of one service give one Manifest, both naming the service",
            contexts = listOf("shop", "basket"),
            peers = mapOf("shop" to served(SHOP), "basket" to served(SHOP)),
        ) { answer, _ ->
            val manifests = answer.getOrThrow()
            manifests.contexts.map { it.service }.assert().containsExactly("shop-service", "shop-service")
            manifests.manifests.keys.assert().containsExactly("shop-service")
        },
        Row(
            "the node's own context comes from its own Manifest, the reader never called for it",
            contexts = listOf("ops", "shop"),
            peers = mapOf("shop" to served(SHOP)),
            local = { OPS },
        ) { answer, reads ->
            val manifests = answer.getOrThrow()
            manifests.contexts.first().assert()
                .isEqualTo(ContextRead("ops", ContextRead.STATUS_READ, "ops-service", "10.0.0"))
            manifests.manifests.getValue("ops-service").assert()
                .isEqualTo(JSON.valueToTree(ManifestTree.write(OPS_PUBLIC)))
            reads.made.map { it.first }.assert().containsExactly("shop")
        },
    )

    private fun callerRows(): List<Row> = listOf(
        Row(
            "an anonymous caller is refused wow.auth.forbidden, nothing read",
            contexts = listOf("shop"),
            peers = mapOf("shop" to served(SHOP)),
            caller = Caller.ANONYMOUS,
        ) { answer, reads ->
            (answer.exceptionOrNull() as? RouteRefusal)?.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            reads.made.assert().isEmpty()
        },
        Row(
            "an operator reads the topology as a viewer does",
            contexts = listOf("shop"),
            peers = mapOf("shop" to served(SHOP)),
            caller = OPERATOR,
        ) { answer, _ ->
            answer.getOrThrow().contexts.single().status.assert().isEqualTo(ContextRead.STATUS_READ)
        },
        Row(
            "a caller with neither reader role is refused wow.auth.forbidden, nothing read",
            contexts = listOf("ops", "shop"),
            peers = mapOf("shop" to served(SHOP)),
            caller = Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "sam", roles = listOf("someone.else")),
            local = { OPS },
        ) { answer, reads ->
            val refusal = answer.exceptionOrNull()
            refusal.assert().isInstanceOf(RouteRefusal::class.java)
            (refusal as RouteRefusal).code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            reads.made.assert().isEmpty()
        },
        Row(
            "each read is made as exactly the request's caller",
            contexts = listOf("shop", "pay"),
            peers = mapOf("shop" to served(SHOP), "pay" to served(PAY)),
        ) { answer, reads ->
            answer.getOrThrow()
            reads.made.map { it.second }.forEach { it.assert().isSameAs(VIEWER) }
            reads.made.size.assert().isEqualTo(2)
        },
    )

    /**
     * The reads run at once: each peer answers only once the other's read has started, so reads made one after the
     * other would hold the first until its timeout.
     */
    private fun concurrentRow(): Row {
        val started = mapOf("shop" to CompletableDeferred<Unit>(), "pay" to CompletableDeferred())
        fun waitingFor(self: String, other: String, manifest: Manifest) = Peer {
            started.getValue(self).complete(Unit)
            started.getValue(other).await()
            manifest
        }
        return Row(
            "the reads run at once",
            contexts = listOf("shop", "pay"),
            peers = mapOf("shop" to waitingFor("shop", "pay", SHOP), "pay" to waitingFor("pay", "shop", PAY)),
        ) { answer, _ ->
            answer.getOrThrow().contexts.map { it.status }.assert()
                .containsExactly(ContextRead.STATUS_READ, ContextRead.STATUS_READ)
        }
    }

    private companion object {
        /** A text every failure's message holds, which no answer may. */
        const val SECRET = "s3cr3t-detail"

        val HARNESS_BOUND: kotlin.time.Duration = 20.seconds

        val JSON: JsonMapper = JsonMapper.builder().build()

        val VIEWER: Caller =
            Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "victor", roles = listOf(OpsRoles.VIEWER))
        val OPERATOR: Caller =
            Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "alice", roles = listOf(OpsRoles.OPERATOR))

        val SHOP: Manifest = manifestOf("shop-service", "1.2.0", "shop", "basket")
        val SHOP_PUBLIC: Manifest = manifestOf("shop-service", "1.2.0", "shop", "basket", classes = false)
        val PAY: Manifest = manifestOf("pay-service", "3.0.1", "pay")
        val OPS: Manifest = manifestOf("ops-service", "10.0.0", "ops")
        val OPS_PUBLIC: Manifest = manifestOf("ops-service", "10.0.0", "ops", classes = false)

        /**
         * A service's Manifest of [contexts] and one schema, as a peer's internal port serves it, with the JVM class
         * names of its schemas ([classes]), or as its public port does, without them.
         */
        fun manifestOf(service: String, version: String, vararg contexts: String, classes: Boolean = true): Manifest {
            fun schema(name: String, properties: Map<String, Any?>): Map<String, Any?> =
                mapOf("type" to "object", "properties" to properties) +
                    (if (classes) mapOf("x-wow-class" to "com.example.$name") else emptyMap())
            val item = schema("Item", mapOf("sku" to mapOf("type" to "string")))
            return ManifestTree.read(
                mapOf(
                    "format" to Manifest.FORMAT,
                    "service" to mapOf("name" to service, "version" to version),
                    "contexts" to contexts.map { mapOf("name" to it) },
                    "\$defs" to mapOf(
                        "${contexts.first()}.Cart" to schema(
                            "Cart",
                            mapOf("items" to mapOf("type" to "array", "items" to item)),
                        ),
                    ),
                ),
                ManifestTree.REFUSE,
            )
        }

        fun served(manifest: Manifest): Peer = Peer { manifest }

        fun problem(code: String, status: Int) =
            WowProblemException(code, status, RetryAdvice.NONE, null, "$SECRET the peer answered $status")

        /** A call of the route by [caller], as admission lets it through. */
        fun callOf(caller: Caller): RouteCall = object : RouteCall {
            override val caller: Caller = caller
            override val tenantId: String = caller.tenantId
            override val scope: Scope = caller.scope
            override val requestId: String = "request-1"
            override val commands: CommandClient get() = error("The topology sends no command.")
            override val queries: Queries get() = error("The topology runs no query.")
        }
    }
}
