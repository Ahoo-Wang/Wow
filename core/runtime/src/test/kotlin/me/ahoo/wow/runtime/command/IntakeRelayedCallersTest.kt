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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/**
 * #7676: a caller's request another service relayed through the command topic is admitted by the service that serves
 * its type, as its own port admits that caller's request, by its own tenant policy and reserved targets, whatever the
 * relaying node's are. The relaying node writes the caller as authenticated and the target its request named apart
 * (`CommandWire.target`); one of an older version writes the caller moved to where it acts and no target.
 */
class IntakeRelayedCallersTest {
    /** A box's seal, which only the service's own code sends. */
    @InternalCommand
    data class Seal(val reason: String)

    data class Sealed(val reason: String)

    class BoxState

    private val box = AggregateType(SHOP, "box")

    private val boxModel = aggregate<BoxState>(SHOP, "box") {
        initial { BoxState() }
        decide<Seal>(Creation.ALLOWED) { _, body -> Decision.events(Sealed(body.reason)) }
        evolve<Sealed> { }
    }

    private val log = InMemoryEventLog()
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)

    /** The cart's intake, of [tenants]. */
    private fun intake(tenants: TenantPolicy): CommandIntake {
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", registry),
            Origin(SHOP_SERVICE, "node-1", "node-1:9090"),
            WaitOptions(),
        )
        return CommandIntake(
            SHOP,
            listOf(cartModel(), boxModel),
            coordinator,
            sourceTopics,
            admissionOf(tenants = tenants),
        )
    }

    private val alice = Caller.of("acme", Scope("alice"), "alice")

    /** [caller]'s request for alice's cart in [tenant], relayed in the [target] it named, for the [acting] tenant. */
    private fun relayed(id: String, caller: Caller, tenant: String, target: TargetScope?, acting: String?) =
        ClusterCodec.wire(
            "shop.cart.AddItems",
            Command(
                id,
                id,
                CART.ref(tenant, "alice"),
                AddItems(listOf("apple")),
                scope = target?.scopeFor(caller.scope) ?: caller.scope,
                operator = caller.toOperator(actedElsewhere = target != null),
                caller = caller,
            ),
            ReplyTo("desk", "DeskSaga.onAsked", CART.ref(tenant, "order-1"), 1),
            actingTenant = acting,
            target = target,
        )

    private fun refusals() = topics.messages(sourceTopics.receiptsOf("desk")).map {
        CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)).error
    }

    @Test
    fun `a target this node reserves is the caller's to name, and one only the relaying node reserves is refused`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.CALLERS.withReserved(listOf(TargetScope.of(scope = Scope("(shared)")))))
            intake.execute(relayed("c-1", alice, "acme", TargetScope.of(scope = Scope("(shared)")), "acme"), null)
            val shared = log.read(CART.ref("acme", "alice")).toList().single()
            shared.scope.assert().isEqualTo(Scope("(shared)"))
            shared.operator!!.actedElsewhere.assert().isTrue()
            // A target the relaying node may reserve, this node does not: the caller, of no reach, may not name it.
            intake.execute(relayed("c-2", alice, "acme", TargetScope.of(scope = Scope("(team)")), "acme"), null)
            val refused = refusals().single()
            refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.message.assert().isEqualTo("The caller may not act in another scope.")
            log.read(CART.ref("acme", "alice")).toList().assert().hasSize(1)
        }

    /**
     * #7676, both ends decide: the relaying node of this release refuses these by its own policy before it writes
     * anything, and this node refuses them again by its own, whoever wrote the record without that check: a producer,
     * or a relaying node that did not check. The caller's reach, a ref naming another tenant (as this release writes
     * it, and as an older writer did, with no acting tenant), the platform backstop, a tenant this node fixes otherwise,
     * and a subject the framework reserves. Nothing of them runs.
     */
    @Test
    fun `what this node's port refuses a caller is refused here, whoever wrote the record without that check`(): Unit =
        runBlocking {
            val reach = alice.copyWith(crossScope = true)
            val elsewhere = TargetScope.of("other", Scope.NONE)
            val cases = listOf(
                Triple(
                    TenantPolicy.CALLERS,
                    relayed("c-1", alice, "acme", TargetScope.of(scope = Scope("(team)")), "acme"),
                    FrameworkCodes.AUTH_FORBIDDEN to "The caller may not act in another scope.",
                ),
                Triple(
                    TenantPolicy.CALLERS,
                    relayed("c-2", alice, "other", null, "acme"),
                    FrameworkCodes.COMMAND_MALFORMED to refNames("other", "acme"),
                ),
                Triple(
                    TenantPolicy.CALLERS,
                    relayed("c-3", alice, "other", null, null),
                    FrameworkCodes.COMMAND_MALFORMED to refNames("other", "acme"),
                ),
                Triple(
                    TenantPolicy.CALLERS,
                    relayed(
                        "c-4",
                        reach,
                        Caller.PLATFORM_TENANT,
                        TargetScope.of(Caller.PLATFORM_TENANT, Scope.NONE),
                        null,
                    ),
                    FrameworkCodes.AUTH_FORBIDDEN to "A caller of tenant acme may not send a command into tenant " +
                        "(platform), which takes commands only from callers of that tenant and from the service's own " +
                        "code.",
                ),
                Triple(
                    TenantPolicy.fixed(mapOf(CART to "acme")),
                    relayed("c-5", reach, "other", elsewhere, null),
                    FrameworkCodes.COMMAND_MALFORMED to "The tenant of shop.cart is fixed to acme; the request names other.",
                ),
                Triple(
                    TenantPolicy.CALLERS,
                    relayed("c-6", alice.copyWith(subject = "system:alice"), "acme", null, "acme"),
                    FrameworkCodes.AUTH_FORBIDDEN to "The caller's subject system:alice starts with system:, which the " +
                        "framework reserves for its own (a service identity, or a component of its own): a caller of a " +
                        "request may not take it.",
                ),
            )
            cases.forEach { (tenants, wire, _) -> intake(tenants).execute(wire, null) }
            refusals().map { it.code to it.message }.assert().containsExactlyElementsOf(cases.map { it.third })
            listOf("acme", "other", Caller.PLATFORM_TENANT).forEach { tenant ->
                log.read(CART.ref(tenant, "alice")).toList().assert().isEmpty()
            }
        }

    private fun refNames(named: String, sent: String) =
        "The command's ref names tenant $named, but it is sent in tenant $sent: a ref's tenant is the caller's, a " +
            "cross-scope target's or the one fixed for its type."

    /**
     * #7498 with #7676: a target of the caller's own tenant and scope is no target unless this node reserves it, and
     * the command's operator acts elsewhere only when this node keeps it, whatever the relaying node wrote.
     */
    @Test
    fun `a target of the caller's own scope is kept only when this node reserves it, its operator acting elsewhere then`(): Unit =
        runBlocking {
            val own = TargetScope.of("acme", Scope("alice"))
            intake(TenantPolicy.CALLERS).execute(relayed("c-1", alice, "acme", own, "acme"), null)
            val reserving = intake(TenantPolicy.CALLERS.withReserved(listOf(own)))
            reserving.execute(relayed("c-2", alice, "acme", own, "acme"), null)
            log.read(CART.ref("acme", "alice")).toList().map { it.operator!!.actedElsewhere }
                .assert().containsExactly(false, true)
        }

    /** A seal of box `b-1`, sent by [caller], none for the service's own code; [relayed] as a relaying node marks it. */
    private fun seal(id: String, caller: Caller?, relayed: Boolean) = ClusterCodec.wire(
        "shop.box.Seal",
        Command(id, id, box.ref("acme", "b-1"), Seal("audit"), caller = caller),
        ReplyTo("desk", "DeskSaga.onAsked", box.ref("acme", "order-1"), 1),
        actingTenant = "acme",
        relayed = relayed,
    )

    /**
     * #7676: a caller's request a relaying node relayed for an internal command (`@InternalCommand`) is one this
     * context does not have, as its public port answers it: `wow.command.unhandled` with its REJECTED result, as an
     * unknown command type, by the resolved command's own mark. The intake knows such a record by the mark the relaying
     * node writes (`CommandWire.relayed`), not by its caller's kind: a record no relaying node marked, the service's own
     * topic-routed command or an older relaying node's, runs as before, with a caller or without one.
     */
    @Test
    fun `a relayed caller's request for an internal command is unhandled, and an unmarked record runs`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.CALLERS)
            intake.execute(seal("c-1", alice, relayed = true), null)
            val refused = refusals().single()
            refused.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            refused.message.assert().isEqualTo("shop.box has no command type shop.box.Seal.")
            log.read(box.ref("acme", "b-1")).toList().assert().isEmpty()
            intake.execute(seal("c-2", alice, relayed = false), null)
            intake.execute(seal("c-3", null, relayed = false), null)
            log.read(box.ref("acme", "b-1")).toList().assert().hasSize(2)
        }

    @Test
    fun `a caller of another tenant is refused a type this node fixes to the platform tenant`(): Unit = runBlocking {
        val intake = intake(TenantPolicy.fixed(mapOf(CART to Caller.PLATFORM_TENANT)))
        // The relaying node, which does not know the fixed tenant, sent it for alice's own tenant.
        intake.execute(relayed("c-1", alice, "acme", null, "acme"), null)
        val refused = refusals().single()
        refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.message.assert().startsWith("A caller of tenant acme may not send a command into tenant (platform)")
        log.read(CART.ref(Caller.PLATFORM_TENANT, "alice")).toList().assert().isEmpty()
        // A caller of the platform tenant lands there.
        val ops = Caller.of(Caller.PLATFORM_TENANT, Scope.NONE, "ops")
        intake.execute(relayed("c-2", ops, Caller.PLATFORM_TENANT, null, Caller.PLATFORM_TENANT), null)
        val landed = log.read(CART.ref(Caller.PLATFORM_TENANT, "alice")).toList().single()
        landed.operator!!.id.assert().isEqualTo("ops")
    }

    @Test
    fun `an older relaying node's caller, moved to where it acts with no target, acts there by this node's rule`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.fixed(mapOf(CART to Caller.PLATFORM_TENANT)))
            // admin of acme, of cross-scope reach, named (platform): moved there, as the release before wrote it.
            val moved = Caller.of(Caller.PLATFORM_TENANT, Scope.NONE, "admin", crossScope = true)
            intake.execute(relayed("c-1", moved, Caller.PLATFORM_TENANT, null, null), null)
            log.read(CART.ref(Caller.PLATFORM_TENANT, "alice")).toList().assert().hasSize(1)
            // alice of acme, named nothing: the backstop holds from her tenant, nothing newly trusted.
            intake.execute(relayed("c-2", alice, "acme", null, "acme"), null)
            refusals().single().code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
}
