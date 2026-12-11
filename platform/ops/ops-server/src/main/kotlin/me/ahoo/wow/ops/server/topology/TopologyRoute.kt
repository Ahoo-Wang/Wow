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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.ops.server.OpsRoles
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration

/**
 * The Manifests the topology is drawn from: [contexts], one read per configured context in the configured order, and
 * the [manifests] they were read from, by the service that serves them, so that the contexts of one service share one
 * copy. Each Manifest is the JSON object its service serves at `GET /wow/manifest`.
 */
data class TopologyManifests(
    val contexts: List<ContextRead>,
    val manifests: Map<String, ObjectNode>,
)

/**
 * What came of reading [context]'s Manifest: its [status], [STATUS_READ] or [STATUS_UNAVAILABLE]; once read, the
 * [service] whose Manifest it is (its key in [TopologyManifests.manifests]) and that service's [version]; when not, the
 * [reason], a code and never a failure's message: the peer's or the transport's refusal code (`wow.auth.forbidden`,
 * `wow.peer.unavailable`, ...; `http.<status>` for an answer whose code is no code), [REASON_TIMEOUT] or
 * [REASON_UNREADABLE].
 */
data class ContextRead(
    val context: String,
    val status: String,
    val service: String? = null,
    val version: String? = null,
    val reason: String? = null,
) {
    companion object {
        const val STATUS_READ: String = "read"
        const val STATUS_UNAVAILABLE: String = "unavailable"

        /** The Manifest was not read within the topology's read timeout (`wow.ops.topology.read-timeout`). */
        const val REASON_TIMEOUT: String = "timeout"

        /**
         * This node could not read the context's Manifest: the context is not registered as a peer described by its
         * Manifest (`wow.peers.<context>.contract: manifest`), or its Manifest has a format or a `requires` marker this
         * node does not know.
         */
        const val REASON_UNREADABLE: String = "unreadable"
    }
}

/**
 * `GET /ops/topology/manifests`, a service route of the ops context: the Manifests of the configured [contexts]
 * (`wow.ops.topology.contexts`), which the console merges into one topology. It relays them and computes nothing.
 *
 * - Only a reader of the entries reads them, a caller with one of [OpsRoles.READERS]; any other is refused 403
 *   `wow.auth.forbidden` before anything is read, as its reads of the entries are. The edge asks no role of a
 *   service route: it asks the application's route authorizers, of which this service has none.
 * - A context this node serves itself is answered from its own Manifest ([local]), with no request. Any other is read
 *   as the request's caller through [manifests]: the node's `WowClient.manifestOf`, which in service mode asks the
 *   peer's internal port, where any service the peer trusts reads its Manifest, and keeps each Manifest a minute for
 *   every caller. So the readers' roles here are what keeps the Manifests to the operators and viewers: a peer refuses
 *   this service, not one operator rather than another.
 * - The reads run at once, each bounded by [readTimeout]: one that fails or does not end in time marks its context
 *   alone unavailable, with a code for a reason, and the others answer. Its failure is logged here, never answered.
 */
class TopologyRoute(
    private val contexts: List<String>,
    private val local: () -> Manifest?,
    private val manifests: suspend (context: String, caller: Caller) -> Manifest,
    private val readTimeout: Duration,
) {
    /** The node's own Manifest, as its `GET /wow/manifest` serves it: written once, when first asked. */
    private val own: Pair<Manifest, ObjectNode>? by lazy { local()?.let { it to treeOf(it) } }

    /** The Manifests of the configured contexts, as the caller may read them. */
    @ServiceRoute(method = RouteMethod.GET, path = "topology/manifests", name = "topologyManifests")
    suspend fun manifests(call: RouteCall): TopologyManifests = manifestsOf(call.caller)

    /** The Manifests of the configured contexts, read as [caller]; refused unless it holds a reader's role. */
    suspend fun manifestsOf(caller: Caller): TopologyManifests {
        if (caller.roles.none { it in OpsRoles.READERS }) {
            throw RouteRefusal(
                FrameworkCodes.AUTH_FORBIDDEN,
                "${caller.subject ?: "An anonymous caller"} reads no topology: it needs ${OpsRoles.VIEWER} or " +
                    "${OpsRoles.OPERATOR}.",
            )
        }
        val outcomes = coroutineScope {
            contexts.map { context -> async { context to read(context, caller) } }.awaitAll()
        }
        val manifests = LinkedHashMap<String, ObjectNode>()
        val reads = outcomes.map { (context, outcome) ->
            when (outcome) {
                is Outcome.Read -> {
                    val service = outcome.manifest.service?.name ?: context
                    manifests.putIfAbsent(service, outcome.tree)
                    ContextRead(context, ContextRead.STATUS_READ, service, outcome.manifest.service?.version)
                }
                is Outcome.Unavailable -> ContextRead(context, ContextRead.STATUS_UNAVAILABLE, reason = outcome.reason)
            }
        }
        return TopologyManifests(reads, manifests)
    }

    private sealed interface Outcome {
        class Read(val manifest: Manifest, val tree: ObjectNode) : Outcome

        class Unavailable(val reason: String) : Outcome
    }

    /** [context]'s Manifest: the node's own when it serves the context, else read as [caller] within [readTimeout]. */
    @Suppress("TooGenericExceptionCaught") // One context's failure marks it alone; the others still answer.
    private suspend fun read(context: String, caller: Caller): Outcome {
        return try {
            ownOf(context) ?: withTimeoutOrNull(readTimeout) { manifests(context, caller) }
                ?.let { Outcome.Read(it, treeOf(it)) }
                ?: Outcome.Unavailable(ContextRead.REASON_TIMEOUT).also {
                    logger.warn { "The Manifest of $context was not read within $readTimeout." }
                }
        } catch (failure: Exception) {
            // The cancellation of this call itself goes on; a reader's own, a timeout of its, is its context's failure.
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "The Manifest of $context could not be read: the topology leaves it out." }
            Outcome.Unavailable(reasonOf(failure))
        }
    }

    /**
     * [context]'s Manifest when this node serves it itself, or null; null too while the node's own Manifest cannot be
     * had, so that only its own contexts, then read as any other, go unread.
     */
    @Suppress("TooGenericExceptionCaught") // The node's own Manifest failing leaves the peers' reads as they are.
    private fun ownOf(context: String): Outcome.Read? {
        val own = try {
            own
        } catch (failure: Exception) {
            logger.warn(failure) { "This node's own Manifest could not be had: its contexts are read as a peer's." }
            null
        }
        return own?.takeIf { (manifest, _) -> manifest.contexts.any { it.name == context } }
            ?.let { (manifest, tree) -> Outcome.Read(manifest, tree) }
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * What a relayed code matches: a code's grammar (`@ErrorCode`'s, dot-joined segments of letters, digits, `_`
         * and `-`), bounded; anything else a peer's or a proxy's answer named its code is no code.
         */
        private val CODE = Regex("[A-Za-z0-9][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9][A-Za-z0-9_-]*)*")
        private const val MAX_CODE_LENGTH = 128

        /** The schema keyword naming a payload's JVM class, which the public port's documents leave out. */
        private const val CLASS_KEYWORD = "x-wow-class"
        private const val DEFS = "\$defs"

        /**
         * [manifest] as a public port writes it: without the JVM class names (`x-wow-class`) of its `$defs`, which a
         * peer's internal port, where the node's client reads it, keeps. Everything else of it, its internal commands
         * included, is what the topology draws, for its readers alone.
         */
        fun treeOf(manifest: Manifest): ObjectNode =
            WowJson.mapper.valueToTree<ObjectNode>(ManifestTree.write(manifest)).also { tree ->
                tree.get(DEFS)?.let(::withoutClassNames)
            }

        private fun withoutClassNames(node: JsonNode) {
            if (node is ObjectNode) node.remove(CLASS_KEYWORD)
            node.values().forEach(::withoutClassNames)
        }

        /**
         * The code of [failure], a read's: a peer's or the transport's refusal answers with its code
         * (`wow.peer.unavailable`, `wow.auth.forbidden`, ...), or `http.<status>` when what the answer named its code
         * is no code (a proxy's text, say); a reader's own timeout is [ContextRead.REASON_TIMEOUT]; anything else, the
         * client's refusal of a context no Manifest peer describes included, is a Manifest this node could not read,
         * [ContextRead.REASON_UNREADABLE].
         */
        fun reasonOf(failure: Exception): String = when (failure) {
            is WowProblemException ->
                failure.code.takeIf { it.length <= MAX_CODE_LENGTH && CODE.matches(it) } ?: "http.${failure.status}"
            is TimeoutCancellationException -> ContextRead.REASON_TIMEOUT
            else -> ContextRead.REASON_UNREADABLE
        }
    }
}
