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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionIdentity
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import java.util.concurrent.CopyOnWriteArrayList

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

    /** The cart's additions as its decide function received them, after this node admitted them. */
    private val added = CopyOnWriteArrayList<Command<*>>()
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val waiting = WaitContext(
        "w-1",
        Origin("desk-service", "desk-1"),
        listOf(Hop.committed(SHOP)),
        System.currentTimeMillis() + 60_000,
    )

    /** The cart's intake, of [tenants]. */
    private fun intake(tenants: TenantPolicy): CommandIntake {
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            SignalSender { _, signal, _ -> signalled += signal },
            Origin(SHOP_SERVICE, "node-1"),
            WaitOptions(),
        )
        return CommandIntake(
            SHOP,
            listOf(cartModel(added = added), boxModel),
            coordinator,
            sourceTopics,
            admissionOf(tenants = tenants),
        )
    }

    private val alice = Caller.of("acme", Scope("alice"), "alice")

    /**
     * [caller]'s request for alice's cart in [tenant], as a relaying node of this release writes it once its own
     * admission kept the [target] the request named: the caller as authenticated, the target apart, the scope and an
     * operator acting there, for the [acting] tenant, marked as a caller's request unless [marked] is false (a
     * producer's, or an older writer's).
     */
    private fun relayed(
        id: String,
        caller: Caller,
        tenant: String,
        target: TargetScope?,
        acting: String?,
        marked: Boolean = true,
    ) = wire(
        id,
        CART.ref(tenant, "alice"),
        target?.scopeFor(caller.scope) ?: caller.scope,
        caller.toOperator(actedElsewhere = target != null),
        caller,
        acting,
        target,
        marked,
    )

    /**
     * [caller]'s request in [target] as a relaying node of the release before wrote it: the caller moved to where it
     * acts ([AdmissionIdentity.actingCaller]), the operator the original caller's, acting elsewhere, and no target, no
     * mark and no acting tenant, since the request named one.
     */
    private fun movedBy(id: String, caller: Caller, target: TargetScope): CommandWire {
        val ref = CART.ref(target.tenantId ?: caller.tenantId, "alice")
        val scope = target.scopeFor(caller.scope)
        return wire(
            id,
            ref,
            scope,
            caller.toOperator(actedElsewhere = true),
            AdmissionIdentity.actingCaller(caller, ref, scope),
            acting = null,
            target = null,
            marked = false,
        )
    }

    @Suppress("LongParameterList")
    private fun wire(
        id: String,
        ref: AggregateRef,
        scope: Scope,
        operator: Operator?,
        caller: Caller,
        acting: String?,
        target: TargetScope?,
        marked: Boolean,
    ) = ClusterCodec.wire(
        "shop.cart.AddItems",
        Command(id, id, ref, AddItems(listOf("apple")), scope = scope, operator = operator, caller = caller),
        actingTenant = acting,
        target = target,
        relayed = marked,
    )

    private fun refusals() = signalled.mapNotNull { it.result.error }

    /**
     * A target this node reserves is the caller's to name, without reach, and the command it admits records the
     * caller moved to where it acts there ([ServiceCommandAdmission.asItsCallers]), not as the relaying node wrote
     * it; the scope and the operator acting elsewhere are what that relaying node wrote, and this node keeps them. A
     * target only the relaying node reserves is refused here.
     */
    @Test
    fun `a target this node reserves is the caller's to name, recorded moved there, and one only the relaying node reserves is refused`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.CALLERS.withReserved(listOf(TargetScope.of(scope = Scope("(shared)")))))
            intake.execute(relayed("c-1", alice, "acme", TargetScope.of(scope = Scope("(shared)")), "acme"), null)
            val shared = log.read(CART.ref("acme", "alice")).toList().single()
            shared.scope.assert().isEqualTo(Scope("(shared)"))
            shared.operator!!.actedElsewhere.assert().isTrue()
            added.single().caller.assert().isEqualTo(alice.copyWith(scope = Scope("(shared)")))
            // A target the relaying node may reserve, this node does not: the caller, of no reach, may not name it.
            intake.execute(relayed("c-2", alice, "acme", TargetScope.of(scope = Scope("(team)")), "acme"), waiting)
            val refused = refusals().single()
            refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.message.assert().isEqualTo("The caller may not act in another scope.")
            log.read(CART.ref("acme", "alice")).toList().assert().hasSize(1)
        }

    /**
     * #7676, #7740: the serving node's intake alone decides caller admission by its own tenant policy and reserved
     * targets, whoever wrote the record (a relaying node or a producer): the caller's reach across scopes named in a
     * target, a ref naming another tenant than the caller's on a type of no fixed tenant (marked, and as an unmarked
     * writer with no acting tenant), the platform backstop by a target, and a subject the framework reserves. Nothing
     * of them runs. Without a target, a caller's reach is not checked again: the caller is taken as written.
     */
    @Test
    fun `what this node's port refuses a caller is refused here, whoever wrote the record without that check`(): Unit =
        runBlocking {
            val reach = alice.copyWith(crossScope = true)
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
                    relayed("c-3", alice, "other", null, null, marked = false),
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
                    TenantPolicy.CALLERS,
                    relayed("c-6", alice.copyWith(subject = "system:alice"), "acme", null, "acme"),
                    FrameworkCodes.AUTH_FORBIDDEN to "The caller's subject system:alice starts with system:, which the " +
                        "framework reserves for its own (a service identity, or a component of its own): a caller of a " +
                        "request may not take it.",
                ),
            )
            cases.forEach { (tenants, wire, _) -> intake(tenants).execute(wire, waiting) }
            refusals().map { it.code to it.message }.assert().containsExactlyElementsOf(cases.map { it.third })
            listOf("acme", "other", Caller.PLATFORM_TENANT).forEach { tenant ->
                log.read(CART.ref(tenant, "alice")).toList().assert().isEmpty()
            }
        }

    /** A tenant this node fixes otherwise stays refused, as the release before refused it (`refOf`), with its words. */
    @Test
    fun `a target naming another tenant than the one this node fixes stays refused, as before #7676`(): Unit =
        runBlocking {
            val reach = alice.copyWith(crossScope = true)
            intake(TenantPolicy.fixed(mapOf(CART to "acme")))
                .execute(relayed("c-1", reach, "other", TargetScope.of("other", Scope.NONE), null), waiting)
            refusals().single().let { it.code to it.message }.assert().isEqualTo(
                FrameworkCodes.COMMAND_MALFORMED to "The tenant of shop.cart is fixed to acme; the request names other.",
            )
            log.read(CART.ref("other", "alice")).toList().assert().isEmpty()
        }

    private fun refNames(named: String, sent: String) =
        "The command's ref names tenant $named, but it is sent in tenant $sent: a ref's tenant is the caller's, a " +
            "cross-scope target's or the one fixed for its type."

    /**
     * #8167 with #7676: a target of the caller's own tenant and scope records `actedElsewhere = false` even when this
     * node reserves it, while a reserved target outside the caller's own scope records `actedElsewhere = true`.
     */
    @Test
    fun `a target of the caller's own scope records actedElsewhere false even when reserved (#8167)`(): Unit =
        runBlocking {
            val own = TargetScope.of("acme", Scope("alice"))
            intake(TenantPolicy.CALLERS).execute(relayed("c-1", alice, "acme", own, "acme"), null)
            val reserving = intake(TenantPolicy.CALLERS.withReserved(listOf(own)))
            reserving.execute(relayed("c-2", alice, "acme", own, "acme"), null)
            log.read(CART.ref("acme", "alice")).toList().map { it.operator!!.actedElsewhere }
                .assert().containsExactly(false, false)
        }

    /** A seal of [of], sent by [caller], none for the service's own code; [relayed] as a relaying node marks it. */
    private fun seal(id: String, caller: Caller?, relayed: Boolean, of: String = "b-1") = ClusterCodec.wire(
        "shop.box.Seal",
        Command(id, id, box.ref("acme", of), Seal("audit"), caller = caller),
        actingTenant = "acme",
        relayed = relayed,
    )

    /**
     * #7676: a caller's request a relaying node relayed for an internal command (`@InternalCommand`) is one this
     * context does not have, as its public port answers it: `wow.command.unhandled` with its REJECTED result, as an
     * unknown command type, by the resolved command's own mark. The intake knows such a record by the mark the relaying
     * node writes (`CommandWire.relayed`), not by its caller's kind: a record no relaying node marked, the service's own
     * topic-routed command or an older relaying node's, runs as before, with a caller or without one. One without a
     * caller that no command derived reaches what records no owner alone (#10304): not the box alice's command made.
     */
    @Test
    fun `a relayed caller's request for an internal command is unhandled, and an unmarked record runs`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.CALLERS)
            intake.execute(seal("c-1", alice, relayed = true), waiting)
            val refused = refusals().single()
            refused.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            refused.message.assert().isEqualTo("shop.box has no command type shop.box.Seal.")
            log.read(box.ref("acme", "b-1")).toList().assert().isEmpty()
            intake.execute(seal("c-2", alice, relayed = false), null)
            log.read(box.ref("acme", "b-1")).toList().single().scope.assert().isEqualTo(Scope("alice"))
            intake.execute(seal("c-3", null, relayed = false, of = "b-2"), null)
            log.read(box.ref("acme", "b-2")).toList().single().scope.assert().isEqualTo(Scope.NONE)
            intake.execute(seal("c-4", null, relayed = false), waiting)
            refusals().last().code.assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
            log.read(box.ref("acme", "b-1")).toList().assert().hasSize(1)
        }

    /**
     * #7676: the internal refusal is decided from the record's command type, before its body is read, so a marked
     * record whose body does not read is answered as an unknown command type too, never as a malformed body that would
     * say what the command holds.
     */
    @Test
    fun `a relayed caller's request for an internal command whose body does not read is unhandled, not malformed`(): Unit =
        runBlocking {
            val unreadable = seal("c-1", alice, relayed = true).copyWith(body = JsonNodeFactory.instance.objectNode())
            intake(TenantPolicy.CALLERS).execute(unreadable, waiting)
            refusals().single().let { it.code to it.message }.assert()
                .isEqualTo(FrameworkCodes.COMMAND_UNHANDLED to "shop.box has no command type shop.box.Seal.")
        }

    @Test
    fun `a caller of another tenant is refused a type this node fixes to the platform tenant`(): Unit = runBlocking {
        val intake = intake(TenantPolicy.fixed(mapOf(CART to Caller.PLATFORM_TENANT)))
        // The relaying node, which does not know the fixed tenant, sent it for alice's own tenant.
        intake.execute(relayed("c-1", alice, "acme", null, "acme"), waiting)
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

    /**
     * A record with no target is admitted with its caller as written: an older relaying node's, its caller moved to
     * where it acts, lands where that caller acts by this node's rule, and the backstop holds from the caller's tenant.
     */
    @Test
    fun `an older relaying node's caller, moved to where it acts with no target, is taken as written`(): Unit =
        runBlocking {
            val intake = intake(TenantPolicy.fixed(mapOf(CART to Caller.PLATFORM_TENANT)))
            // ops of (platform), of cross-scope reach, named its tenant with no owner: moved there, as a relaying node
            // of the release before wrote it, which admitted it (a caller of another tenant it refused, the backstop).
            val ops = Caller.of(Caller.PLATFORM_TENANT, Scope("ops"), "ops", crossScope = true)
            intake.execute(movedBy("c-1", ops, TargetScope.of(Caller.PLATFORM_TENANT, Scope.NONE)), null)
            val landed = log.read(CART.ref(Caller.PLATFORM_TENANT, "alice")).toList().single()
            landed.scope.assert().isEqualTo(Scope.NONE)
            landed.operator!!.actedElsewhere.assert().isTrue()
            added.single().caller.assert().isEqualTo(ops.copyWith(scope = Scope.NONE))
            // alice of acme, named nothing: the backstop holds from her tenant, nothing newly trusted.
            intake.execute(relayed("c-2", alice, "acme", null, "acme", marked = false), waiting)
            refusals().single().code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
}
