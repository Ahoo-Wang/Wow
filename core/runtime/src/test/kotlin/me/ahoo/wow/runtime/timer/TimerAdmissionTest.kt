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

package me.ahoo.wow.runtime.timer

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.ServiceCommandAdmission
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.ItemsAdded
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

/**
 * A timer's command to an aggregate of its own context is admitted as the context's other commands that no caller sent
 * (#6556): in its target's fixed tenant unless it names another, which refuses it; a creation that names no aggregate
 * takes an id, the same for every firing of one slot, so a slot fired twice creates one aggregate; one to an aggregate
 * whose id is its owner's that names none and has no owner is refused.
 */
class TimerAdmissionTest {
    private val log = InMemoryEventLog()
    private val wallet = aggregate<Any>(SHOP, "wallet") {
        id(AggregateIdSource.OWNER)
        initial { Any() }
        decide<AddItems>(Creation.ALLOWED) { _, _ -> Decision.events(ItemsAdded(listOf())) }
        evolve<ItemsAdded> { }
    }
    private val registry = WaitRegistry()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log)),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender("node-1", registry),
        Origin(SHOP_SERVICE, "node-1"),
        WaitOptions(),
    )
    private val admission = ServiceCommandAdmission(
        emptyList(),
        CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
        TenantPolicy.fixed(mapOf(CART to SHARED)),
        CommandAuthorizer.ALLOW_ALL,
        PlatformRoles.NONE,
        WritePolicies.NONE,
    )
    private val firer = ContextTimerFirer(listOf(cartModel(), wallet), coordinator, admission)

    /** The timer an order of [TENANT] keeps under `key`, set by its [request], which sends `AddItems` to [target]. */
    private fun timer(target: AggregateRef, request: String = "req-1") = Timer(
        id = "shop.order/$TENANT/o-1#key@1",
        owner = AggregateType(SHOP, "order").ref(TENANT, "o-1"),
        key = "key",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = target,
        commandType = "${target.type}.AddItems",
        body = """{"items":["apple"]}""",
        sourceRequestId = request,
        sourceAppendId = "append-1",
    )

    @Test
    fun `a timer's command that names its scheduler's tenant lands in the fixed one, another is rejected`(): Unit =
        runBlocking {
            firer.fire(timer(CART.ref(TENANT, "bob"))).assert().isEqualTo(TimerOutcomes.COMMITTED)
            log.read(CART.ref(SHARED, "bob")).toList().size.assert().isEqualTo(1)
            log.read(CART.ref(TENANT, "bob")).toList().assert().isEmpty()

            firer.fire(timer(CART.ref(OTHER, "bob"), "req-2")).assert().isEqualTo(TimerOutcomes.REJECTED)
            log.read(CART.ref(OTHER, "bob")).toList().assert().isEmpty()
        }

    @Test
    fun `a creation that names no aggregate takes an id, and a slot fired twice creates one aggregate`(): Unit =
        runBlocking {
            val unassigned = timer(CART.unassigned(TENANT))
            // The request id is the firing's, every time it is sent: a firing again finds what it created.
            firer.fire(unassigned).assert().isEqualTo(TimerOutcomes.COMMITTED)
            firer.fire(unassigned).assert().isEqualTo(TimerOutcomes.DUPLICATE)
            val created = log.findByRequestId(CART, SHARED, unassigned.requestId).committed()!!
            created.ref.tenantId.assert().isEqualTo(SHARED)
            created.ref.isAssigned.assert().isTrue()
            created.sourceAppendId.assert().isEqualTo(unassigned.sourceAppendId)
            log.read(created.ref).toList().size.assert().isEqualTo(1)

            // The schedule set again sends another request, which creates another aggregate.
            val again = timer(CART.unassigned(TENANT), "req-2")
            firer.fire(again).assert().isEqualTo(TimerOutcomes.COMMITTED)
            log.findByRequestId(CART, SHARED, again.requestId).committed()!!.ref.assert()
                .isNotEqualTo(created.ref)
        }

    @Test
    fun `a creation that names no aggregate and whose slot's request was voided is rejected, taking no id`(): Unit =
        runBlocking {
            val unassigned = timer(CART.unassigned(TENANT))
            val source = unassigned.sourceAppendId
            log.voidRequest(CART.ref(SHARED, "cart-voided"), unassigned.requestId, source)
            firer.fire(unassigned).assert().isEqualTo(TimerOutcomes.REJECTED)
            log.findByRequestId(CART, SHARED, unassigned.requestId).assert().isEqualTo(RequestLookup.Voided.of(source))
        }

    @Test
    fun `a creation that names no aggregate and whose request another source voided conflicts, never rejected`(): Unit =
        runBlocking {
            listOf("append-0", null).forEach { stored ->
                val unassigned = timer(CART.unassigned(TENANT), "req-$stored")
                log.voidRequest(CART.ref(SHARED, "cart-voided"), unassigned.requestId, stored)
                val conflict = assertThrows<SourceCommitConflictException> { firer.fire(unassigned) }
                conflict.sent.assert().isEqualTo(unassigned.sourceAppendId)
                conflict.stored.assert().isEqualTo(stored)
                conflict.requestId.assert().isEqualTo(unassigned.requestId)
            }
        }

    @Test
    fun `a command to an aggregate whose id is its owner's takes the owner's, and fails as unproven without one`():
        Unit = runBlocking {
        runCatching { firer.fire(timer(wallet.type.unassigned(TENANT))) }.exceptionOrNull()
            .assert().isInstanceOf(me.ahoo.wow.runtime.admission.UnprovenRefusalException::class.java)
        firer.fire(timer(wallet.type.unassigned(TENANT), "req-2").copyWith(scope = Scope("alice")))
            .assert().isEqualTo(TimerOutcomes.COMMITTED)
        log.read(wallet.type.ref(TENANT, "alice")).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a command that names no aggregate and creates none fails as unproven (#11185)`(): Unit =
        runBlocking {
            val removing = timer(CART.unassigned(TENANT)).copyWith(commandType = "$CART.RemoveItems")
            runCatching { firer.fire(removing) }.exceptionOrNull()
                .assert().isInstanceOf(me.ahoo.wow.runtime.admission.UnprovenRefusalException::class.java)
            log.findByRequestId(CART, SHARED, removing.requestId).assert().isNull()
        }

    @Test
    fun `a command that names no aggregate and creates none is rejected by its own source's void, and by no other's`():
        Unit = runBlocking {
        listOf("append-0", null).forEach { stored ->
            val removing = timer(CART.unassigned(TENANT), "req-$stored").copyWith(commandType = "$CART.RemoveItems")
            log.voidRequest(CART.ref(SHARED, "cart-voided"), removing.requestId, stored)
            assertThrows<SourceCommitConflictException> { firer.fire(removing) }.stored.assert().isEqualTo(stored)
        }
        val removing = timer(CART.unassigned(TENANT), "req-own").copyWith(commandType = "$CART.RemoveItems")
        log.voidRequest(CART.ref(SHARED, "cart-voided"), removing.requestId, removing.sourceAppendId)
        firer.fire(removing).assert().isEqualTo(TimerOutcomes.REJECTED)
    }

    @Test
    fun `a command naming an id admission refuses, or taking such an owner's, is rejected`(): Unit = runBlocking {
        // #6594: a timer creates no aggregate the gateway's routes could not reach.
        firer.fire(timer(CART.ref(TENANT, "a/b"))).assert().isEqualTo(TimerOutcomes.REJECTED)
        firer.fire(timer(wallet.type.unassigned(TENANT)).copyWith(scope = Scope("a;b")))
            .assert().isEqualTo(TimerOutcomes.REJECTED)
        log.read(CART.ref(TENANT, "a/b")).toList().assert().isEmpty()
        log.read(wallet.type.ref(TENANT, "a;b")).toList().assert().isEmpty()
    }

    @Test
    fun `timer refusal and aggregate rejection logs omit rejection messages and violations`(): Unit = runBlocking {
        val refusalMarker = "MARKER-TIMER-REFUSAL-5511"
        val rejectionMarker = "MARKER-TIMER-REJECTION-5522"
        val rejecting = aggregate<Any>(SHOP, "vault") {
            initial { Any() }
            decide<AddItems>(Creation.ALLOWED) { _, _ ->
                Decision.reject("shop.vault.locked", "Secret: $rejectionMarker")
            }
            evolve<ItemsAdded> { }
        }
        val refusingAdmission = ServiceCommandAdmission(
            listOf(CommandValidator { listOf(Violation("items", "invalid", "Secret: $refusalMarker")) }),
            CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
            TenantPolicy.CALLERS,
            CommandAuthorizer.ALLOW_ALL,
            PlatformRoles.NONE,
            WritePolicies.NONE,
        )
        val logger = LoggerFactory.getLogger(ContextTimerFirer::class.java) as Logger
        val previous = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.INFO
        logger.addAppender(appender)
        try {
            val refusingFirer = ContextTimerFirer(listOf(rejecting), coordinator, refusingAdmission)
            refusingFirer.fire(timer(rejecting.type.ref(TENANT, "v-1")))
                .assert().isEqualTo(TimerOutcomes.REJECTED)

            val allowingFirer = ContextTimerFirer(listOf(rejecting), coordinator, admission)
            allowingFirer.fire(timer(rejecting.type.ref(TENANT, "v-2"), "req-2"))
                .assert().isEqualTo(TimerOutcomes.REJECTED)
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        val messages = appender.list.map { it.formattedMessage }
        messages.assert().hasSize(2)
        messages[0].assert().contains("wow.command.invalid").doesNotContain(refusalMarker)
        messages[1].assert().contains("shop.vault.locked").doesNotContain(rejectionMarker)
    }

    private companion object {
        const val SHARED = "shared"
        const val OTHER = "other"
    }
}
