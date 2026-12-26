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

package me.ahoo.wow.http.matrix

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.http.AddItem
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.Cart
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.ItemAdded
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.test.matrix.MatrixKey

/**
 * What an entry answers for a case (#7610): the command admitted, in which tenant and scope and recorded as whose,
 * with which request facts, or refused, with which code and detail.
 */
sealed interface EntryAnswer {
    data class Admitted(
        val tenant: String,
        val owner: String?,
        val space: String?,
        val operator: String?,
        val operatorTenant: String?,
        val actedElsewhere: Boolean,
        val facts: Map<String, String> = emptyMap(),
    ) : EntryAnswer

    data class Refused(val code: String, val detail: String) : EntryAnswer

    companion object {
        /** What a node recorded of [command]: where it landed, its operator and the facts admission took. */
        fun admitted(command: Command<*>): Admitted = Admitted(
            tenant = command.ref.tenantId,
            owner = command.scope.ownerId,
            space = command.scope.spaceId,
            operator = command.operator?.id,
            operatorTenant = command.operator?.tenantId,
            actedElsewhere = command.operator?.actedElsewhere == true,
            facts = command.headers.filterKeys { it in CallerAdmission.FACTS },
        )

        /**
         * What admission decided: the same fields from its answer, its owner as the kernel keeps it for an aggregate of
         * [ownership] ([Ownership.scopeOf]).
         */
        fun admitted(admission: CallerAdmission, ownership: Ownership): Admitted = Admitted(
            tenant = admission.tenantId,
            owner = ownership.scopeOf(admission.scope).ownerId,
            space = admission.scope.spaceId,
            operator = admission.operator?.id,
            operatorTenant = admission.operator?.tenantId,
            actedElsewhere = admission.operator?.actedElsewhere == true,
            facts = admission.facts,
        )
    }
}

/** The callers of the cases, by name: an HTTP entry names one in [HEADER], which the matrix node resolves. */
object MatrixCallers {
    const val HEADER = "X-Matrix-Caller"

    /** The owner `alice` of [TENANT], who may not act across scopes. */
    val alice: Caller = Caller.of(tenantId = TENANT, scope = Scope("alice"), subject = "alice")

    /** The owner `admin` of [TENANT], who may act across scopes. */
    val admin: Caller = Caller.of(tenantId = TENANT, scope = Scope("admin"), subject = "admin", crossScope = true)

    /** The operator `ops` of the platform tenant, who may act across scopes. */
    val ops: Caller = Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "ops", crossScope = true)

    /** The owner `carol` of [TENANT], calling from the application `console`. */
    val carol: Caller = Caller.of(
        tenantId = TENANT,
        scope = Scope("carol"),
        subject = "carol",
        attributes = mapOf(Caller.APP to listOf("console")),
    )

    /** A caller of [TENANT] whose subject takes the prefix the framework reserves for a service identity. */
    val impostor: Caller = Caller.of(tenantId = TENANT, subject = "service:billing")

    /**
     * The owner `chief` of [TENANT], whose tenant's administrator gave the role `cart.admin`, which the cart's service
     * may declare a platform role ([EntryCase.platformRoles]).
     */
    val chief: Caller =
        Caller.of(tenantId = TENANT, scope = Scope("chief"), subject = "chief", roles = listOf("cart.admin"))

    /** The service identity `billing` of [TENANT]. */
    val billing: Caller = Caller.ofService("billing", TENANT)

    /**
     * A caller of [TENANT] whose own owner is the reserved `(shared)`, as a resolver may give one (the view store's
     * gives its shared views' reader), who may not act across scopes.
     */
    val viewer: Caller = Caller.of(tenantId = TENANT, scope = Scope("(shared)"), subject = "viewer")

    /**
     * A caller of [TENANT] whose own owner is the reserved `(team)` of [TENANT], a reserved target that names its tenant
     * (the view store's resolver gives a caller of `(platform)` the reserved `(system)` so), who may not act across
     * scopes.
     */
    val teamer: Caller = Caller.of(tenantId = TENANT, scope = Scope("(team)"), subject = "teamer")

    /** The owner `gina` of [OTHER_TENANT], who may not act across scopes: any caller names a reserved target. */
    val gina: Caller = Caller.of(tenantId = OTHER_TENANT, scope = Scope("gina"), subject = "gina")

    /** The owner `gadmin` of [OTHER_TENANT], who may act across scopes. */
    val gadmin: Caller =
        Caller.of(tenantId = OTHER_TENANT, scope = Scope("gadmin"), subject = "gadmin", crossScope = true)

    /** The caller `guest` of [TENANT], who has no owner and whose resolver states no reach over the tenant. */
    val guest: Caller = Caller.of(tenantId = TENANT, subject = "guest")

    /** The caller `clerk` of [TENANT], who has no owner and whose resolver states that they reach the whole tenant. */
    val clerk: Caller = Caller.of(tenantId = TENANT, subject = "clerk", tenantLevel = true)

    val all: Map<String, Caller> = mapOf(
        "guest" to guest,
        "clerk" to clerk,
        "alice" to alice,
        "admin" to admin,
        "ops" to ops,
        "carol" to carol,
        "anonymous" to Caller.ANONYMOUS,
        "impostor" to impostor,
        "billing" to billing,
        "viewer" to viewer,
        "teamer" to teamer,
        "chief" to chief,
        "gina" to gina,
        "gadmin" to gadmin,
    )

    val resolver = CallerResolver { request -> request.headers().firstHeader(HEADER)?.let(all::getValue) }
}

/**
 * A case of the matrix: the caller named [caller] adds an item to the cart `c-1`, naming [scope] in `Wow-Scope` (none
 * when null), and the rule says it answers [expected]: written by hand from the admission's rule as Concepts ›
 * Identity and `CallerAdmission.admit`'s KDoc state it, never computed by the code under test.
 */
class EntryCase(
    override val key: String,
    val caller: String,
    val scope: String?,
    val expected: EntryAnswer,
    /** The tenant the cart is fixed to, on the node and in the DSL; none when null. */
    val fixedTenant: String? = null,
    /**
     * The scope of the cart the node holds before the case's command ([matrixNode]), [Scope.NONE] for one that records
     * no owner; no cart yet when null.
     */
    val seeded: Scope? = null,
    /** The cells of the case the matrix does not judge, by column, each saying what holds it. */
    val outside: Map<EntryColumn, Outside> = emptyMap(),
    /**
     * The platform roles of the cart's service, which its edge and its command intake hold the caller to (#7346,
     * #7786); the sending service of a relay declares none.
     */
    val platformRoles: PlatformRoles = PlatformRoles.NONE,
    /** Who the cart belongs to besides its tenant, on the node, in its Manifest and in the DSL (#8454). */
    val ownership: Ownership = Ownership.OWNER,
    /**
     * The access policy of the service that governs the cart, none by default: its reads and its commands, on the node
     * and in the DSL, decided by the policy instead of the default rule (#8499).
     */
    val access: AccessPolicy<Cart>? = null,
    /** Where the cart's id comes from, on the node, in its Manifest and in the DSL (#10304). */
    val idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
) : MatrixKey {
    val sender: Caller get() = MatrixCallers.all.getValue(caller)

    /** The tenant policy of the case's node: [RESERVED] and the cart's [fixedTenant], when it has one. */
    val tenants: TenantPolicy
        get() = TenantPolicy.fixed(fixedTenant?.let { mapOf(cartModel.type to it) }.orEmpty()).withReserved(RESERVED)

    /** The target a client puts on its request for the same `Wow-Scope`. */
    val target: TargetScope? get() = scope?.let(ScopeHeader::parse)

    override fun toString(): String = key
}

/**
 * A cell the matrix does not judge: the entry cannot express its case, or a rule of that entry decides it otherwise.
 * [reason] names what holds it; [holder], given the case and the column, asserts that it still holds.
 */
class Outside(val reason: String, val holder: (EntryCase, EntryColumn) -> Unit)

/** The cart of every case. */
const val CART = "c-1"

/**
 * A policy that lets every caller of the tenant read and change every cart, as one on claims alone does: the owner a
 * target names restricts nothing under it (#8499).
 */
val UNRESTRICTED_ACCESS: AccessPolicy<Cart> = accessPolicy {
    read { allowAll() }
    write { allowAll() }
}

/** A policy that holds every read and change to the caller's owner and space, nested in another conjunction. */
val OWNER_ACCESS: AccessPolicy<Cart> = accessPolicy {
    read { caller -> allOf(allowAll(), allOf(ownerAndSpace(caller))) }
    write { caller -> ownerAndSpace(caller) }
}

/** A policy that holds a read to the caller's owner and space, and lets every caller of the tenant change a cart. */
val READ_OWNER_ACCESS: AccessPolicy<Cart> = accessPolicy {
    read { caller -> ownerAndSpace(caller) }
    write { allowAll() }
}

/** The write policies of a node whose cart [access] governs; none without one. */
fun writePoliciesOf(access: AccessPolicy<Cart>?): WritePolicies =
    access?.let { policy -> WritePolicies { type -> policy.takeIf { type == cartModel.type } } } ?: WritePolicies.NONE

/** A tenant other than [TENANT], whose callers name [TENANT]'s reserved target `(team)` (#8454). */
const val OTHER_TENANT = "globex"

/**
 * The targets every case's node reserves, which any caller names: the owner `(shared)` with no tenant (the
 * caller's), the owner `(team)` of the tenant acme, and the owner `(system)` of the platform tenant.
 */
val RESERVED: List<TargetScope> = listOf(
    TargetScope.of(scope = Scope("(shared)")),
    TargetScope.of(TENANT, Scope("(team)")),
    TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)")),
)

/**
 * A node of [tenants] serving the cart of [ownership] and [idSource], governed by [access] or not, and the service route
 * `relay`, whose handler sends the case's command through `call.commands` (`/relay/plain/{id}`) or through
 * `call.commands.of(call.caller)` (`/relay/as-caller/{id}`), its commands going through the node's own client, as the
 * host gives its service routes one. When [seeded], its log holds the cart `c-1` of [TENANT] already, at version 1, in
 * that scope. Its edge holds every caller to [platformRoles].
 */
fun matrixNode(
    tenants: TenantPolicy = TenantPolicy.CALLERS,
    seeded: Scope? = null,
    platformRoles: PlatformRoles = PlatformRoles.NONE,
    ownership: Ownership = Ownership.OWNER,
    access: AccessPolicy<Cart>? = null,
    idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
): HttpNode {
    lateinit var node: HttpNode
    node = HttpNode(
        manifest = relayManifestOf(ownership, idSource),
        ownership = ownership,
        cart = { commands -> cartModel(commands, ownership = ownership, idSource = idSource) },
        writePolicies = writePoliciesOf(access),
        callers = MatrixCallers.resolver,
        options = WowHttpOptions(platformRoles = platformRoles),
        tenants = tenants,
        serviceRoutes = ServiceRoutes(listOf(relay), commands = NodeCommands { node }),
    )
    seeded?.let { scope ->
        runBlocking {
            node.log.append(
                EventStreamRecord(
                    ref = cartModel.type.ref(TENANT, CART),
                    version = 1,
                    commandId = "seed-1",
                    requestId = "seed-1",
                    commandType = "shop.cart.AddItem",
                    commitTime = 1000L,
                    events = listOf(EventCodec().encode(cartModel, ItemAdded("pear", 1))),
                    scope = scope,
                ),
            )
        }
    }
    return node
}

/** The node [case] is sent to: its tenant policy, its cart as [EntryCase] describes it and its platform roles. */
fun matrixNode(case: EntryCase): HttpNode =
    matrixNode(case.tenants, case.seeded, case.platformRoles, case.ownership, case.access, case.idSource)

private fun relayManifestOf(
    ownership: Ownership,
    idSource: AggregateIdSource,
): Manifest = cartManifest(ownership = ownership, idSource = idSource).let { manifest ->
    val context = manifest.contexts.single()
    manifest.copyWith(
        contexts = listOf(
            context.copyWith(
                routes = listOf(
                    ServiceRouteManifest(name = "relay", route = RouteManifest("POST", "/$CONTEXT/relay/{how}/{id}")),
                ),
            ),
        ),
    )
}

private val relay = object : ServiceRouteHandler {
    override val context: String = CONTEXT
    override val name: String = "relay"

    override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
        val id = request.path("id", String::class)
        val asCaller = request.path("how", String::class) == "as-caller"
        val commands = if (asCaller) call.commands.of(call.caller) else call.commands
        return commands.wait(CommandRequest.of(AddItem("apple"), id)).version
    }
}

/** The node's own command client, over the gateway of the node [of] gives. */
private class NodeCommands(private val of: () -> HttpNode) : CommandClient {
    private val client get() = InProcessCommandClient(of().gateway)
    override fun of(caller: Caller): CommandClient = client.of(caller)
    override suspend fun send(request: CommandRequest<*>): CommandResult = client.send(request)
    override suspend fun wait(request: CommandRequest<*>): CommandResult = client.wait(request)
    override fun stream(request: CommandRequest<*>): Flow<CommandResult> = client.stream(request)
}
