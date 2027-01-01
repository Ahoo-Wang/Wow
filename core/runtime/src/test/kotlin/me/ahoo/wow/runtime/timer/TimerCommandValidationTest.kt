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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionReads
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.RemoveItems
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A command a context's timer fires at an aggregate of its own context is checked by the node's command validators
 * before it runs, as an admitted, a derived or a topic's command is: one they refuse is the timer's rejected command,
 * never decided.
 */
class TimerCommandValidationTest {
    private val log = InMemoryEventLog()
    private val reads = AdmissionReads(log)
    private val cart = cartModel()
    private val registry = WaitRegistry()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(reads)),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender("node-1", registry),
        Origin(SHOP_SERVICE, "node-1"),
        WaitOptions(),
    )

    /** As Bean Validation's constraints would be: no item named [POISON]. */
    private val noPoison = CommandValidator { command ->
        val body = command.body
        if (body is RemoveItems && POISON in body.items) listOf(VIOLATION) else emptyList()
    }
    private val firer = ContextTimerFirer(
        listOf(cart),
        coordinator,
        admissionOf(validators = listOf(noPoison)),
    )

    /** Fires at the same carts, whose validators take the first addition to each and refuse the later ones. */
    private val later = ContextTimerFirer(
        listOf(cart),
        coordinator,
        admissionOf(
            CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
            listOf(RefusingLater(AddItems::class.java)),
        ),
    )

    private fun timer(id: String, items: String) = Timer(
        id = id,
        owner = CART.ref(TENANT, "owner"),
        key = "key",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = CART.ref(TENANT, "alice"),
        commandType = "shop.cart.AddItems",
        body = """{"items":$items}""",
        sourceRequestId = "req-$id",
        sourceAppendId = "append-1",
    )

    private fun removing(id: String, items: String) = timer(id, items).copyWith(commandType = "shop.cart.RemoveItems")

    @Test
    fun `a timer's command the validators refuse should be its rejected command, never decided`(): Unit =
        runBlocking {
            val adding = timer("t-add", """["apple"]""")
            firer.fire(adding).assert().isEqualTo(TimerOutcomes.COMMITTED)

            firer.fire(removing("t-poison", """["$POISON"]""")).assert().isEqualTo(TimerOutcomes.REJECTED)
            // Nothing was decided: the log holds the first command's commit alone, its id the firing's request id.
            log.read(CART.ref(TENANT, "alice")).toList().map { it.commandId }.assert().containsExactly(adding.requestId)

            firer.fire(removing("t-remove", """["apple"]""")).assert().isEqualTo(TimerOutcomes.COMMITTED)
        }

    /**
     * #10852: a slot whose command committed is sent again when its firing was not settled, by the node or the operator
     * that takes it over. Refused by the validators by then, it is the commit it made, never a rejected command.
     */
    @Test
    fun `a timer's command that committed and is refused by now should be a duplicate, not rejected`(): Unit =
        runBlocking {
            val slot = timer("t-add", """["apple"]""")
            val creating = timer("t-new", """["apple"]""").copyWith(target = CART.unassigned(TENANT))
            listOf(slot, creating).forEach { due ->
                later.fire(due).assert().isEqualTo(TimerOutcomes.COMMITTED)

                later.fire(due).assert().isEqualTo(TimerOutcomes.DUPLICATE)
            }
            log.head().assert().isEqualTo(2L)
        }

    @Test
    fun `a timer's refused command whose request cannot be looked up should fail its firing, not reject it`(): Unit =
        runBlocking {
            val slot = timer("t-add", """["apple"]""")
            later.fire(slot).assert().isEqualTo(TimerOutcomes.COMMITTED)
            reads.unavailable = true

            // Thrown: its runner sends it again, then parks it.
            val thrown = assertThrows<WowProblemException> { later.fire(slot) }
            thrown.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)

            reads.unavailable = false
            later.fire(slot).assert().isEqualTo(TimerOutcomes.DUPLICATE)
        }

    /** The streams the log holds. */
    private suspend fun InMemoryEventLog.head(): Long = (0 until partitions).sumOf { head(it) ?: 0L }

    @Test
    fun `a timer's stored body with a property its command no longer has runs without it`(): Unit = runBlocking {
        // #7303: the context's own stored data, read as its events are; another context's command meets its intake.
        val stale = timer("t-stale", """["apple"]""").copyWith(body = """{"items":["apple"],"giftNote":"x"}""")
        firer.fire(stale).assert().isEqualTo(TimerOutcomes.COMMITTED)
        log.read(CART.ref(TENANT, "alice")).toList().map { it.commandId }.assert().containsExactly(stale.requestId)
    }

    @Test
    fun `a timer's committed command refused for its tenant by now should be a duplicate, not rejected (#11059)`(): Unit =
        runBlocking {
            val slot = timer("t-tenant", """["apple"]""").copyWith(
                target = CART.ref("other", "alice"),
                causation = Causation("root", "${CART.ref(TENANT, "owner")}@1"),
            )
            firer.fire(slot).assert().isEqualTo(TimerOutcomes.COMMITTED)
            val fixed = ContextTimerFirer(
                listOf(cart),
                coordinator,
                admissionOf(
                    CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
                    tenants = TenantPolicy.fixed(mapOf(CART to "one")),
                ),
            )
            fixed.fire(slot).assert().isEqualTo(TimerOutcomes.DUPLICATE)
            // Set by another request, so its command is another one, which never committed.
            fixed.fire(slot.copyWith(id = "t-tenant-new", sourceRequestId = "req-tenant-new"))
                .assert().isEqualTo(TimerOutcomes.REJECTED)
        }

    @Test
    fun `a timer of a command type its target's model no longer has fails its firing, naming the type`() {
        val gone = timer("t-gone", """["apple"]""").copyWith(commandType = "shop.cart.Gone")
        assertThrows<IllegalStateException> { runBlocking { firer.fire(gone) } }.message.assert()
            .contains("shop.cart.Gone", "t-gone")
    }

    private companion object {
        const val POISON = "poison"
        val VIOLATION = Violation("items", "no-poison", "An item may not be $POISON.")
    }
}
