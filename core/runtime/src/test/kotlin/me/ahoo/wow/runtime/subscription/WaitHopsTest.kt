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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The waits of a worker's entries whose next hop is its subscription: which entries carry one, and what the signal says
 * once the entry is done with, best effort.
 */
class WaitHopsTest {
    private val clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)
    private val sent = CopyOnWriteArrayList<WaitSignal>()

    @Volatile
    private var failure: Throwable? = null
    private val signals = SignalSender { _, signal, _ ->
        failure?.let { throw it }
        sent += signal
    }
    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { }
    private val hops = WaitHops(subscription, signals, clock)
    private val origin = Origin("shop", "node-1")

    private fun entry(
        vararg remaining: Hop,
        deadline: Long = NOW + 1_000,
        waits: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ) = SourcedEntry(
        LogPosition(0, 1),
        EventStreamRecord(
            cart("x"),
            1,
            "c-1",
            "r-1",
            "shop.cart.Act",
            0L,
            listOf(EventRecord("shop.cart.Added", 1, "{}")),
            Scope.NONE,
            headers = headers,
            appendId = "append-1",
        ),
        if (waits) Transport(WaitContext("w-1", origin, remaining.toList(), deadline)) else null,
    )

    @Test
    fun `an entry waits here when its next hop is this subscription's handling, in its context or in none`() {
        hops.waitsHere(entry(Hop.handled(NAME))).assert().isTrue()
        hops.waitsHere(entry(Hop.handled(NAME, "shop"))).assert().isTrue()
        hops.waitsHere(entry(Hop.handled(NAME, "stock"))).assert().isFalse()
        hops.waitsHere(entry(Hop.handled("Other.onCart"))).assert().isFalse()
        hops.waitsHere(entry(Hop.committed(), Hop.handled(NAME))).assert().isFalse()
        hops.waitsHere(entry(waits = false)).assert().isFalse()
    }

    @Test
    fun `a handled entry signals SUCCEEDED with what it derived, a rejection REJECTED`(): Unit = runBlocking {
        hops.signal(entry(Hop.handled(NAME)), Result.success(HandledEntry(listOf("c-2"))))
        sent.single().result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        sent.single().waitId.assert().isEqualTo("w-1")
        sent.clear()
        hops.signal(entry(Hop.handled(NAME)), Result.success(HandledEntry(rejection = ErrorInfo("shop.no", "No."))))
        sent.single().result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        sent.single().result.error!!.code.assert().isEqualTo("shop.no")
        sent.clear()
        val rejected = HandlingRejectedException(ErrorInfo("shop.refused", "Refused."), "refused")
        hops.signal(entry(Hop.handled(NAME)), Result.failure(rejected))
        sent.single().result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        sent.single().result.error!!.code.assert().isEqualTo("shop.refused")
    }

    @Test
    fun `a stream of a rejection's events signals its command's rejection, whatever the handling made of it`(): Unit =
        runBlocking {
            // #7288: the node that ran the command answers the same, so the wait ends the same whichever comes first.
            val rejected = entry(
                Hop.handled(NAME),
                headers = EventStreamRecord.rejectionHeaders(Rejection("shop.cart.locked", "Locked.")),
            )
            val handlings = listOf(
                Result.success(HandledEntry(listOf("c-2"))),
                Result.success(HandledEntry(rejection = ErrorInfo("shop.no", "No."))),
                Result.failure(IllegalStateException("jdbc://10.0.3.5 refused")),
            )
            handlings.forEach { hops.signal(rejected, it) }
            hops.signal(rejected, Result.success(HandledEntry.NOTHING), parked = true)
            sent.map { it.result }.forEach {
                it.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                it.error!!.code.assert().isEqualTo("shop.cart.locked")
                it.hop.assert().isEqualTo(Hop.committed("shop"))
                it.function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, "shop", "cart", "Act"))
                it.derived.assert().isEmpty()
                it.version.assert().isEqualTo(1)
            }
            sent.assert().hasSize(4)
        }

    @Test
    fun `a failure or a parking signals FAILED with where it parked, never the handler's exception`(): Unit =
        runBlocking {
            hops.signal(entry(Hop.handled(NAME)), Result.failure(IllegalStateException("jdbc://10.0.3.5 refused")))
            sent.single().result.status.assert().isEqualTo(CommandResult.Status.FAILED)
            sent.single().result.error!!.code.assert().isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)
            sent.single().result.error!!.message.assert().doesNotContain("10.0.3.5")
            sent.clear()
            hops.signal(entry(Hop.handled(NAME)), Result.success(HandledEntry.NOTHING), parked = true)
            sent.single().result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        }

    @Test
    fun `nothing is signalled to a wait that is over or does not wait here`(): Unit = runBlocking {
        hops.signal(entry(Hop.handled(NAME), deadline = NOW - 1), Result.success(HandledEntry.NOTHING))
        hops.signal(entry(Hop.handled("Other.onCart")), Result.success(HandledEntry.NOTHING))
        sent.assert().isEmpty()
    }

    @Test
    fun `a signal that cannot be sent is the wait's loss, never the entry's, unless the lane is cancelled`(): Unit =
        runBlocking {
            failure = IllegalStateException("The origin is gone.")
            hops.signal(entry(Hop.handled(NAME)), Result.success(HandledEntry.NOTHING))
            failure = CancellationException("The lane stopped.")
            assertThrows<CancellationException> {
                runBlocking { hops.signal(entry(Hop.handled(NAME)), Result.success(HandledEntry.NOTHING)) }
            }
            sent.assert().isEmpty()
        }

    @Test
    fun `a park is told to a subscription that asks, best effort, and a cancellation is not swallowed`(): Unit =
        runBlocking {
            // #6757: the command intake answers the wait of a command it parked; a subscription that does not ask is
            // told nothing.
            hops.parked(entry(Hop.committed()), IllegalStateException("The append timed out."))
            val told = CopyOnWriteArrayList<String>()
            var fails: Throwable? = null
            val intake = Subscription.messages("wow.commands", "shop", parked = { entry, failure ->
                fails?.let { throw it }
                told += "${entry.stream.ref} ${failure.message}"
            }) { HandledEntry.NOTHING }
            val asking = WaitHops(intake, signals, clock)
            asking.parked(entry(Hop.committed()), IllegalStateException("The append timed out."))
            told.assert().containsExactly("${cart("x")} The append timed out.")
            fails = IllegalStateException("The origin is gone.")
            asking.parked(entry(Hop.committed()), IllegalStateException("Again."))
            fails = CancellationException("The lane stopped.")
            assertThrows<CancellationException> {
                runBlocking { asking.parked(entry(Hop.committed()), IllegalStateException("Again.")) }
            }
            told.assert().hasSize(1)
        }

    @Test
    fun `an entry its park holds is told to a subscription that asks, whatever hop its wait names, best effort`(): Unit =
        runBlocking {
            // #7324: the command intake's waits name the hops after it, never its own.
            val told = CopyOnWriteArrayList<String>()
            var fails: Throwable? = null
            val intake = Subscription.messages("wow.commands", "shop", held = { entry ->
                fails?.let { throw it }
                told += "${entry.stream.ref}"
            }) { HandledEntry.NOTHING }
            val asking = WaitHops(intake, signals, clock)
            asking.toldOfHeld.assert().isTrue()
            hops.toldOfHeld.assert().isFalse()
            asking.signal(entry(Hop.committed()), Result.success(HandledEntry.NOTHING), parked = true)
            // Not held, or a subscription that does not ask: nothing is told.
            asking.signal(entry(Hop.committed()), Result.success(HandledEntry.NOTHING))
            hops.signal(entry(Hop.committed()), Result.success(HandledEntry.NOTHING), parked = true)
            told.assert().containsExactly("${cart("x")}")
            sent.assert().isEmpty()
            fails = IllegalStateException("The origin is gone.")
            asking.signal(entry(Hop.committed()), Result.success(HandledEntry.NOTHING), parked = true)
            fails = CancellationException("The lane stopped.")
            val held = entry(Hop.committed())
            assertThrows<CancellationException> {
                runBlocking { asking.signal(held, Result.success(HandledEntry.NOTHING), parked = true) }
            }
            told.assert().hasSize(1)
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val NAME = "Board.onCart"
    }
}
