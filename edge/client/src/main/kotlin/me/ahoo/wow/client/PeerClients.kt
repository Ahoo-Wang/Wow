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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.typeOf
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.config.bindingForm
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.peerContextKey
import me.ahoo.wow.spi.read.TenantQueryApi
import tools.jackson.databind.node.ObjectNode

/**
 * How a peer context is reached over HTTP: [SERVICE], on its internal port as this service,
 * asserting the caller as the root of the call ([ClientMode.Service]); [USER], on its public routes, forwarding the end
 * user's credential ([ClientMode.User]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class PeerMode {
    SERVICE,
    USER,
}

/**
 * The peer contexts the service reaches over HTTP (routing moved here from the host), each by the client of its mode,
 * [service] or [user]. Commands and reads are routed apart:
 *
 * - a **command** goes over HTTP only to a context of [modes], the entries of `wow.peers` ([reaches]): any other peer
 *   takes it from its command topic;
 * - a **read** has no topic to go to, so it goes over HTTP to every peer ([reads]): each context a contract on the
 *   class path declares ([contracts]), listed or not, and each of [modes]. One not listed is read in [defaultMode].
 *
 * Every context of [modes] must be a peer the contracts on the class path declare, not one of the service's own, unless
 * it is one of [described], the peers described by their Manifest alone (`contract: manifest`), which no contract on
 * the class path may declare.
 */
@InternalWowApi
class PeerClients(
    private val modes: Map<String, PeerMode>,
    /** The contexts this service serves, which are never peers. */
    local: Set<String>,
    /** The contexts the peer contracts on the class path declare. */
    contracts: Set<String>,
    private val service: Lazy<WowClient>,
    private val user: Lazy<WowClient>,
    /** The mode of [client], the one the application uses directly, and of a peer [modes] does not list. */
    private val defaultMode: PeerMode,
    /**
     * The service's own name, the one its service-mode client states on a peer's internal port (`Wow-Service`): the
     * identity a subscription handler reads a peer as ([RoutedQueryApi.tenant]), which the peer takes as the calling
     * service itself, and no other (#7509).
     */
    val serviceName: String,
    /** The contexts of [modes] described by their Manifest alone. */
    val described: Set<String> = emptySet(),
    /** The Manifests of the contracts on the class path, which name the aggregate of a state class ([stateTypeOf]). */
    private val manifests: List<Manifest> = emptyList(),
) {
    init {
        val unknown = modes.keys.filterNot { it in described || it in contracts && it !in local }
        // An entry that is a context this service knows of, or one described by its Manifest, is taken as written; any
        // other that is one as Spring's binding compares names is that context misspelt: an environment variable
        // writes no dash or dot, so WOW_PEERS_ESHOPORDERING_URL gives the entry eshopordering (#7515).
        val known = local + contracts + described
        val misses = unknown.filterNot { it in known }
            .associateWith { entry -> known.filter { bindingForm(it) == bindingForm(entry) } }
            .filterValues { it.isNotEmpty() }
        configCheck(unknown.isEmpty(), "wow.peers", unknown.joinToString(), fixOf(misses, local)) {
            "wow.peers lists $unknown, which no peer contract on the class path declares." + reasonOf(misses, local)
        }
        val stray = described - modes.keys
        configCheck(stray.isEmpty(), "wow.peers", null, "List each of them in wow.peers.") {
            "The peers described by their Manifest, $stray, are not in wow.peers."
        }
        val declared = described.filter { it in contracts || it in local }
        configCheck(
            declared.isEmpty(),
            "wow.peers",
            declared.joinToString(),
            "Call each by its command objects, without contract: manifest.",
        ) {
            "wow.peers says contract: manifest of $declared, whose contract is on the class path (or which " +
                "this service serves)."
        }
    }

    /** The peer contexts commands go to over HTTP: the entries of `wow.peers`. */
    val contexts: Set<String> get() = modes.keys

    /** Peer contexts read over HTTP: every peer declared by a class-path contract and every entry of `wow.peers`. */
    val readContexts: Set<String> = modes.keys + (contracts - local)

    /** The aggregates by their state classes; built for the first state class no [StateView] marks. */
    private val models by lazy { PeerModels.of(manifests) }

    /** The client in [defaultMode]. */
    val client: WowClient get() = clientOf(defaultMode)

    /** Whether commands to [context] go over HTTP: `wow.peers` lists it. */
    fun reaches(context: String): Boolean = context in modes

    /** Whether [context] is read over HTTP. */
    fun reads(context: String): Boolean = context in readContexts

    /** The client of [context]'s mode; the default one for a context `wow.peers` does not list. */
    fun clientOf(context: String): WowClient = clientOf(modes[context] ?: defaultMode)

    /**
     * The aggregate type whose state is of [stateType], found without opening a client, whose mode it decides: the one
     * its [StateView] names, else the one the Manifests give; null when there are no Manifests to look in.
     *
     * @throws IllegalArgumentException when no contract has an aggregate of that state, or several aggregates share it.
     */
    internal fun stateTypeOf(stateType: Class<*>): AggregateType? {
        StateView.typeOf(stateType)?.let { return it }
        return if (manifests.isEmpty()) null else models.typeOf(stateType)
    }

    private fun clientOf(mode: PeerMode): WowClient = when (mode) {
        PeerMode.SERVICE -> service.value
        PeerMode.USER -> user.value
    }

    private companion object {
        /** Which context each of [misses] is, as Spring's binding compares names; nothing without one. */
        fun reasonOf(misses: Map<String, List<String>>, local: Set<String>): String {
            if (misses.isEmpty()) {
                return ""
            }
            return misses.entries.joinToString(
                "; ",
                " Spring's binding compares names by their letters, in any case, and their digits, as an environment " +
                    "variable writes them: ",
                ".",
            ) { (entry, contexts) ->
                contexts.joinToString(" or ", "$entry is ") { context ->
                    if (context in local) "$context, a context of this service" else context
                }
            }
        }

        /**
         * What to do about the entries no contract declares, and about [misses]: a peer's entry is written under its
         * context's name; one of a context of this service goes, since the host leaves such an entry out.
         */
        fun fixOf(misses: Map<String, List<String>>, local: Set<String>): String {
            val peers = misses.mapValues { (_, contexts) -> contexts.filterNot { it in local } }
                .filterValues { it.isNotEmpty() }
            val own = misses.keys - peers.keys
            val write = if (peers.isEmpty()) {
                ""
            } else {
                " Write " + peers.entries.joinToString(", ") { (entry, contexts) ->
                    contexts.joinToString(" or ", "$entry as ") { context -> peerContextKey(context) }
                } + " in the application's file, where a variable then overrides its settings, every dash of the key " +
                    "an underscore, the entry's and the setting's; an entry whose name holds a dot is set in the " +
                    "configuration alone."
            }
            val remove = if (own.isEmpty()) {
                ""
            } else {
                " Remove ${own.joinToString()}: this service never calls its own contexts over HTTP."
            }
            return "Depend on each one's api module, whose jar carries its contract, or say contract: manifest to " +
                "call it by its Manifest alone; a context of this service is never called over HTTP." + write + remove
        }
    }
}

/**
 * The service's [CommandClient]: a command to an aggregate of a peer context [peers] reach
 * goes over HTTP, any other through [local], the node's gateway (in process, or a peer's command topic). A request
 * without a type goes to the one [aggregatesOf] (the node's models and the contracts on the class path) gives its
 * command's class, a [NamedCommand]'s to the one its type names.
 */
@InternalWowApi
class RoutedCommandClient(
    private val local: CommandClient,
    private val peers: PeerClients,
    /** The aggregate types that take a command class: the node's own and the peers' its contracts list. */
    private val aggregatesOf: (Class<*>) -> List<AggregateType>,
    private val caller: Caller = Caller.ANONYMOUS,
) : CommandClient {
    override fun of(caller: Caller): CommandClient = RoutedCommandClient(local, peers, aggregatesOf, caller)

    override suspend fun send(request: CommandRequest<*>): CommandResult = typed(request).let { clientOf(it).send(it) }

    override suspend fun wait(request: CommandRequest<*>): CommandResult = typed(request).let { clientOf(it).wait(it) }

    override fun stream(request: CommandRequest<*>): Flow<CommandResult> = typed(
        request
    ).let { clientOf(it).stream(it) }

    /** [request] with its type, derived when it leaves it out. */
    private fun typed(request: CommandRequest<*>): CommandRequest<*> {
        if (request.type != null) return request
        val command = request.command
        val type = if (command is NamedCommand) {
            AggregateType(command.aggregateType.substringBefore('.'), command.aggregateType.substringAfter('.'))
        } else {
            typeOf(request, aggregatesOf)
        }
        return request.toBuilder().type(type).build()
    }

    private fun clientOf(request: CommandRequest<*>): CommandClient {
        val context = checkNotNull(request.type).context
        requireUse(request.command !is NamedCommand || context in peers.described) {
            "$context is not described by its Manifest: a named command goes only to a context of wow.peers " +
                "with contract: manifest."
        }
        return (if (peers.reaches(context)) peers.clientOf(context).commands else local).of(caller)
    }
}

/**
 * The service's [NodeQueryApi]: the models of a peer context over HTTP ([PeerClients.reads]), any other in process
 * through [local]; a state class of none of the node's models ([localStates]) is a peer's, found by its [StateView] or
 * its contract. Trusted queries are in process alone: a peer reads for a caller.
 *
 * The contract alone decides the route, whether `wow.peers` lists the peer or not. Whether the peer has an address is
 * not asked here: a query of one without fails when it runs, naming the key to set, and not as a model this node lacks.
 * A dataset the node holds itself ([holdsDataset]) is read in process under a peer's context too, unless `wow.peers`
 * lists that context.
 */
@InternalWowApi
class RoutedQueryApi(
    private val local: NodeQueryApi,
    private val peers: PeerClients,
    private val localStates: Set<Class<*>>,
    /** Whether the node serves the dataset of a name itself, from its files or a catalog. */
    private val holdsDataset: (DatasetName) -> Boolean = { false },
) : TenantQueryApi {
    override fun of(caller: Caller): Queries = Routed(local.of(caller), caller)

    override fun of(caller: Caller, target: TargetScope): Queries =
        Routed(local.of(caller, target), caller, target = target)

    /**
     * The queries of a call whose entry authenticated [caller] and admitted it into [target] as [acting]: the node's
     * own models through the local API's ([TenantQueryApi.of] a target), as [acting], held to the read side's rule of a
     * target; a local API that is no [TenantQueryApi] reads as [caller] in [target] ([NodeQueryApi.of] a target), never
     * as a forged [acting] that would carry neither the target nor the caller's own tenant (#8454). A peer's model is
     * read as [caller] in [target], the caller its entry authenticated, whose request the peer's read side admits by its
     * own rules, as it decides a `Wow-Scope` on its own routes (#7509, #7665): whether the caller may name the target
     * (its reach, or a target the peer reserves), and a type's fixed tenant.
     */
    override fun of(caller: Caller, acting: Caller, target: TargetScope): Queries = Routed(
        (local as? TenantQueryApi)?.of(caller, acting, target) ?: local.of(caller, target),
        caller,
        target = target,
    )

    override fun trusted(): TrustedQueries = local.trusted()

    /**
     * The queries of a subscription handler of a commit of [tenantId]: the local API's, which pins the tenant
     * ([TenantQueryApi.tenant]), a peer's as this service's identity in that tenant ([Caller.ofService]): the handler
     * reads for a commit of the service's own, not for whoever sent it.
     */
    override fun tenant(tenantId: String): SubscriptionQueries {
        val pinned = checkNotNull(local as? TenantQueryApi) { "The local queries pin no tenant." }.tenant(tenantId)
        return TenantRouted(tenantId, pinned, Caller.ofService(peers.serviceName, tenantId))
    }

    /**
     * A handler's queries of [pinned]'s tenant: its own models in process, a peer's as [service]. [revealed] ones read
     * the node's own models revealing `DISPLAY` values, and a peer's asking it to reveal them (`Wow-Reveal`), which the
     * peer answers while it shares them; a peer reached in user mode reads for an end user and refuses.
     */
    private inner class TenantRouted(
        override val tenantId: String,
        private val pinned: SubscriptionQueries,
        private val service: Caller,
        private val revealing: Boolean = false,
        private val listener: FreshnessListener? = null,
    ) : SubscriptionQueries, Queries by Routed(pinned, service, revealing, listener = listener) {
        override fun observing(listener: FreshnessListener): SubscriptionQueries = TenantRouted(
            tenantId,
            pinned.observing(listener),
            service,
            revealing,
            this.listener.andThen(listener),
        )

        override fun trusted(): TrustedQueries = pinned.trusted()

        override fun revealed(): SubscriptionQueries =
            if (revealing) this else TenantRouted(tenantId, pinned.revealed(), service, revealing = true, listener)
    }

    private inner class Routed(
        private val local: Queries,
        private val caller: Caller,
        private val revealing: Boolean = false,
        private val target: TargetScope? = null,
        private val listener: FreshnessListener? = null,
    ) : Queries {
        override fun observing(listener: FreshnessListener): Queries = Routed(
            local.observing(listener),
            caller,
            revealing,
            target,
            this.listener.andThen(listener),
        )

        override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> {
            if (stateType in localStates || peers.readContexts.isEmpty()) return local.snapshots(stateType)
            val type = peers.stateTypeOf(stateType) ?: peers.client.queries.of(caller).snapshots(stateType).type
            return peerOf(type.context)?.snapshots(stateType) ?: local.snapshots(stateType)
        }

        override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> =
            peerOf(type.context)?.snapshots(type) ?: local.snapshots(type)

        override fun events(type: AggregateType): EventQueries = peerOf(type.context)?.events(type) ?: local.events(type)

        override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> {
            if (!peers.reaches(name.context) && holdsDataset(name)) return local.datasets(name, rowType)
            return peerOf(name.context)?.datasets(name, rowType) ?: local.datasets(name, rowType)
        }

        private fun peerOf(context: String): Queries? {
            if (!peers.reads(context)) return null
            val queries = peers.clientOf(context).queries
            val base = when {
                target != null -> queries.of(caller, target)
                !revealing -> queries.of(caller)
                else -> {
                    check(queries is HttpQueryApi) {
                        "The queries of the peer $context, $queries, cannot ask it to reveal."
                    }
                    queries.revealing(caller)
                }
            }
            return listener?.let(base::observing) ?: base
        }
    }
}
